package doctor_m.tardis.data;

import doctor_m.network.DMPayloads;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.behavior.LandingFacingBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisRegistryData;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 主页仪表盘实时推送：玩家开屏发 WatchTardisStatus(true)，这里每 5 tick 推一次。
 * 掉线玩家在下次推送时自动剔除。tick() 挂在服务端 tick（TardisManager.tickAll 旁边一行）。
 */
public final class TardisStatusBroadcaster {
    private TardisStatusBroadcaster() {}

    private static final int INTERVAL_TICKS = 5;
    private static final Map<UUID, Set<UUID>> WATCHERS = new ConcurrentHashMap<>();
    private static final Map<UUID, BlockPos> FLIGHT_START = new ConcurrentHashMap<>();
    private static final Map<UUID, BlockPos> FLIGHT_DEST = new ConcurrentHashMap<>();
    private static int tickCounter = 0;

    public static void setWatching(UUID playerId, UUID tardisId, boolean watching) {
        if (tardisId == null) return;
        if (watching) {
            WATCHERS.computeIfAbsent(tardisId, k -> ConcurrentHashMap.newKeySet()).add(playerId);
        } else {
            Set<UUID> set = WATCHERS.get(tardisId);
            if (set != null) {
                set.remove(playerId);
                if (set.isEmpty()) WATCHERS.remove(tardisId);
            }
        }
    }

    /** 每服务端 tick 调一次。 */
    public static void tick(MinecraftServer server) {
        if (WATCHERS.isEmpty()) return;
        if (++tickCounter < INTERVAL_TICKS) return;
        tickCounter = 0;
        TardisRegistryData reg = TardisManager.getRegistry(server);
        for (UUID tardisId : List.copyOf(WATCHERS.keySet())) {
            TardisData data = reg.get(tardisId);
            Set<UUID> watchers = WATCHERS.get(tardisId);
            if (data == null || watchers == null || watchers.isEmpty()) {
                WATCHERS.remove(tardisId);
                continue;
            }
            DMPayloads.SyncTardisStatus snapshot = snapshot(data);
            for (UUID pid : List.copyOf(watchers)) {
                ServerPlayer player = server.getPlayerList().getPlayer(pid);
                if (player == null) {
                    watchers.remove(pid);   // 掉线自动清理
                    continue;
                }
                ServerPlayNetworking.send(player, snapshot);
            }
        }
    }

    private static DMPayloads.SyncTardisStatus snapshot(TardisData data) {
        UUID id = data.id();
        boolean hasDest = data.hasDestination();
        BlockPos dest = data.targetPos();
        if (!hasDest) {
            FLIGHT_START.remove(id);
            FLIGHT_DEST.remove(id);
        } else {
            BlockPos cached = FLIGHT_DEST.get(id);
            if (cached == null || !cached.equals(dest)) {      // 目的地变了 → 重新记起点
                FLIGHT_DEST.put(id, dest);
                FLIGHT_START.put(id, data.exteriorPos().immutable());
            }
        }
        float progress = 0f;
        if (hasDest) {
            BlockPos start = FLIGHT_START.get(id);
            BlockPos cur = data.exteriorPos();   // ★ 若飞行中 exteriorPos 不动（RWF 实体在动），把这行换成 RWF 实体坐标
            if (start != null && dest != null) {
                double total = dist(start, dest);
                double remain = dist(cur, dest);
                progress = total < 1.0 ? 1f : (float) Mth.clamp(1.0 - remain / total, 0.0, 1.0);
            }
        }
        return new DMPayloads.SyncTardisStatus(
                id, data.exteriorDim(), data.exteriorPos(),
                data.targetDim(), data.targetPos(),
                progress, String.valueOf(data.state()),
                data.exteriorFacing(),
                LandingFacingBehavior.targetFacing(data));
    }

    private static double dist(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dy = a.getY() - b.getY();
        double dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
