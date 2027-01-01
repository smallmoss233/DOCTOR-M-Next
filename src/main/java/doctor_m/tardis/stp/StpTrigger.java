package doctor_m.tardis.stp;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.dimension.TardisDimensions;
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
 * STP 触发器：按玩家与各门的距离维护该玩家的预加载需求集合。
 *
 * <p>需求集合 = 玩家附近所有门各自「对侧维度」的并集。主世界玩家附近有两扇
 * 不同的外门 → 两条需求（两台 TARDIS 的内饰维度），每条独立 request/release，
 * 由 StpServerState 的 (玩家, TARDIS) 集合防重复。玩家在 TARDIS 内饰
 * 维度时该维度专属一台 TARDIS，需求恒为一条（主世界落点）。
 *
 * <p>第三职责：分档扩圈。每 {@link StpConfig#CHECK_INTERVAL} 对玩家附近的每扇门
 * 换一次档。几何规则：<b>距离量近侧门</b>（与触发判断同一把尺），
 * <b>扩圈中心是对侧锚点</b>（区块真正要铺到的位置）。不能拿
 * StpShadowSync 里的 anchor 量距离——那是对侧坐标，与玩家不在同一
 * 维度，量出来是几何噪音（世界流会因此永远卡在远档，出塔脚下只剩 25 块）。
 * 票据无需在此处理：StpDeltaStream 每 2 tick 续期时自动跟随新档位。
 *
 * <p>第四职责：运动闸门。TARDIS 在 RWF 巡航时 exteriorPos 每周期都在变，
 * 追着扩圈 = 泵沿航迹一路入队、客户端池吃内存。外观落点与上一周期相同 → 停稳，
 * 分档扩圈 + 兜底重发照常；变了且上一周期刚看过 → 在飞，每 {@link #MOTION_RESEND_MS}
 * 只补 {@link #MOTION_RADIUS} 一小圈（门后不至于全黑）；变了且很久没看 → 刚落定，
 * 只登记，下周期停稳再走满档。requestPreloadWorld 只在首见调一次，一次性有界。
 *
 * <p>外门索引按外门所在维度建，每检查周期只查玩家所在维度的 TARDIS。
 *
 * <p>线程模型：EXTERIOR_INDEX 只在服务端线程（tick 内建、同周期内查）；
 * 玩家键控的集合用并发结构，forgetPlayer 可从任意线程调用。
 */
public final class StpTrigger {

    private StpTrigger() {}

    /** 兜底重发的最小间隔。客户端 prepare 等待超时 30s，10s 重发足够安全。
     * 原值 1000ms 小于 CHECK_INTERVAL（2s），节流等于失效——每个检查周期
     * 都全量洪泛 + 实体快照，站在门口就是每 2s 一次。 */
    private static final long RESYNC_MIN_INTERVAL_MS = 10_000L;

    /** 巡航中补流节流：检查周期 2s，阈值略放宽让稳态巡航每周期都判为「在动」。 */
    private static final long MOTION_RESEND_MS = 2_500L;
    /** 巡航中补流半径（区块）：3×3，门后不至于全黑。 */
    private static final int MOTION_RADIUS = 1;

    /** 正在预载主世界落点的玩家（内饰内门触发，防重复）。 */
    private static final Set<UUID> WORLD_PRELOADED = ConcurrentHashMap.newKeySet();

    /** 玩家 → 当前世界流的外部维度。清理时必须用它，而不是
     * TardisData.exteriorDim()：后者可能为 null，且玩家可能已不在那台 TARDIS 里。 */
    private static final Map<UUID, ResourceKey<Level>> WORLD_STREAM_DIM = new ConcurrentHashMap<>();

    /** 极速穿门时的兜底重发时间戳（防止黑屏）。 */
    private static final Map<UUID, Long> LAST_RESYNC_MS = new ConcurrentHashMap<>();

    /** 上次检查看到的外观落点：(维度, x, z, 时刻)。变了且上一周期刚看过 = 外观在动。 */
    private record ExteriorSeen(ResourceKey<Level> dim, int x, int z, long atMs) {}
    private static final Map<UUID, ExteriorSeen> LAST_EXTERIOR_SEEN = new ConcurrentHashMap<>();

    /** 外门所在维度 → 该维度上所有有外门位置的 TARDIS。每检查周期重建，
     * 只在服务端线程读写。 */
    private static final Map<ResourceKey<Level>, List<TardisData>> EXTERIOR_INDEX = new HashMap<>();

    public static void tick(MinecraftServer server) {
        // 区块滴灌每 tick 跑，不跟 CHECK_INTERVAL
        StpChunkPump.tick(server);
        if (server.getTickCount() % StpConfig.CHECK_INTERVAL != 0) return;
        ensureExteriorIndex(server);
        long now = System.currentTimeMillis();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (TardisManager.isTardisDimension(player.level().dimension())) {
                tickInsideTardis(server, player, now);
            } else {
                tickOutsideTardis(server, player, now);
            }
        }
    }

    /** 玩家在某台 TARDIS 的内饰里：靠近内门 → 预载外壳落点（单条需求）。 */
    private static void tickInsideTardis(MinecraftServer server, ServerPlayer player, long now) {
        UUID playerId = player.getUUID();
        UUID tardisId = TardisManager.tardisIdFromDimension(player.level().dimension());
        TardisData data = tardisId == null ? null : TardisManager.get(server, tardisId);
        if (data == null) {
            // 数据损坏也不能让标记残留：不清的话以后 add 永远 false，
            // 正常请求路径彻底死掉，只剩兜底重发
            WORLD_PRELOADED.remove(playerId);
            LAST_RESYNC_MS.remove(playerId);
            LAST_EXTERIOR_SEEN.remove(playerId);
            clearWorldStream(playerId);
            return;
        }
        // ★ 清「玩家从外面预载过这台 TARDIS」的记录：不清理的话出去时
        // preloaded.contains 恒 true，将拒绝重新发送 prepare。
        // 只在记录真的存在时调用一次——原实现每 2s 无条件调用，
        // 若 releasePreload 非幂等就是每 2s 重发一次 release 包。
        if (StpServerState.getPreloaded(playerId).contains(tardisId)) {
            StpManager.releasePreload(server, player, data);
        }

        BlockPos pos = player.blockPosition();
        ResourceKey<Level> exteriorDim = data.exteriorDim();
        BlockPos exteriorPos = data.exteriorPos();
        // TARDIS 飞行中/数据不完整时 exterior 可能尚未落定：整条世界流跳过，
        // 等落定后下个周期 add → true 自然补上（自愈，不 NPE）
        boolean canStreamWorld = exteriorDim != null && exteriorPos != null;

        if (isNearInterior(pos, data) && canStreamWorld) {
            // ===== 运动闸门：外观在动就不追着扩圈，泵才不会沿航迹一路入队 =====
            ExteriorSeen seen = LAST_EXTERIOR_SEEN.get(playerId);
            boolean sameSpot = seen != null && seen.dim().equals(exteriorDim)
                    && seen.x() == exteriorPos.getX() && seen.z() == exteriorPos.getZ();
            boolean inMotion = seen != null && !sameSpot && now - seen.atMs() < MOTION_RESEND_MS;
            LAST_EXTERIOR_SEEN.put(playerId,
                    new ExteriorSeen(exteriorDim, exteriorPos.getX(), exteriorPos.getZ(), now));

            if (WORLD_PRELOADED.add(playerId)) {
                // 首次进入触发：完整请求主世界预加载（一次性，即便在飞也有界）
                StpManager.requestPreloadWorld(server, player, exteriorDim, exteriorPos.getX(), exteriorPos.getZ());
                WORLD_STREAM_DIM.put(playerId, exteriorDim);
                LAST_RESYNC_MS.put(playerId, now);
            } else if (sameSpot && dueForResync(playerId, now)) {
                // 极速穿门兜底：WORLD_PRELOADED 残留导致正常请求被跳过。
                // 只在停稳时做：满半径重推围着移动中心发就是沿航迹洪泛
                resyncWorldStream(server, player, data, now);
            }

            // ===== 分档扩圈（世界流）=====
            ServerLevel target = server.getLevel(exteriorDim);
            if (target != null) {
                if (sameSpot) {
                    double dist = Math.sqrt(pos.distSqr(data.interiorPos()));
                    StpChunkPump.expandTo(player, target, exteriorPos.getX(), exteriorPos.getZ(),
                            StpConfig.tierRadius(dist, StpConfig.WORLD_PRELOAD_RADIUS));
                } else if (inMotion) {
                    // 巡航中：每 MOTION_RESEND_MS 补一小圈
                    StpChunkPump.expandTo(player, target, exteriorPos.getX(), exteriorPos.getZ(), MOTION_RADIUS);
                }
                // else：刚到新落点，只登记，下周期停稳走满档
            }
        } else {
            // 远离内门：撤标记 + 撤世界流（原实现漏了 pump/tracking 清理，
            // 残留流会继续给玩家真实所在的维度推影子区块）
            LAST_EXTERIOR_SEEN.remove(playerId);
            WORLD_PRELOADED.remove(playerId);
            LAST_RESYNC_MS.remove(playerId);
            clearWorldStream(playerId);
        }
    }

    /** 玩家不在任何 TARDIS 内饰：按外门索引维护各条内饰需求。 */
    private static void tickOutsideTardis(MinecraftServer server, ServerPlayer player, long now) {
        UUID playerId = player.getUUID();
        ServerLevel level = player.level();
        BlockPos pos = player.blockPosition();
        // 离开内饰：标记和世界流一起撤。原来只 remove 标记，世界流留给
        // StpShadowSync 的僵尸自愈——但自愈只 untrack、不 StpChunkPump.clear。
        LAST_EXTERIOR_SEEN.remove(playerId);
        WORLD_PRELOADED.remove(playerId);
        LAST_RESYNC_MS.remove(playerId);
        clearWorldStream(playerId);
        // 本维度每台外门 TARDIS 是一条独立需求，靠近就请求、离开就释放
        Set<UUID> preloaded = StpServerState.getPreloaded(playerId);
        List<TardisData> candidates = EXTERIOR_INDEX.getOrDefault(level.dimension(), List.of());
        for (TardisData data : candidates) {
            UUID tardisId = data.id();
            if (isNearExterior(pos, data)) {
                if (!preloaded.contains(tardisId)) {
                    StpManager.requestPreload(server, player, data);
                } else if (dueForResync(playerId, now)) {
                    resyncTardisStream(server, player, data, now);
                }
                // ===== 分档扩圈（内饰流）=====
                // 内饰锚点固定，不随 RWF 飞行挪动，无需运动闸门
                if (data.interiorPos() != null) {
                    ResourceKey<Level> interiorDim = ResourceKey.create(
                            Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId));
                    ServerLevel target = server.getLevel(interiorDim);
                    if (target != null) {
                        double dist = Math.sqrt(pos.distSqr(data.exteriorPos()));
                        StpChunkPump.expandTo(player, target, data.interiorPos().getX(), data.interiorPos().getZ(),
                                StpConfig.tierRadius(dist, StpConfig.TARDIS_PRELOAD_RADIUS));
                    }
                }
            } else if (preloaded.contains(tardisId)) {
                StpManager.releasePreload(server, player, data);
                LAST_RESYNC_MS.remove(playerId);
            }
        }
    }

    // ===== 兜底重发 =====

    /** 极速穿门兜底（内饰侧）：强制把影世界主世界同步挂回去并全量铺一次。
     * 调用方已保证外观停稳（sameSpot）。 */
    private static void resyncWorldStream(MinecraftServer server, ServerPlayer player, TardisData data, long now) {
        UUID playerId = player.getUUID();
        ResourceKey<Level> dim = data.exteriorDim();
        BlockPos pos = data.exteriorPos();
        LAST_RESYNC_MS.put(playerId, now);
        StpShadowSync.trackWorld(playerId, dim, pos.getX(), pos.getZ());
        WORLD_STREAM_DIM.put(playerId, dim);
        StpManager.sendPrepare(server, player, playerId, dim, false, StpConfig.WORLD_PRELOAD_RADIUS);
        ServerLevel target = server.getLevel(dim);
        if (target != null) {
            StpChunkPump.enqueueRadius(player, target, pos.getX(), pos.getZ(), StpConfig.WORLD_PRELOAD_RADIUS);
            StpManager.requestEntitySnapshot(server, target, pos.getX(), pos.getZ(), player);
        }
    }

    /** 极速穿门兜底（外面看里面）：强制挂回内饰影世界。 */
    private static void resyncTardisStream(MinecraftServer server, ServerPlayer player, TardisData data, long now) {
        UUID playerId = player.getUUID();
        UUID tardisId = data.id();
        LAST_RESYNC_MS.put(playerId, now);
        if (data.interiorPos() != null) {
            StpShadowSync.trackTardis(playerId, tardisId, data.interiorPos());
        }
        ResourceKey<Level> dimKey = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId));
        StpManager.sendPrepare(server, player, StpManager.interiorSession(tardisId), dimKey, false, StpConfig.TARDIS_PRELOAD_RADIUS);
        ServerLevel target = server.getLevel(dimKey);
        if (target != null && data.interiorPos() != null) {
            StpChunkPump.enqueueRadius(player, target, data.interiorPos().getX(), data.interiorPos().getZ(), StpConfig.TARDIS_PRELOAD_RADIUS);
        }
    }

    private static boolean dueForResync(UUID playerId, long now) {
        return now - LAST_RESYNC_MS.getOrDefault(playerId, 0L) >= RESYNC_MIN_INTERVAL_MS;
    }

    /** 撤掉玩家当前的世界流：pump 队列 + shadow tracking 一起清。
     * 维度取自 WORLD_STREAM_DIM 记录，绝不为 null（untrackWorld(null) 会在
     * ConcurrentHashMap 里抛 NPE）。 */
    private static void clearWorldStream(UUID playerId) {
        ResourceKey<Level> dim = WORLD_STREAM_DIM.remove(playerId);
        if (dim == null) return;
        StpChunkPump.clear(playerId, dim);
        StpShadowSync.untrackWorld(playerId, dim);
    }

    /** 玩家断线：清全部标记。不清则重连后 add 返回 false，
     * 站在内饰门旁预载永远不再触发（得走远再回来才自愈）。 */
    public static void forgetPlayer(UUID playerId) {
        WORLD_PRELOADED.remove(playerId);
        LAST_RESYNC_MS.remove(playerId);
        WORLD_STREAM_DIM.remove(playerId);
        LAST_EXTERIOR_SEEN.remove(playerId);
    }

    // ===== 索引与几何 =====

    private static void ensureExteriorIndex(MinecraftServer server) {
        // 原实现的 indexTick 守卫是死代码：tick 每 tick 只会被调一次，
        // 且 CHECK_INTERVAL 门控已保证每周期至多重建一次
        EXTERIOR_INDEX.clear();
        for (TardisData data : TardisManager.getRegistry(server).all()) {
            if (data.exteriorDim() == null || data.exteriorPos() == null) continue;
            EXTERIOR_INDEX.computeIfAbsent(data.exteriorDim(), k -> new ArrayList<>()).add(data);
        }
    }

    private static boolean isNearExterior(BlockPos pos, TardisData data) {
        return data.exteriorPos() != null && pos.distSqr(data.exteriorPos()) <= StpConfig.PRELOAD_DISTANCE_SQ;
    }

    private static boolean isNearInterior(BlockPos pos, TardisData data) {
        return data.interiorPos() != null && pos.distSqr(data.interiorPos()) <= StpConfig.PRELOAD_DISTANCE_SQ;
    }
}