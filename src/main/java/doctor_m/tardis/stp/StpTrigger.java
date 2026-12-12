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

/**
 * STP 触发器：按玩家与各门的距离维护该玩家的预加载需求集合。
 *
 * <p>需求集合 = 玩家附近所有门各自「对侧维度」的并集。主世界玩家附近有两扇
 * 不同的外门 → 两条需求（两台 TARDIS 的内饰维度），每条独立 request/release，
 * 由 {@link StpServerState} 的 (玩家, TARDIS) 集合防重复。玩家在 TARDIS 内饰
 * 维度时该维度专属一台 TARDIS，需求恒为一条（主世界落点）。
 *
 * <p>第三职责：分档扩圈。每 {@link StpConfig#CHECK_INTERVAL} 对玩家附近的每扇门
 * 换一次档。几何规则：<b>距离量近侧门</b>（与触发判断同一把尺），
 * <b>扩圈中心是对侧锚点</b>（区块真正要铺到的位置）。不能拿
 * {@link StpShadowSync} 里的 anchor 量距离——那是对侧坐标，与玩家不在同一
 * 维度，量出来是几何噪音（世界流会因此永远卡在远档，出塔脚下只剩 25 块）。
 * 票据无需在此处理：{@link StpDeltaStream} 每 2 tick 续期时自动跟随新档位。
 *
 * <p>外门索引按外门所在维度建，每 tick 只查玩家所在维度的 TARDIS，
 * 开销 O(TARDIS + 玩家 × 该维度 TARDIS 数量)。
 */
public final class StpTrigger {
    private StpTrigger() {}

    /** 正在预加载主世界落点的玩家（内饰内门触发，防重复）。 */
    private static final Set<UUID> WORLD_PRELOADED = new HashSet<>();

    /** 外门所在维度 → 该维度上所有有外门位置的 TARDIS。每 tick 重建一次。 */
    private static final Map<ResourceKey<Level>, List<TardisData>> EXTERIOR_INDEX = new HashMap<>();
    private static long indexTick = Long.MIN_VALUE;

    /** 极速穿门时的兜底重发时间戳（防止黑屏）。每 1 秒最多补发一次。 */
    private static final Map<UUID, Long> LAST_RESYNC_MS = new HashMap<>();

