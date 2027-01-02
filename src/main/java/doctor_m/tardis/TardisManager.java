package doctor_m.tardis;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.tardis.console.control.handler.ControlConstraints;
import doctor_m.tardis.stp.StpServerState;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.console.control.behavior.LandingFacingBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisRegistryData;
import doctor_m.tardis.data.TardisState;
import doctor_m.tardis.dimension.TardisDimensions;
import doctor_m.tardis.door.TardisDoorManager;
import doctor_m.tardis.door.TardisTeleporter;
import doctor_m.tardis.flight.TardisFlight;
import doctor_m.tardis.interior.TardisInteriorManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.entity.EntityTypeTest;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public final class TardisManager {
    private TardisManager() {}

    // ================================================================
    // 清单 / 查询
    // ================================================================

    public static TardisRegistryData getRegistry(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(TardisRegistryData.TYPE);
    }

    public static TardisData get(MinecraftServer server, UUID id) {
        return getRegistry(server).get(id);
    }

    public static TardisData findByExterior(MinecraftServer server, ResourceKey<Level> dim, BlockPos pos) {
        // 每次右键 / 穿门都会走这里。用坐标比较而不是 pos.equals(base.above())：
        // 后者会给每个候选 TARDIS 都分配一个 BlockPos。
        int px = pos.getX();
        int py = pos.getY();
        int pz = pos.getZ();
        for (TardisData d : getRegistry(server).all()) {
            if (!dim.equals(d.exteriorDim())) continue;
            BlockPos base = d.exteriorPos();
            if (base.getX() != px || base.getZ() != pz) continue;
            if (base.getY() == py || base.getY() + 1 == py) return d;
        }
        return null;
    }

    public static TardisData findByInterior(MinecraftServer server, ResourceKey<Level> dim, BlockPos pos) {
        UUID id = tardisIdFromDimension(dim);
        if (id == null) return null;
        TardisData d = getRegistry(server).get(id);
        if (d == null) return null;
        BlockPos base = d.interiorPos();
        return (pos.equals(base) || pos.equals(base.above())) ? d : null;
    }

    public static UUID tardisIdFromDimension(ResourceKey<Level> dim) {
        Identifier id = dim.identifier();
        if (!"doctor_m".equals(id.getNamespace())) return null;
        String p = id.getPath();
        if (!p.startsWith("tardis/")) return null;
        try {
            return UUID.fromString(p.substring("tardis/".length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static boolean isTardisDimension(ResourceKey<Level> dim) {
        return tardisIdFromDimension(dim) != null;
    }

    public static TardisData findContextTardis(MinecraftServer server, ServerPlayer player) {
        UUID interiorId = tardisIdFromDimension(player.level().dimension());
        if (interiorId != null) return get(server, interiorId);
        TardisData nearest = null;
        double bestDistSq = 16.0 * 16.0;
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        for (TardisData d : getRegistry(server).all()) {
            if (!player.level().dimension().equals(d.exteriorDim())) continue;
            BlockPos dp = d.exteriorPos();
            double dx = px - (dp.getX() + 0.5);
            double dy = py - (dp.getY() + 0.5);
            double dz = pz - (dp.getZ() + 0.5);
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                nearest = d;
            }
        }
        return nearest;
    }

    // ================================================================
    // 维度快捷获取
    // ================================================================

    public static ServerLevel getInteriorLevel(MinecraftServer server, TardisData data) {
        ResourceKey<Level> key = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(data.id()));
        return server.getLevel(key);
    }

    public static ServerLevel getOrCreateInteriorLevel(MinecraftServer server, TardisData data) {
        // ★ 防复活：注册表里没这条 = 已注销。任何攥着陈旧 TardisData 的调用方
        // （门 BE / 飞行状态 / 待处理内饰队列）都不得让维度重生。
        // 创建路径不受影响：createNewTardis 先 put 后 ensureInterior，校验天然通过。
        if (getRegistry(server).get(data.id()) == null) {
            return null;
        }
        ResourceKey<Level> key = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(data.id()));
        return TardisDimensions.MANAGER.getOrCreate(server, key);
    }

    // ================================================================
    // 创建 / 恢复 / 删除
    // ================================================================

    public static TardisData createNewTardis(MinecraftServer server, UUID owner,
                                             ResourceKey<Level> exteriorDim, BlockPos exteriorPos,
                                             Direction exteriorFacing) {
        UUID id = UUID.randomUUID();
        BlockPos interiorPos = new BlockPos(0, 64, 0);
        TardisData data = new TardisData(
                id, owner, exteriorDim, exteriorPos, exteriorFacing, interiorPos, exteriorFacing, List.of()
        );
        data.setInteriorBuilt(false);
        data.setTier(ControlTypes.LANDING_FACING.id(), LandingFacingBehavior.tierOf(exteriorFacing));
        getRegistry(server).put(data);
        TardisInteriorManager.ensureInterior(server, data);
        return data;
    }

    public static void delete(MinecraftServer server, UUID id) {
        TardisData data = getRegistry(server).get(id);
        if (data != null) {
            // ★ 断根：先拆外门再注销。外门是 delete 后唯一幸存的 UUID 持有者
            // （内门/备用门随内饰维度一起蒸发），它的 counterpart 字段正是
            // STP 影子同步周期重推 prepare、把刚删维度原样建回来的数据源。
            // 玩家清场不用管：MANAGER.delete → unload 会把内饰里的人传回主世界出生点。
            TardisDoorManager.removeExteriorDoor(server, data);
        }
        getRegistry(server).remove(id);
        StpServerState.clearTardis(id);
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, TardisDimensions.dimensionIdFor(id));
        TardisDimensions.MANAGER.delete(server, key);
    }

    /**
     * 把当前 TARDIS 的飞行状态同步到内饰维度里的控制台 BE，让它通过 NBT 更新包同步到客户端。
     * 客户端渲染器 {@code TardisConsoleRenderer} 用 {@code be.isFlying()} 选择主循环 clip。
     *
     * <p>挂在 {@link #tickAll} 里每 tick 调用一次，内部早退，成本可忽略。
     * 控制台 BE 不在 interiorPos 时需要调整这里的位置（或者改为遍历内饰维度的 BE）。
     */
    public static void syncConsoleFlightState(MinecraftServer server, TardisData data) {
        ServerLevel interior = getInteriorLevel(server, data);
        if (interior == null) return;
        boolean flying = data.state().isFlightPhase();
        // ★ 控制台 BE 的位置：如果不在 interiorPos，改这里
        BlockPos pos = data.interiorPos();
        BlockEntity be = interior.getBlockEntity(pos);
        if (be instanceof TardisConsoleBlockEntity console && console.isFlying() != flying) {
            console.setFlying(flying);
            interior.sendBlockUpdated(pos, be.getBlockState(), be.getBlockState(), 2);
        }
    }


    // ================================================================
    // 路由转发 (保持旧 API 签名兼容)
    // ================================================================

    public static boolean teleportInto(ServerPlayer player, TardisData data) {
        return TardisTeleporter.teleportInto(player, data);
    }

    public static boolean teleportOut(ServerPlayer player, TardisData data) {
        return TardisTeleporter.teleportOut(player, data);
    }

    public static void setDoorOpen(MinecraftServer server, TardisData data, boolean open) {
        TardisDoorManager.setDoorOpen(server, data, open);
    }

    public static void addSpareDoor(MinecraftServer server, TardisData data, BlockPos pos) {
        TardisDoorManager.addSpareDoor(server, data, pos);
    }

    public static void removeSpareDoor(MinecraftServer server, TardisData data, BlockPos pos) {
        TardisDoorManager.removeSpareDoor(server, data, pos);
    }

    public static void promoteSpareDoor(ServerLevel level, TardisData data) {
        TardisDoorManager.promoteSpareDoor(level, data);
    }

    public static void syncDoorAppearance(MinecraftServer server, TardisData data) {
        TardisDoorManager.syncDoorAppearance(server, data);
    }

    public static boolean requestInteriorChange(MinecraftServer server, TardisData data, Identifier newId) {
        return TardisInteriorManager.requestInteriorChange(server, data, newId);
    }

    public static void setDestination(MinecraftServer server, TardisData data,
                                      ResourceKey<Level> dim, BlockPos pos) {
        data.setDestination(dim, pos);
        getRegistry(server).setDirty();
    }

    public static boolean startTakeoff(MinecraftServer server, TardisData data) {
        return TardisFlight.startTakeoff(server, data);
    }

    public static boolean startLanding(MinecraftServer server, TardisData data) {
        return TardisFlight.startLanding(server, data);
    }

    public static boolean startCrash(MinecraftServer server, TardisData data) {
        return TardisFlight.startCrash(server, data);
    }

    public static void tickAll(MinecraftServer server) {
        TardisInteriorManager.tickClearInterior(server);
        Collection<TardisData> registered = getRegistry(server).all();
        if (registered.isEmpty()) return;
        for (TardisData data : List.copyOf(registered)) {
            if (data.isInteriorChanging()) {
                TardisInteriorManager.tickInteriorChange(server, data);
            }
            // ★ RWF 是飞行相位但不走 TardisFlight——由 RwfTardisEntity 自己 tick
            if (data.state().isFlightPhase() && data.state() != TardisState.RWF) {
                TardisFlight.tick(server, data);
            }
            // ★ 同步飞行状态到控制台 BE（客户端渲染器数据源）
            syncConsoleFlightState(server, data);
        }
    }

    public static void setControlTier(MinecraftServer server, TardisData data, String typeId, int tier) {
        tier = ControlConstraints.clamp(data, typeId, tier);
        data.setTier(typeId, tier);
        getRegistry(server).setDirty();
        ServerLevel interior = getInteriorLevel(server, data);
        if (interior == null) return;
        for (ConsoleControlEntity e : interior.getEntities(
                EntityTypeTest.forClass(ConsoleControlEntity.class),
                c -> typeId.equals(c.getControlTypeId()))) {
            e.applyTier(tier);
        }
    }

    // ================================================================
    // 坠毁红罩同步
    // ================================================================

    /**
     * 把 crashed 位批量写到内饰维度所有控件实体上——这是客户端红滤镜的唯一数据源
     * （{@code TardisClientCrashState} 每帧镜像它）。
     *
     * <p>活体翻转的两个调用点都在 {@link TardisFlight}：
     * 撞地置 CRASHED 后写 true、修完置 STANDBY 后写 false。顺序铁律：必须在 setState <b>之后</b>调，
     * 实体端读状态时要看到新值。
     *
     * <p>实体上的位是运行时镜像，不入注册表持久化（不用 setDirty）；
     * 实体重建/读档的对位由 {@code ConsoleControlEntity#syncFromTardis} 兜底。
     * 内饰维度未加载时无事可做——之后实体出生时 syncFromTardis 自然对上。
     */
    public static void broadcastCrashed(MinecraftServer server, TardisData data, boolean crashed) {
        ServerLevel interior = getInteriorLevel(server, data);
        if (interior == null) return;
        for (ConsoleControlEntity e : interior.getEntities(
                EntityTypeTest.forClass(ConsoleControlEntity.class), c -> true)) {
            e.setCrashed(crashed);
        }
    }
}