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
 * <p>暖机票据：FORCED（/forceload 同款 = 实体 tick 档）+ 半径下限
 * max(档位, {@link #MIN_TICK_RADIUS})。FORCED 无超时 → 加票幂等；释放三路：
 * 整维度不再扫描、档位变更、锚点对账（当前锚点集之外的旧票当场释放——
 * RWF 每 5 tick 换锚，不释放就是沿航迹永久钉死）；add/remove 必须同半径。
 *
 * <p>26.3 战斗可见性约定：挥击用 {@code getCurrentSwing()} → SwingDescription
 * 实例身份比对（每次重新挥都新建 record，实例换人 = 新挥击沿，连点重挥也能抓到）；
 * 受击/濒死用状态位上升沿发一次事件，落沿靠每拍状态回写；濒死过滤必须用
 * {@code isRemoved()}——{@code isAlive()} 带 health>0 条件，濒死实体过不了它，
 * DEAD 沿永远发不出。事件位只在发生沿的条目上出现，红闪/挥拳时长由客户端
 * 影世界 tick 自主递减。
 *
 * <p>冻结告警：一条流「在场实体 > 0 且在场实体 tickCount 之和连续 {@link #IDLE_ALARM_SCANS}
 * 拍不变」才算冻结——判据是区块有没有在 tick，不是有没有位移：画框、盔甲架、
 * 静站生物本来就不动，拿位移当冻结会把内饰流当故障报。首次 15s 一条，
 * 持续冻结每 60s 再一条，不刷屏也不失联。
 */
public final class StpDeltaStream {

    private StpDeltaStream() {}

    private static final int PUMP_INTERVAL_TICKS = 2;
    private static final double DELTA_RADIUS = 24.0;
    private static final double PRESENCE_RADIUS = 32.0;
    private static final float POS_EPSILON = 0.015625f;
    private static final float ROT_EPSILON = 0.5f;
    /**
     * 半径下限。1：静态档位（世界 4 / 内饰 2）不受影响，内饰侧 FORCED 面
     * 顺带从 81 块降到 25 块（presence 32 格完全盖住）；飞行档位 1 → 3×3。
     */
    private static final int MIN_TICK_RADIUS = 1;
    /** gone 滞回拍数。 */
    private static final int GONE_GRACE_SCANS = 3;
    private static final int EMPTY_RELEASE_STREAK = 3;
    /** 冻结告警的空闲拍数（150 拍 × 2t = 15s）。 */
    private static final int IDLE_ALARM_SCANS = 150;
    /** 冻结持续期间的重复告警间隔（600 拍 = 60s）。 */
    private static final int IDLE_REWARN_SCANS = 600;
    private static final TicketType WARMUP = TicketType.FORCED;
    /** 服务端状态沿检测位：HURT/DEAD。SWING 走 SwingDescription 实例比对。 */
    private static final byte EVENT_BITS = (byte) (StpPackets.StpEntityDeltaS2C.FLAG_HURT | StpPackets.StpEntityDeltaS2C.FLAG_DEAD);
    /** 重复异常告警节流间隔：崩溃/扫描失败持续期间 5s 一条，防报错刷屏。 */
    private static final long CRASH_WARN_INTERVAL_MS = 5_000L;

    private static final Map<UUID, Map<ResourceKey<Level>, Map<UUID, Tracked>>> LAST = new ConcurrentHashMap<>();
    private static final Map<UUID, Map<ResourceKey<Level>, Set<ChunkPos>>> TICKETS = new HashMap<>();
    private static final Map<UUID, Map<ResourceKey<Level>, Integer>> TICKET_RADIUS = new HashMap<>();
    private static final Map<UUID, Set<ResourceKey<Level>>> SCANNED = new HashMap<>();
    /** 每个「玩家 × 维度」流的空闲计数与上一拍在场实体 tickCount 之和。 */
    private static final Map<UUID, Map<ResourceKey<Level>, Idle>> IDLE = new HashMap<>();
    private static int clock;
    private static boolean registered;
    private static int emptyStreak;
    private static long lastCrashWarnMs;

    /** 快照 + 缺席计数 + 状态位 + 当前挥击实例（身份比对）。 */
    private record Tracked(float[] snap, int misses, byte stateFlags, LivingEntity.SwingDescription swing) {}

    /** 空闲拍数 + 上一拍在场实体的 tickCount 之和（一条流一份）。 */
    private record Idle(int scans, long tickSum) {}

    public static void register() {
        if (registered) return;
        registered = true;
        StpConfig.info("delta stream online (minTickRadius={})", MIN_TICK_RADIUS);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            clock++;
            if (clock % PUMP_INTERVAL_TICKS != 0) return;
            try {
                pump(server);
            } catch (Throwable t) {
                warnThrottled("delta pump crashed", t);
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
                    warnThrottled("delta scan failed", t);
                }
            }
        }
        reconcileTickets(server);
    }

    /** 崩溃/失败持续期间不刷屏：5s 一条，保留完整栈帧。 */
    private static void warnThrottled(String what, Throwable t) {
        long now = System.currentTimeMillis();
        if (now - lastCrashWarnMs < CRASH_WARN_INTERVAL_MS) return;
        lastCrashWarnMs = now;
        StpConfig.warn(what, t);
    }

    private static void scanAndSend(MinecraftServer server, ServerPlayer player, ServerLevel level, List<StpShadowSync.Opposite> opps) {
        UUID playerId = player.getUUID();
        ResourceKey<Level> dim = level.dimension();
        SCANNED.computeIfAbsent(playerId, k -> new HashSet<>()).add(dim);
        // 暖机票据先行（门控之前）
        int rawTier = StpChunkPump.tierOf(playerId, dim);
        if (rawTier < 0) rawTier = warmupRadius(dim);
        int ticketRadius = Math.max(rawTier, MIN_TICK_RADIUS);
        Map<ResourceKey<Level>, Integer> radii = TICKET_RADIUS.computeIfAbsent(playerId, k -> new HashMap<>());
        Integer prevRadius = radii.get(dim);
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
        // 锚点对账：不在当前锚点集里的旧票当场释放。RWF 每 5 tick 换锚，
        // 每锚钉 (2r+1)² 块——不释放就是沿航迹永久钉死（commit 耗尽主体）。
        Set<ChunkPos> keep = new HashSet<>(opps.size() * 2);
        for (StpShadowSync.Opposite opp : opps) {
            keep.add(new ChunkPos(opp.anchor().getX() >> 4, opp.anchor().getZ() >> 4));
        }
        for (Iterator<ChunkPos> tit = tickets.iterator(); tit.hasNext(); ) {
            ChunkPos old = tit.next();
            if (keep.contains(old)) continue;
            releaseTicket(level, old, ticketRadius);
            tit.remove();
        }
        // 飞行中跳过实体扫描：presence 25 块的同步 getChunk 是加载源 + 主线程负载，
        // 且飞行中没人在看门内实体。当前锚点票保留——SCANNED 已在方法开头登记，
        // reconcileTickets 不会误收。
        if (StpManager.isInMotion(playerId)) return;

        Map<UUID, Tracked> last = LAST
                .computeIfAbsent(playerId, k -> new HashMap<>())
                .computeIfAbsent(dim, k -> new HashMap<>());
        if (last.isEmpty() && StpChunkPump.pending(playerId, dim) > 0) return;
        Set<UUID> present = new HashSet<>();
        List<StpPackets.StpEntityDeltaS2C.Entry> entries = new ArrayList<>();
        long tickSum = 0L; // 在场实体 tickCount 之和，静止实体也计：判据看 tick 不看位移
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
                // 过滤用 isRemoved()：isAlive() 带 health>0 条件，濒死实体会被当缺席收尸
                if (e.isSpectator() || e.isRemoved() || e.isPassenger()) continue;
                present.add(e.getUUID());
                tickSum += e.tickCount;
                if (!e.getBoundingBox().intersects(deltaBox)) continue;
                float[] snap = snapshotOf(e);
                byte state = stateFlagsOf(e);
                LivingEntity.SwingDescription swing = e instanceof LivingEntity le ? le.getCurrentSwing() : null;
                Tracked prev = last.get(e.getUUID());
                byte prevState = prev == null ? 0 : prev.stateFlags();
                boolean swingEdge = swing != null && (prev == null || prev.swing() != swing);
                // 发射 = 新实体 / 位移朝向变化 / HURT·DEAD 上升沿 / 挥击沿
                boolean emit = prev == null || moved(prev.snap(), snap) || (state & ~prevState & EVENT_BITS) != 0 || swingEdge;
                if (emit) {
                    // 事件位只在发生沿上带，红闪/挥拳时长由客户端 tick 递减
                    byte flags = (byte) (state & StpPackets.StpEntityDeltaS2C.FLAG_SPRINT);
                    if ((state & ~prevState & StpPackets.StpEntityDeltaS2C.FLAG_HURT) != 0) flags |= StpPackets.StpEntityDeltaS2C.FLAG_HURT;
                    if ((state & ~prevState & StpPackets.StpEntityDeltaS2C.FLAG_DEAD) != 0) flags |= StpPackets.StpEntityDeltaS2C.FLAG_DEAD;
                    if (swingEdge) flags |= StpPackets.StpEntityDeltaS2C.FLAG_SWING;
                    last.put(e.getUUID(), new Tracked(snap, 0, state, swing));
                    entries.add(toEntry(e, snap, flags));
                } else if (prev.misses() != 0 || prevState != state || prev.swing() != swing) {
                    // 状态位回写：落沿不记 = 下一次同类事件测不到上升沿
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
        if (!entries.isEmpty() || !gone.isEmpty()) {
            ServerPlayNetworking.send(player, new StpPackets.StpEntityDeltaS2C(dim.identifier(), entries, gone));
        }
        // 冻结判据：在场实体的 tickCount 之和不变 = 对侧区块没在 tick。
        // 位移/事件不算数：画框、盔甲架、静站生物本来就不动，那不是冻结。
        Map<ResourceKey<Level>, Idle> idleMap = IDLE.computeIfAbsent(playerId, k -> new HashMap<>());
        Idle prev = idleMap.get(dim);
        boolean ticking = prev != null && prev.tickSum() != tickSum;
        int idle = (ticking || !entries.isEmpty() || !gone.isEmpty() || present.isEmpty()) ? 0 : (prev == null ? 0 : prev.scans()) + 1;
        idleMap.put(dim, new Idle(idle, tickSum));
        if (idle == IDLE_ALARM_SCANS || (idle > IDLE_ALARM_SCANS && (idle - IDLE_ALARM_SCANS) % IDLE_REWARN_SCANS == 0)) {
            // 报错点：present>0 但 15s 内一个实体的 tickCount 都没前进——暖机票没生效的实证
            StpConfig.warn("frozen-stream alarm: {} — {} present, none ticking for {}s; ticketRadius={} (tier={}) tickets={}",
                    dim.identifier(), present.size(), idle * PUMP_INTERVAL_TICKS / 20, ticketRadius, rawTier, tickets.size());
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
        for (ChunkPos pos : positions) releaseTicket(server, dim, pos, radius);
        if (radii != null) {
            radii.remove(dim);
            if (radii.isEmpty()) TICKET_RADIUS.remove(playerId);
        }
    }

    private static void releaseTicket(ServerLevel level, ChunkPos pos, int radius) {
        try {
            level.getChunkSource().removeTicketWithRadius(WARMUP, pos, radius);
        } catch (Throwable t) {
            StpConfig.warn("releasing warmup ticket failed", t);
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
        return new float[]{(float) e.getX(), (float) e.getY(), (float) e.getZ(), e.getYRot(), head, e.getXRot()};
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