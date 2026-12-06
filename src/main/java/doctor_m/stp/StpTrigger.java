package doctor_m.stp;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import net.minecraft.core.BlockPos;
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

    public static void tick(MinecraftServer server) {
        // 区块滴灌每 tick 跑，不跟 CHECK_INTERVAL
        StpChunkPump.tick(server);

        if (server.getTickCount() % StpConfig.CHECK_INTERVAL != 0) return;

        ensureExteriorIndex(server);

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
                if (isNearInterior(pos, data)) {
                    if (WORLD_PRELOADED.add(playerId)) {
                        StpManager.requestPreloadWorld(server, player, data.exteriorDim(),
                                data.exteriorPos().getX(), data.exteriorPos().getZ());
                    }
                } else {
                    if (WORLD_PRELOADED.remove(playerId)) {
                        StpChunkPump.clear(playerId, data.exteriorDim());
                        StpShadowSync.untrackWorld(playerId, data.exteriorDim());
                    }
                }
            } else {
                // 玩家不在任何 TARDIS 内饰：内饰侧的「出塔迪斯预载」标记必须撤掉。
                // /tp 等非走门方式离开内饰时，inTardis 分支的「远离内门」清理
                // 永不执行 → 标记僵尸化 → 下次站回内门边 add 返回 false，
                // 主世界预载永不触发。人在外 = 内饰侧标记无意义。
                WORLD_PRELOADED.remove(playerId);

                // 玩家在普通维度：本维度每台外门 TARDIS 是一条独立需求，
                // 靠近就请求、离开就释放（多门 = 多条并存）
                Set<UUID> preloaded = StpServerState.getPreloaded(playerId);
                List<TardisData> candidates = EXTERIOR_INDEX.getOrDefault(level.dimension(), List.of());
                for (TardisData data : candidates) {
                    boolean nearby = isNearExterior(pos, data);
                    UUID tardisId = data.id();
                    if (nearby && !preloaded.contains(tardisId)) {
                        StpManager.requestPreload(server, player, data);
                    } else if (!nearby && preloaded.contains(tardisId)) {
                        StpManager.releasePreload(server, player, data);
                    }
                }
            }
        }
    }

    /** 玩家断线：清 WORLD_PRELOADED。不清则重连后 add 返回 false，
     *  站在内饰门旁预载永远不再触发（得走远再回来才自愈）。 */
    public static void forgetPlayer(UUID playerId) {
        WORLD_PRELOADED.remove(playerId);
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