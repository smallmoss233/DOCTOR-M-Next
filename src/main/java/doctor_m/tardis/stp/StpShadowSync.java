package doctor_m.tardis.stp;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.dimension.TardisDimensions;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 影世界服务端维持器：对每个「玩家 × 对侧维度」组合周期性重推数据流。
 *
 * <p>每个玩家维护一个需求集合：tracked(player) = { (dim, anchor, sessionId) }，
 * 即玩家附近所有门的对侧维度，同维度天然按维度键合并。同步循环对每条目独立判断：
 * 玩家不在该维度 → prepare 重发 + 周期区块重灌 + 周期实体快照。
 *
 * <p>三条流、三种节奏（按开销分层）：prepare 每 2s（dayTime 真值 + prepared
 * 存活兜底）、区块每 6s（客户端 CRC 去重）、实体快照每 10s（创建真值，
 * 与 10Hz 增量流互补）。区块重灌（全量与增量）都按<b>当前档位</b>进行，
 * 不读配置最大值——否则 30s 一次的重灌会把分档悄悄填满。
 *
 * <p>注册：由 StpManager 的 static 块调用 {@link #register()}。
 */
public final class StpShadowSync {
    private StpShadowSync() {}

    private static final int SYNC_INTERVAL_TICKS = 40;
    private static final int CHUNK_REFRESH_EVERY = 3;
    private static final int ENTITY_REFRESH_EVERY = 5;

    /** 单个被跟踪维度：锚点（扫描中心）+ prepare 会话 id。 */
    private static final class TrackedEntry {
        final ResourceKey<Level> dimension;
        final UUID sessionId;
        /** 扫描锚点（内饰门锚点 / 主世界落点，Y 为全高度扫描占位）。 */
        volatile BlockPos anchor;

        TrackedEntry(ResourceKey<Level> dimension, UUID sessionId, BlockPos anchor) {
            this.dimension = dimension;
            this.sessionId = sessionId;
            this.anchor = anchor;
        }
    }

    /** 玩家 → 需求集合（对侧维度 → 条目）。 */
    private static final Map<UUID, Map<ResourceKey<Level>, TrackedEntry>> TRACKED = new ConcurrentHashMap<>();
    private static int clock;
    private static boolean registered;

    public static void register() {
        if (registered) return;
        registered = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            clock++;
            if (clock % SYNC_INTERVAL_TICKS != 0) return;
            if (TRACKED.isEmpty()) return;
            for (Map.Entry<UUID, Map<ResourceKey<Level>, TrackedEntry>> e : TRACKED.entrySet()) {
                ServerPlayer player = server.getPlayerList().getPlayer(e.getKey());
                if (player == null) continue;
                // 摘除僵尸跟踪：玩家已在该维度（走门 / 指令 tp 进入）后条目就不再是
                // 「对侧」。syncEntry 的方向过滤只是跳过发送，条目留着会继续保活
                // 该维度的流/票据/快照请求。人已在 = 摘掉；日后离开 trigger 会重新 track。
                e.getValue().values().removeIf(t -> t.dimension.equals(player.level().dimension()));
                if (e.getValue().isEmpty()) {
                    TRACKED.remove(e.getKey());
                    continue;
                }
                for (TrackedEntry entry : e.getValue().values()) {
                    syncEntry(server, player, entry);
                }
            }
        });
    }

    // ===== 跟踪登记（调用点：StpManager / StpTrigger） =====

    /** 进 TARDIS 预载：跟踪该 TARDIS 内饰维度（sessionId = tardisId）。 */
    public static void trackTardis(UUID player, UUID tardisId, BlockPos interiorPos) {
        ResourceKey<Level> dim = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId));
        trackedOf(player).put(dim, new TrackedEntry(dim, tardisId, interiorPos));
    }

    /** 出 TARDIS 预载：跟踪外壳所在维度（sessionId = playerId）。 */
    public static void trackWorld(UUID player, ResourceKey<Level> dim, int cx, int cz) {
        trackedOf(player).put(dim, new TrackedEntry(dim, player, new BlockPos(cx, 0, cz)));
    }

    /** 玩家离开某台 TARDIS 外门区域：摘掉该 TARDIS 内饰维度条目。 */
    public static void untrackTardis(UUID player, UUID tardisId) {
        Map<ResourceKey<Level>, TrackedEntry> set = TRACKED.get(player);
        if (set == null) return;
        set.remove(ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId)));
        if (set.isEmpty()) TRACKED.remove(player);
    }

    /** 玩家在内饰里远离内门：摘掉该外壳维度条目（否则每 6s 空转重灌）。 */
    public static void untrackWorld(UUID player, ResourceKey<Level> dim) {
        Map<ResourceKey<Level>, TrackedEntry> set = TRACKED.get(player);
        if (set == null) return;
        set.remove(dim);
        if (set.isEmpty()) TRACKED.remove(player);
    }

    /** 玩家断线：摘掉全部跟踪条目。增量流会自愈（pump 首行按 isTracked 清 LAST），
     * 暖机票据由 reconcileTickets 下个泵周期自动释放。 */
    public static void clearPlayer(UUID playerId) {
        TRACKED.remove(playerId);
    }

    /** C2S 区块请求的服务端闸门：只服务玩家正在跟踪、且在<b>满档半径</b>内的区块。
     * 防伪造维度枚举 + 防任意坐标同步强载（DoS 向量）。这里是安全闸不是预算闸——
     * 故意不随档位收紧：实际发送量由泵的排队范围控制，闸门只兜底合法性。
     * 半径内重复请求会命中编码缓存，天然自限，无需再加限流。 */
    public static boolean isWatchedChunk(ServerPlayer player, ResourceKey<Level> dim, int chunkX, int chunkZ) {
        Map<ResourceKey<Level>, TrackedEntry> set = TRACKED.get(player.getUUID());
        if (set == null) return false;
        TrackedEntry e = set.get(dim);
        if (e == null) return false;
        int ax = e.anchor.getX() >> 4;
        int az = e.anchor.getZ() >> 4;
        int r = radiusFor(dim);
        return Math.abs(chunkX - ax) <= r && Math.abs(chunkZ - az) <= r;
    }

    /** 锚点更新（同维度换锚，如玩家挪到另一扇同侧门）：只换锚点不重建条目。 */
    public static void updateAnchor(UUID player, ResourceKey<Level> dim, BlockPos anchor) {
        TrackedEntry e = TRACKED.get(player) == null ? null : TRACKED.get(player).get(dim);
        if (e != null) e.anchor = anchor;
    }

    private static Map<ResourceKey<Level>, TrackedEntry> trackedOf(UUID player) {
        return TRACKED.computeIfAbsent(player, k -> new ConcurrentHashMap<>());
    }

    // ===== 同步 =====
    private static void syncEntry(MinecraftServer server, ServerPlayer player, TrackedEntry entry) {
        // 玩家在该维度 = 这是「真实世界」不是影世界，跳过（方向过滤；
        // 僵尸条目本体已在 register 的循环里摘除，这里是双保险）
        if (player.level().dimension().equals(entry.dimension)) return;
        StpManager.sendPrepare(server, player, entry.sessionId, entry.dimension, false, 0);
        boolean chunkTurn = clock % (SYNC_INTERVAL_TICKS * CHUNK_REFRESH_EVERY) == 0;
        boolean entityTurn = clock % (SYNC_INTERVAL_TICKS * ENTITY_REFRESH_EVERY) == 0;
        if (!chunkTurn && !entityTurn) return;
        ServerLevel level = server.getLevel(entry.dimension);
        if (level == null) return;
        BlockPos anchor = entry.anchor;
        // ===== 增量重灌 =====
        if (chunkTurn) {
            // 档位先取后用：下面的 clear 会连带清掉档位记录，这里先捕获，
            // 重灌时 enqueueRadius 会把它写回。未分档流（tier < 0，未经
            // expandTo 排队的 legacy 路径）按满半径兜底，保证票据 ≥ 排队范围。
            int tier = StpChunkPump.tierOf(player.getUUID(), entry.dimension);
            if (tier < 0) tier = radiusFor(entry.dimension);
            int chunkRound = clock / (SYNC_INTERVAL_TICKS * CHUNK_REFRESH_EVERY);
            // 全量洪泛按条目错相：所有门相位相同 = 同一 tick 一起洪泛，
            // 泵预算均摊后每条流都慢。错相后任一 tick 至多 ⌈N/FULL_FLOOD_EVERY⌉
            // 条流洪泛，预算集中 → 先洪泛的门先铺完。相位 = (sessionId, 维度)
            // 哈希：同一门每轮落同一相位（稳定可预期）。每条流仍每 N 轮恰好
            // 洪泛一次，只是错开轮次。
            int phase = Math.floorMod(entry.sessionId.hashCode() * 31 + entry.dimension.hashCode(), StpConfig.FULL_FLOOD_EVERY);
            boolean fullFlood = chunkRound % StpConfig.FULL_FLOOD_EVERY == phase;
            if (fullFlood) {
                StpChunkPump.clear(player.getUUID(), entry.dimension);
                StpChunkPump.enqueueRadius(player, level, anchor.getX(), anchor.getZ(), tier);
                StpChunkPump.markSwept(player.getUUID(), entry.dimension);
            } else {
                StpChunkPump.enqueueDirty(player, level, anchor.getX(), anchor.getZ(), tier);
            }
        }
        if (entityTurn) {
            StpManager.requestEntitySnapshot(server, level, anchor.getX(), anchor.getZ(), player);
        }
    }

    /** 维度保活查询（TardisDimensions.MANAGER.inUse 第四臂，关门保活刀）：
     * 任一玩家仍跟踪该对侧维度 = 在用，闲置卸载不许收走。关门时 trigger 不发
     * releasePreload（人还在门外站着），跟踪集是唯一「还有人要看」的真值；
     * 摘跟踪后本查询自然翻 false，闲置卸载照常。TRACKED 是
     * ConcurrentHashMap，values() 弱一致遍历安全。 */
    public static boolean isDimensionWatched(ResourceKey<Level> dim) {
        for (Map<ResourceKey<Level>, TrackedEntry> set : TRACKED.values()) {
            if (set.containsKey(dim)) return true;
        }
        return false;
    }

    /** 满档半径：按维度类型区分（主世界大半径 / 内饰小半径）。
     * 只作安全闸（{@link #isWatchedChunk}）与未分档流的兜底——日常排队、
     * 票据、增量清扫都走档位（{@link StpChunkPump#tierOf}），不要在这里取。 */
    private static int radiusFor(ResourceKey<Level> dim) {
        return TardisManager.isTardisDimension(dim) ? StpConfig.TARDIS_PRELOAD_RADIUS : StpConfig.WORLD_PRELOAD_RADIUS;
    }

    // ===== 增量流查询（StpDeltaStream 用） =====

    /** 一个待同步对侧：维度 + 扫描锚点。 */
    record Opposite(ResourceKey<Level> dimension, UUID sessionId, BlockPos anchor) {}

    /** 玩家全部对侧条目（不含玩家所在维度）。 */
    static List<Opposite> oppositesOf(ServerPlayer player) {
        Map<ResourceKey<Level>, TrackedEntry> set = TRACKED.get(player.getUUID());
        if (set == null || set.isEmpty()) return List.of();
        ResourceKey<Level> playerDim = player.level().dimension();
        List<Opposite> out = new ArrayList<>(set.size());
        for (TrackedEntry e : set.values()) {
            if (!playerDim.equals(e.dimension)) {
                out.add(new Opposite(e.dimension, e.sessionId, e.anchor));
            }
        }
        return out;
    }

    static boolean isTracked(UUID playerId) {
        return TRACKED.containsKey(playerId);
    }

    static Set<UUID> trackedPlayers() {
        return Set.copyOf(TRACKED.keySet());
    }
}