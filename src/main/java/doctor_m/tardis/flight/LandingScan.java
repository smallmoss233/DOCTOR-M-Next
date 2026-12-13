package doctor_m.tardis.flight;

import doctor_m.tardis.console.control.behavior.StabilizerBehavior;
import doctor_m.tardis.data.TardisData;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 落点扫描：实体化前给目的地做两项体检——垂直检测 + 门前检测。
 *
 * <p>垂直检测（每次降落都跑，分两档）：
 * <pre>
 *   稳定器开（完全态）  解卡墙 + 贴地：柱体与方块相交先往上顶，
 *                      再往下探到脚下实心——不卡地里、不飘天上。
 *   稳定器关（基础态）  只解卡墙：落点在半空就随它去，实体化后交给
 *                      坠落逻辑——“飘在天上然后坠落”就是这一档的产物。
 * </pre>
 *
 * <p>门前检测（仅稳定器开启）：正门外被方块堵死时，按
 * 「期望朝向 → 顺时针 90° → 逆时针 90° → 背面」找第一个净空方向自动转过去；
 * 四面全堵就保持原朝向。
 */
public final class LandingScan {

    private LandingScan() {}

    /** 外门柱体占位：1 宽 × 2 高。外观实际占位不同就改这里（以后接外观 config）。 */
    private static final int HEIGHT = 2;
    /** 单方向扫描上限。先 clamp 进世界高度，384 刚好覆盖全程。 */
    private static final int SCAN_LIMIT = 384;

    // ---------- 垂直检测 ----------

    /**
     * 垂直检测：返回校准后的实际落点（不改 data.targetPos()——目的地坐标还是玩家设的）。
     *
     * @param level 目的地维度（调用方已判空）
     */
    public static BlockPos vertical(ServerLevel level, BlockPos target, TardisData data) {
        BlockPos pos = clampY(level, target);

        // 第一档（两档共有）：解卡墙——柱体与实心方块相交就往上顶
        BlockPos unstuck = unstick(level, pos);
        boolean stabilizerOn = StabilizerBehavior.isActive(data);
        if (!unstuck.equals(pos) && !stabilizerOn) {
            TardisFlightEffects.broadcastInteriorMessage(level.getServer(), data,
                    Component.translatable("message.doctor_m.landing.unstuck")
                            .withStyle(ChatFormatting.GRAY));
        }
        pos = unstuck;

        // 第二档（仅完全态）：贴地——往下探到脚下是实心为止
        if (stabilizerOn) {
            BlockPos grounded = ground(level, pos);
            if (!grounded.equals(target)) {
                TardisFlightEffects.broadcastInteriorMessage(level.getServer(), data,
                        Component.translatable("message.doctor_m.stabilizer.vertical_adjusted",
                                        target.getY(), grounded.getY())
                                .withStyle(ChatFormatting.AQUA));
            }
            pos = grounded;
        }
        return pos;
    }

    /** 目标 Y 先夹进世界范围——目的地设在 y=999 也别让后面的扫描跑空趟。 */
    private static BlockPos clampY(ServerLevel level, BlockPos pos) {
        int y = Mth.clamp(pos.getY(), level.getMinY(), level.getMaxY() - HEIGHT);
        return y == pos.getY() ? pos : new BlockPos(pos.getX(), y, pos.getZ());
    }

    /** 往上顶到柱体不与实心方块相交（不越过世界顶部）。 */
    private static BlockPos unstick(ServerLevel level, BlockPos pos) {
        BlockPos p = pos;
        int top = level.getMaxY() - HEIGHT;
        for (int i = 0; i < SCAN_LIMIT && p.getY() < top; i++) {
            if (!intersectsSolid(level, p)) break;
            p = p.above();
        }
        return p;
    }

    /** 往下探到脚下有实心支撑（不越过世界底部）。只穿过空气，不会重新卡进方块。 */
    private static BlockPos ground(ServerLevel level, BlockPos pos) {
        BlockPos p = pos;
        int bottom = level.getMinY();
        for (int i = 0; i < SCAN_LIMIT && p.getY() > bottom; i++) {
            if (isSolid(level, p.below())) break;
            p = p.below();
        }
        return p;
    }

    // ---------- 门前检测 ----------

    /**
     * 门前检测：稳定器开着且正门外被堵时，自动转向净空方向。
     * 偏好顺序：期望朝向 → 顺时针 90° → 逆时针 90° → 背面（就近优先）。
     */
    public static Direction facing(ServerLevel level, BlockPos pos, Direction desired, TardisData data) {
        if (!StabilizerBehavior.isActive(data)) return desired;
        if (doorClear(level, pos, desired)) return desired;

        Direction[] candidates = {
                desired.getClockWise(), desired.getCounterClockWise(), desired.getOpposite()};
        for (Direction candidate : candidates) {
            if (doorClear(level, pos, candidate)) {
                TardisFlightEffects.broadcastInteriorMessage(level.getServer(), data,
                        Component.translatable("message.doctor_m.stabilizer.facing_adjusted")
                                .withStyle(ChatFormatting.AQUA));
                return candidate;
            }
        }
        return desired; // 四面全堵：保持原朝向
    }

    /** 门外一格、门高（HEIGHT）的柱体是否净空。 */
    private static boolean doorClear(ServerLevel level, BlockPos pos, Direction facing) {
        BlockPos front = pos.relative(facing);
        for (int i = 0; i < HEIGHT; i++) {
            if (isSolid(level, front.above(i))) return false;
        }
        return true;
    }

    // ---------- 判定基元 ----------

    /** 柱体 [pos, pos+HEIGHT-1] 是否与实心方块相交。 */
    private static boolean intersectsSolid(ServerLevel level, BlockPos pos) {
        for (int i = 0; i < HEIGHT; i++) {
            if (isSolid(level, pos.above(i))) return true;
        }
        return false;
    }

    /** 有碰撞体积 = 实心（半砖/栅栏/树叶都算；水、雪片、藤蔓不算）。 */
    private static boolean isSolid(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return !state.getCollisionShape(level, pos).isEmpty();
    }
}
