package doctor_m.tardis.stp;

import doctor_m.tardis.TardisManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对侧世界实体增量流：每个「玩家 × 对侧维度」独立 diff 扫描（10Hz），
 * 双框灰区（增量 24 / 存在 32），gone 带 3 拍滞回。
 *
 * <h2>暖机票据（区块常驻 + 实体 tick）</h2>
 * FORCED（/forceload 同款 = 实体 tick 档）+ 半径下限 max(档位,
 * {@link #MIN_TICK_RADIUS})。FORCED 无超时 → 加票幂等、释放全靠
 * reconcileTickets；档位变更显式收旧票；add/remove 必须同半径。
 * PORTAL 只到 full 档（地形在、不 tick），门里是定格照片，别改回去。
 *
 * <h2>v2 战斗可见性（26.3 反编译实锤）</h2>
 * <ul>
 * <li>挥击：{@code LivingEntity.swingTime} 在 26.3 已删除，改用公开的
 * {@code getCurrentSwing()} → {@code SwingDescription}——<b>每次重新挥都新建
 * record 实例</b>，实例换人 = 新挥击沿。连点重挥（currentSwing 不经 null
 * 直接 restart，isSwinging() 抓不到）也能抓到。Tracked 里存实例做身份比对。</li>
 * <li>受击/濒死：状态位（hurtTime>0 / health≤0）上升沿发一次事件，落沿靠
 * 每拍状态回写（不回写 = 下一次同类事件测不到沿）。</li>
 * <li>★ 濒死过滤：26.3 的 {@code LivingEntity.isAlive()} 带 health>0 条件
 * ——濒死实体过不了 !isAlive() 过滤，DEAD 沿永远发不出、客户端尸体 0.3s
 * 蒸发（gone 滞回收尸）。过滤必须用 {@code isRemoved()}。</li>
 * <li>事件位只在发生沿的条目上出现（不随状态位持续携带），红闪/挥拳的
 * 时长由客户端影世界 tick 自主递减，与服务端一致。</li>
 * </ul>
 *
 * <h2>自诊断</h2>
 * 启动 banner（r5）= 部署证词；ticket radius floored = 档位缩水实锤；
 * frozen-stream alarm = present>0 但 15s 零位移零事件。
 */
public final class StpDeltaStream {
    private StpDeltaStream() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/STP");

    private static final int PUMP_INTERVAL_TICKS = 2;
    private static final double DELTA_RADIUS = 24.0;
    private static final double PRESENCE_RADIUS = 32.0;
    private static final float POS_EPSILON = 0.015625f;
    private static final float ROT_EPSILON = 0.5f;

    private static final int MIN_TICK_RADIUS = 4;
    private static final int EMPTY_RELEASE_STREAK = 3;
    private static final int IDLE_ALARM_SCANS = 150;
    private static final int HEARTBEAT_TICKS = 100;

    private static final TicketType WARMUP = TicketType.FORCED;

    /** 服务端状态沿检测位：HURT/DEAD。SWING 不在其中——走 SwingDescription 实例比对。 */
    private static final byte EVENT_BITS = (byte) (StpPackets.StpEntityDeltaS2C.FLAG_HURT
            | StpPackets.StpEntityDeltaS2C.FLAG_DEAD);

    private static final Map<UUID, Map<ResourceKey<Level>, Map<UUID, Tracked>>> LAST = new ConcurrentHashMap<>();
    private static final Map<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> TICKETS = new HashMap<>();
    private static final Map<UUID, Map<ResourceKey<Level>, Integer>> TICKET_RADIUS = new HashMap<>();
    private static final Map<UUID, Set<ResourceKey<Level>>> SCANNED = new HashMap<>();
    private static final Map<UUID, Map<ResourceKey<Level>, Integer>> IDLE = new HashMap<>();

    private static int clock;
    private static boolean registered;
    private static int emptyStreak;

    public static void register() {
        if (registered) return;
        registered = true;
        LOGGER.info("STP delta stream online [r5: FORCED + combat events, minTickRadius={}]", MIN_TICK_RADIUS);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            clock++;
            if (clock % PUMP_INTERVAL_TICKS != 0) return;
            try {
                pump(server);
            } catch (Throwable t) {
                StpConfig.warn("delta pump crashed: {}", t.toString());
            }
        });
    }

    private static void pump(MinecraftServer server) {
        LAST.keySet().removeIf(id -> !StpShadowSync.isTracked(id));
        IDLE.keySet().removeIf(id -> !StpShadowSync.isTracked(id));
        Set<UUID> tracked = StpShadowSync.trackedPlayers();
        SCANNED.clear();
        if (tracked.isEmpty()) {
            if (++emptyStreak < EMPTY_RELEASE_STREAK) return;
            emptyStreak = 0;
            releaseAllTickets(server);
            return;
        }
        emptyStreak = 0;
        for (UUID playerId : tracked) {
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null) continue;
            Map<ResourceKey<Level>, List<StpShadowSync.Opposite>> byDim = new LinkedHashMap<>();
            for (StpShadowSync.Opposite opp : StpShadowSync.oppositesOf(player)) {
                byDim.computeIfAbsent(opp.dimension(), k -> new ArrayList<>()).add(opp);
            }
            for (Map.Entry<ResourceKey<Level>, List<StpShadowSync.Opposite>> en : byDim.entrySet()) {
                ServerLevel level = server.getLevel(en.getKey());
                if (level == null) continue;
                try {
                    scanAndSend(server, player, level, en.getValue());
                } catch (Throwable t) {
                    StpConfig.warn("delta scan failed for {}: {}", player.getName().getString(), t.toString());
                }
            }
        }
        reconcileTickets(server);
    }

    private static final int GONE_GRACE_SCANS = 3;

    /** 快照 + 缺席计数 + 状态位 + 当前挥击实例（身份比对，见类头）。 */
    private record Tracked(float[] snap, int misses, byte stateFlags, LivingEntity.SwingDescription swing) {}

    private static void scanAndSend(MinecraftServer server, ServerPlayer player, ServerLevel level,
                                    List<StpShadowSync.Opposite> opps) {
        UUID playerId = player.getUUID();
        ResourceKey<Level> dim = level.dimension();

        SCANNED.computeIfAbsent(playerId, k -> new HashSet<>()).add(dim);

        // ===== 暖机票据先行（门控之前）=====
        int rawTier = StpChunkPump.tierOf(playerId, dim);
        if (rawTier < 0) rawTier = warmupRadius(dim);
        int ticketRadius = Math.max(rawTier, MIN_TICK_RADIUS);
        Map<ResourceKey<Level>, Integer> radii =
                TICKET_RADIUS.computeIfAbsent(playerId, k -> new HashMap<>());
        Integer prevRadius = radii.get(dim);
        if (prevRadius == null && rawTier < MIN_TICK_RADIUS) {
            LOGGER.info("ticket radius floored for {}: tier={} -> min={}",
                    dim.identifier(), rawTier, MIN_TICK_RADIUS);
        }
        if (prevRadius != null && prevRadius != ticketRadius) {
            Set<ChunkPos> old = TICKETS.get(playerId).remove(dim);
            if (old != null) {
                for (ChunkPos pos : old) releaseTicket(level, pos, prevRadius);
            }
        }
        radii.put(dim, ticketRadius);
        Set<ChunkPos> tickets = TICKETS
                .computeIfAbsent(playerId, k -> new HashMap<>())
                .computeIfAbsent(dim, k -> new HashSet<>());
        for (StpShadowSync.Opposite opp : opps) {
            ChunkPos ticketPos = new ChunkPos(opp.anchor().getX() >> 4, opp.anchor().getZ() >> 4);
            if (tickets.add(ticketPos)) {
                level.getChunkSource().addTicketWithRadius(WARMUP, ticketPos, ticketRadius);
            }
        }

        Map<UUID, Tracked> last = LAST
                .computeIfAbsent(playerId, k -> new HashMap<>())
                .computeIfAbsent(dim, k -> new HashMap<>());

        if (last.isEmpty() && StpChunkPump.pending(playerId, dim) > 0) return;

        Set<UUID> present = new HashSet<>();
        List<StpPackets.StpEntityDeltaS2C.Entry> entries = new ArrayList<>();
        for (StpShadowSync.Opposite opp : opps) {
            BlockPos center = opp.anchor();
            int r = (int) PRESENCE_RADIUS;
            for (int cx = (center.getX() - r) >> 4; cx <= (center.getX() + r) >> 4; cx++) {
                for (int cz = (center.getZ() - r) >> 4; cz <= (center.getZ() + r) >> 4; cz++) {
                    level.getChunk(cx, cz);
                }
            }
            double bx = center.getX() + 0.5, bz = center.getZ() + 0.5;
            AABB deltaBox = new AABB(bx - DELTA_RADIUS, level.getMinY(), bz - DELTA_RADIUS, bx + DELTA_RADIUS, level.getMaxY(), bz + DELTA_RADIUS);
            AABB presenceBox = new AABB(bx - PRESENCE_RADIUS, level.getMinY(), bz - PRESENCE_RADIUS, bx + PRESENCE_RADIUS, level.getMaxY(), bz + PRESENCE_RADIUS);
            for (Entity e : level.getEntities((Entity) null, presenceBox)) {
                // ★ 过滤用 isRemoved()，不能用 isAlive()：26.3 的 LivingEntity.isAlive()
                // 带 health>0 条件——濒死实体会被当缺席 → DEAD 沿发不出 + gone 收尸。
                if (e.isSpectator() || e.isRemoved() || e.isPassenger()) continue;
                present.add(e.getUUID());
                if (!e.getBoundingBox().intersects(deltaBox)) continue;
                float[] snap = snapshotOf(e);
                byte state = stateFlagsOf(e);
                // 挥击：SwingDescription 每次 start() 都新建实例——实例换人 = 新挥击沿
                LivingEntity.SwingDescription swing = e instanceof LivingEntity le ? le.getCurrentSwing() : null;
                Tracked prev = last.get(e.getUUID());
                byte prevState = prev == null ? 0 : prev.stateFlags();
                boolean swingEdge = swing != null && (prev == null || prev.swing() != swing);
                // 发射 = 新实体 / 位移朝向变化 / HURT·DEAD 上升沿 / 挥击沿
                boolean emit = prev == null
                        || moved(prev.snap(), snap)
                        || (state & ~prevState & EVENT_BITS) != 0
                        || swingEdge;
                if (emit) {
                    // 事件位只在发生沿上带——红闪/挥拳时长由客户端 tick 递减，不重触发
                    byte flags = (byte) (state & StpPackets.StpEntityDeltaS2C.FLAG_SPRINT);
                    if ((state & ~prevState & StpPackets.StpEntityDeltaS2C.FLAG_HURT) != 0) flags |= StpPackets.StpEntityDeltaS2C.FLAG_HURT;
                    if ((state & ~prevState & StpPackets.StpEntityDeltaS2C.FLAG_DEAD) != 0) flags |= StpPackets.StpEntityDeltaS2C.FLAG_DEAD;
                    if (swingEdge) flags |= StpPackets.StpEntityDeltaS2C.FLAG_SWING;
                    last.put(e.getUUID(), new Tracked(snap, 0, state, swing));
                    entries.add(toEntry(e, snap, flags));
                } else if (prev.misses() != 0 || prevState != state || prev.swing() != swing) {
                    // 状态位/挥击实例回写：落沿不记 = 下一次同类事件测不到上升沿
                    last.put(e.getUUID(), new Tracked(prev.snap(), 0, state, swing));
                }
            }
        }

        List<UUID> gone = new ArrayList<>();
        for (Iterator<Map.Entry<UUID, Tracked>> it = last.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, Tracked> en = it.next();
            if (present.contains(en.getKey())) continue;
            int n = en.getValue().misses() + 1;
            if (n >= GONE_GRACE_SCANS) {
                gone.add(en.getKey());
                it.remove();
            } else {
                en.setValue(new Tracked(en.getValue().snap(), n, en.getValue().stateFlags(), en.getValue().swing()));
            }
        }
        StpConfig.debug("delta scan {}: present={} entries={} gone={}",
                dim.identifier(), present.size(), entries.size(), gone.size());
        if (!entries.isEmpty() || !gone.isEmpty()) {
            ServerPlayNetworking.send(player, new StpPackets.StpEntityDeltaS2C(
                    dim.identifier(), entries, gone));
        }

        Map<ResourceKey<Level>, Integer> idleMap = IDLE.computeIfAbsent(playerId, k -> new HashMap<>());
        if (clock % HEARTBEAT_TICKS == 0) {
            StpConfig.debug("stream heartbeat {}: present={} moved={} gone={} tickets={} radius={} tier={}",
                    dim.identifier(), present.size(), entries.size(), gone.size(),
                    tickets.size(), ticketRadius, rawTier);
        }
        if (!entries.isEmpty() || !gone.isEmpty() || present.isEmpty()) {
            idleMap.remove(dim);
        } else {
            int idle = idleMap.merge(dim, 1, Integer::sum);
            if (idle == IDLE_ALARM_SCANS) {
                LOGGER.info("frozen-stream alarm: {} — {} present, none moved for {}s; "
                                + "ticketRadius={} (tier={}) tickets={}",
                        dim.identifier(), present.size(),
                        IDLE_ALARM_SCANS * PUMP_INTERVAL_TICKS / 20,
                        ticketRadius, rawTier, tickets.size());
            }
        }
    }

    private static void reconcileTickets(MinecraftServer server) {
        for (Iterator<Map.Entry<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>>> pit = TICKETS.entrySet().iterator(); pit.hasNext(); ) {
            Map.Entry<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> e = pit.next();
            UUID playerId = e.getKey();
            Set<ResourceKey<Level>> scanned = SCANNED.get(playerId);
            Map<ResourceKey<Level>, Set<ChunkPos>> dims = e.getValue();
            if (scanned == null || scanned.isEmpty()) {
                for (Map.Entry<ResourceKey<Level>, Set<ChunkPos>> d : dims.entrySet()) {
                    releaseTickets(server, playerId, d.getKey(), d.getValue());
                }
                pit.remove();
                continue;
            }
            for (Iterator<Map.Entry<ResourceKey<Level>, Set<ChunkPos>>> dit = dims.entrySet().iterator(); dit.hasNext(); ) {
                Map.Entry<ResourceKey<Level>, Set<ChunkPos>> d = dit.next();
                if (scanned.contains(d.getKey())) continue;
                releaseTickets(server, playerId, d.getKey(), d.getValue());
                dit.remove();
            }
            if (dims.isEmpty()) pit.remove();
        }
    }

    private static void releaseAllTickets(MinecraftServer server) {
        for (Map.Entry<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> e : TICKETS.entrySet()) {
            for (Map.Entry<ResourceKey<Level>, Set<ChunkPos>> d : e.getValue().entrySet()) {
                releaseTickets(server, e.getKey(), d.getKey(), d.getValue());
            }
        }
        TICKETS.clear();
    }

    private static void releaseTickets(MinecraftServer server, UUID playerId, ResourceKey<Level> dim, Set<ChunkPos> positions) {
        Map<ResourceKey<Level>, Integer> radii = TICKET_RADIUS.get(playerId);
        int radius = radii == null ? warmupRadius(dim) : radii.getOrDefault(dim, warmupRadius(dim));
        for (ChunkPos pos : positions) {
            releaseTicket(server, dim, pos, radius);
        }
        if (radii != null) {
            radii.remove(dim);
            if (radii.isEmpty()) TICKET_RADIUS.remove(playerId);
        }
    }

    private static void releaseTicket(ServerLevel level, ChunkPos pos, int radius) {
        try {
            level.getChunkSource().removeTicketWithRadius(WARMUP, pos, radius);
        } catch (Throwable t) {
            StpConfig.warn("releasing warmup ticket failed: {}", t.toString());
        }
    }

    private static void releaseTicket(MinecraftServer server, ResourceKey<Level> dim, ChunkPos pos, int radius) {
        ServerLevel level = server.getLevel(dim);
        if (level == null) return;
        releaseTicket(level, pos, radius);
    }

    private static int warmupRadius(ResourceKey<Level> dim) {
        return TardisManager.isTardisDimension(dim) ? StpConfig.TARDIS_PRELOAD_RADIUS : StpConfig.WORLD_PRELOAD_RADIUS;
    }

    private static float[] snapshotOf(Entity e) {
        float head = e instanceof LivingEntity le ? le.getYHeadRot() : e.getYRot();
        return new float[]{
                (float) e.getX(), (float) e.getY(), (float) e.getZ(),
                e.getYRot(), head, e.getXRot()
        };
    }

    private static boolean moved(float[] prev, float[] cur) {
        for (int i = 0; i < 3; i++) {
            if (Math.abs(prev[i] - cur[i]) > POS_EPSILON) return true;
        }
        for (int i = 3; i < 6; i++) {
            if (Math.abs(prev[i] - cur[i]) > ROT_EPSILON) return true;
        }
        return false;
    }

    /** 状态位采样：hurtTime 10t / health≤0 全程——脉宽 >> 2t 采样周期，沿必被采到。 */
    private static byte stateFlagsOf(Entity e) {
        byte f = (byte) (e.isSprinting() ? StpPackets.StpEntityDeltaS2C.FLAG_SPRINT : 0);
        if (e instanceof LivingEntity le) {
            if (le.hurtTime > 0) f |= StpPackets.StpEntityDeltaS2C.FLAG_HURT;
            if (le.getHealth() <= 0.0F) f |= StpPackets.StpEntityDeltaS2C.FLAG_DEAD;
        }
        return f;
    }

    private static StpPackets.StpEntityDeltaS2C.Entry toEntry(Entity e, float[] s, byte flags) {
        return new StpPackets.StpEntityDeltaS2C.Entry(
                e.getUUID(), s[0], s[1], s[2], s[3], s[4], s[5], (byte) e.getPose().ordinal(), flags);
    }
}