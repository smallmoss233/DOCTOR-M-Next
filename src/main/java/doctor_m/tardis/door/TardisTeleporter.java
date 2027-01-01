package doctor_m.tardis.door;

import doctor_m.tardis.stp.StpManager;
import doctor_m.tardis.stp.StpServerState;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 塔迪斯进出传送。
 *
 * <p>触发几何（与 AbstractTardisDoorBlock.hasCrossedDoorPlane 对齐）：
 * 穿门判定 = 玩家 AABB 水平外扩 0.05 后与「下半门板形状」相交。内外两扇门的
 * 门板位置完全不同，因此进/出落点必须分开标定：
 * <ul>
 *   <li><b>内门</b>：2px 薄板贴在方块背面（背离房间一侧）。{@link #INTO_CLEARANCE}
 *       = 0.5 把落点放在门洞口平面上——距门板 0.525，安全，且「站在门洞里」，
 *       抬脚即进屋。</li>
 *   <li><b>外门</b>：6px 凹坑 + 10px 墙 + 向外延伸的底座。{@link #OUT_CLEARANCE}
 *       必须同时越过触发墙（外扩 0.05 后 ≥ 0.675，即 C ≥ 0.475）和底座外缘
 *       （C ≥ 0.8 + 底座延伸），取 1.2——落在门阶外一步。</li>
 *   <li><b>横向</b>：保留玩家相对门洞中心线的左右偏移（钳制到可通过范围内），
 *       贴着门框进就贴着门框出，不再被吸到中心线。</li>
 * </ul>
 */
public final class TardisTeleporter {

    /** 进门落点：内门中心向房间 0.5——正好落在门洞口平面，距门板 0.525。 */
    private static final double INTO_CLEARANCE = 0.35;
    /** 出门落点：外门中心向外 1.2——越过凹坑触发墙(需 ≥0.475)与底座外缘(0.8+L)。 */
    private static final double OUT_CLEARANCE = 0.85;
    /** 横向偏移上限：门洞净宽 1 格 − 玩家 0.6 → ±0.2。 */
    private static final double MAX_LATERAL = 0.2;

    private static final Map<UUID, Long> GUARD = new HashMap<>();
    private static final int GUARD_TICKS = 20;

    private TardisTeleporter() {}

    private static boolean isGuarded(MinecraftServer server, UUID playerId) {
        Long until = GUARD.get(playerId);
        return until != null && server.getTickCount() < until;
    }

    private static void setGuard(MinecraftServer server, UUID playerId) {
        GUARD.put(playerId, (long) (server.getTickCount() + GUARD_TICKS));
    }

    public static boolean teleportInto(ServerPlayer player, TardisData data) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return false;
        if (isGuarded(server, player.getUUID())) return false;
        if (!data.interiorBuilt() || data.isInteriorChanging()) return false;
        if (data.exteriorPos() == null) return false;
        ServerLevel interior = TardisManager.getOrCreateInteriorLevel(server, data);
        if (interior == null) return false;
        StpManager.notifyEnteringInterior(player, data);

        // 玩家正对外壳门走：行进方向 = exteriorFacing 反向（FACING 朝外）
        double lateral = lateralOffset(player, data.exteriorPos(), data.exteriorFacing().getOpposite());
        double[] spot = landingSpot(data.interiorPos(), data.interiorFacing(), lateral, INTO_CLEARANCE);

        float newYRot = computeTeleportYRot(player, data.exteriorFacing(), data.interiorFacing());
        float newXRot = player.getXRot();
        player.teleportTo(interior, spot[0], spot[1], spot[2], Set.of(), newYRot, newXRot, false);
        setGuard(server, player.getUUID());
        StpServerState.removePreloaded(player.getUUID(), data.id());
        return true;
    }

    public static boolean teleportOut(ServerPlayer player, TardisData data) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return false;
        if (isGuarded(server, player.getUUID())) return false;
        if (data.exteriorDim() == null || data.exteriorPos() == null) return false;
        ServerLevel exterior = server.getLevel(data.exteriorDim());
        if (exterior == null) return false;
        StpManager.notifyEnteringWorld(player, data.exteriorDim());

        // 玩家从屋内走向内门：行进方向 = interiorFacing 反向（FACING 朝房间内）
        double lateral = lateralOffset(player, data.interiorPos(), data.interiorFacing().getOpposite());
        double[] spot = landingSpot(data.exteriorPos(), data.exteriorFacing(), lateral, OUT_CLEARANCE);

        float newYRot = computeTeleportYRot(player, data.interiorFacing(), data.exteriorFacing());
        float newXRot = player.getXRot();
        player.teleportTo(exterior, spot[0], spot[1], spot[2], Set.of(), newYRot, newXRot, false);
        setGuard(server, player.getUUID());
        StpServerState.removePreloaded(player.getUUID(), data.id());
        return true;
    }

    /**
     * 玩家相对门洞中心线的横向偏移（行进方向右侧为正），穿门时原样带到对侧门洞。
     *
     * @param travel 玩家穿门时的行进方向
     */
    private static double lateralOffset(ServerPlayer player, BlockPos door, Direction travel) {
        Direction right = travel.getClockWise();
        double dx = player.getX() - (door.getX() + 0.5);
        double dz = player.getZ() - (door.getZ() + 0.5);
        double lateral = dx * right.getStepX() + dz * right.getStepZ();
        return Mth.clamp(lateral, -MAX_LATERAL, MAX_LATERAL);
    }

    /** 落点 = 门中心 + 前向距离 + 横向偏移，返回 {x, y, z}。 */
    private static double[] landingSpot(BlockPos door, Direction exitFacing, double lateral, double clearance) {
        Direction right = exitFacing.getClockWise();
        double x = door.getX() + 0.5 + exitFacing.getStepX() * clearance + right.getStepX() * lateral;
        double z = door.getZ() + 0.5 + exitFacing.getStepZ() * clearance + right.getStepZ() * lateral;
        return new double[]{x, door.getY(), z};
    }

    private static float computeTeleportYRot(ServerPlayer player, Direction fromDoorFacing, Direction toDoorFacing) {
        float forwardYaw = fromDoorFacing.getOpposite().toYRot();
        float relativeYaw = Mth.wrapDegrees(player.getYRot() - forwardYaw);
        return Mth.wrapDegrees(toDoorFacing.toYRot() + relativeYaw);
    }
}