    public static void tick(MinecraftServer server) {
        // 区块滴灌每 tick 跑，不跟 CHECK_INTERVAL
        StpChunkPump.tick(server);
        if (server.getTickCount() % StpConfig.CHECK_INTERVAL != 0) return;
        ensureExteriorIndex(server);
        long now = System.currentTimeMillis();

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ServerLevel level = player.level();
            BlockPos pos = player.blockPosition();
            UUID playerId = player.getUUID();
            boolean inTardis = TardisManager.isTardisDimension(level.dimension());
            if (inTardis) {
                // 玩家在某台 TARDIS 的内饰里：靠近内门 → 预载外壳落点（单条需求）
                UUID tardisId = TardisManager.tardisIdFromDimension(level.dimension());
                if (tardisId == null) continue;
                TardisData data = TardisManager.get(server, tardisId);
                if (data == null) continue;

                // ★ 玩家已经进入了该 TARDIS 内部维度。立刻清理外部（主世界）对该 TARDIS 的预加载记录。
                // 如果不清理，玩家出去时 preloaded.contains 为 true，将拒绝重新发送 prepare。
                StpManager.releasePreload(server, player, data);

                if (isNearInterior(pos, data)) {
                    if (WORLD_PRELOADED.add(playerId)) {
                        // 首次进入触发：完整请求主世界预加载
                        StpManager.requestPreloadWorld(server, player, data.exteriorDim(), data.exteriorPos().getX(), data.exteriorPos().getZ());
                        LAST_RESYNC_MS.put(playerId, now);
                    } else {
                        // ★ 极速穿门兜底：WORLD_PRELOADED 残留导致无法重新请求。
                        // 强制把影世界主世界同步挂回去，并每秒强推一次数据包，防止客户端等 30s 超时。
                        long last = LAST_RESYNC_MS.getOrDefault(playerId, 0L);
                        if (now - last > 1000L) {
                            LAST_RESYNC_MS.put(playerId, now);
                            StpShadowSync.trackWorld(playerId, data.exteriorDim(), data.exteriorPos().getX(), data.exteriorPos().getZ());

                            ServerLevel target = server.getLevel(data.exteriorDim());
                            if (target != null) {
                                StpManager.sendPrepare(server, player, playerId, data.exteriorDim(), false, StpConfig.WORLD_PRELOAD_RADIUS);
                                StpChunkPump.enqueueRadius(player, target, data.exteriorPos().getX(), data.exteriorPos().getZ(), StpConfig.WORLD_PRELOAD_RADIUS);
                                StpManager.requestEntitySnapshot(server, target, data.exteriorPos().getX(), data.exteriorPos().getZ(), player);
                            }
                        }
                    }
                    // ===== 分档扩圈（世界流） =====
                    if (data.exteriorDim() != null && data.exteriorPos() != null) {
                        ServerLevel target = server.getLevel(data.exteriorDim());
                        if (target != null) {
                            double dist = Math.sqrt(pos.distSqr(data.interiorPos()));
                            StpChunkPump.expandTo(player, target,
                                    data.exteriorPos().getX(), data.exteriorPos().getZ(),
                                    StpConfig.tierRadius(dist, StpConfig.WORLD_PRELOAD_RADIUS));
                        }
                    }
                } else {
                    if (WORLD_PRELOADED.remove(playerId)) {
                        StpChunkPump.clear(playerId, data.exteriorDim());
                        StpShadowSync.untrackWorld(playerId, data.exteriorDim());
                        LAST_RESYNC_MS.remove(playerId);
                    }
                }
            } else {
                // 玩家不在任何 TARDIS 内饰：内饰侧的「出塔迪斯预载」标记必须撤掉。
                WORLD_PRELOADED.remove(playerId);
                LAST_RESYNC_MS.remove(playerId);

                // 玩家在普通维度：本维度每台外门 TARDIS 是一条独立需求，
                // 靠近就请求、离开就释放（多门 = 多条并存）
                Set<UUID> preloaded = StpServerState.getPreloaded(playerId);
                List<TardisData> candidates = EXTERIOR_INDEX.getOrDefault(level.dimension(), List.of());
                for (TardisData data : candidates) {
                    boolean nearby = isNearExterior(pos, data);
                    UUID tardisId = data.id();
                    if (nearby) {
                        if (!preloaded.contains(tardisId)) {
                            StpManager.requestPreload(server, player, data);
                        } else {
                            // ★ 极速穿门兜底（外面看里面）：同样强制挂回影世界并补发
                            long last = LAST_RESYNC_MS.getOrDefault(playerId, 0L);
                            if (now - last > 1000L) {
                                LAST_RESYNC_MS.put(playerId, now);
                                StpShadowSync.trackTardis(playerId, tardisId, data.interiorPos());

                                ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId));
                                StpManager.sendPrepare(server, player, tardisId, dimKey, false, StpConfig.TARDIS_PRELOAD_RADIUS);
                                ServerLevel target = server.getLevel(dimKey);
                                if (target != null && data.interiorPos() != null) {
                                    StpChunkPump.enqueueRadius(player, target, data.interiorPos().getX(), data.interiorPos().getZ(), StpConfig.TARDIS_PRELOAD_RADIUS);
                                }
                            }
                        }

                        // ===== 分档扩圈（内饰流） =====
                        if (data.interiorPos() != null) {
                            ResourceKey<Level> interiorDim = ResourceKey.create(
                                    Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId));
                            ServerLevel target = server.getLevel(interiorDim);
                            if (target != null) {
                                double dist = Math.sqrt(pos.distSqr(data.exteriorPos()));
                                StpChunkPump.expandTo(player, target,
                                        data.interiorPos().getX(), data.interiorPos().getZ(),
                                        StpConfig.tierRadius(dist, StpConfig.TARDIS_PRELOAD_RADIUS));
                            }
                        }
                    } else if (preloaded.contains(tardisId)) {
                        StpManager.releasePreload(server, player, data);
                        LAST_RESYNC_MS.remove(playerId);
                    }
                }
            }
        }
    }

    /** 玩家断线：清 WORLD_PRELOADED。不清则重连后 add 返回 false，
     * 站在内饰门旁预载永远不再触发（得走远再回来才自愈）。 */
    public static void forgetPlayer(UUID playerId) {
        WORLD_PRELOADED.remove(playerId);
        LAST_RESYNC_MS.remove(playerId);
    }

    private static void ensureExteriorIndex(MinecraftServer server) {
        long tick = server.getTickCount();
        if (tick == indexTick) return;
        indexTick = tick;
        EXTERIOR_INDEX.clear();
        Collection<TardisData> all = TardisManager.getRegistry(server).all();
        for (TardisData data : all) {
            if (data.exteriorDim() == null || data.exteriorPos() == null) continue;
            EXTERIOR_INDEX.computeIfAbsent(data.exteriorDim(), k -> new ArrayList<>()).add(data);
        }
    }

    private static boolean isNearExterior(BlockPos pos, TardisData data) {
        return pos.distSqr(data.exteriorPos()) <= StpConfig.PRELOAD_DISTANCE_SQ;
    }

    private static boolean isNearInterior(BlockPos pos, TardisData data) {
        return pos.distSqr(data.interiorPos()) <= StpConfig.PRELOAD_DISTANCE_SQ;
    }
}