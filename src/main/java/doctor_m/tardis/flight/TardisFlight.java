package doctor_m.tardis.flight;

import doctor_m.register.DMSounds;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.console.control.behavior.LandingFacingBehavior;
import doctor_m.tardis.console.control.behavior.StabilizerBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisState;
import doctor_m.tardis.door.TardisDoorManager;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 飞行状态机。
 *
 * <h2>状态与时序</h2>
 * <pre>
 * LANDED ──油门>0──► TAKEOFF(360t) ──倒计时结束──► FLYING
 * │                                   │
 * └────── LANDING(400t) ◄──油门==0/抵达──┤
 * │                                   │
 * └──倒计时结束──► LANDED │ 驻车制动拉起   ▼
 *                         CRASHING(重力坠落) ──撞地砸坑──► CRASHED(24000t) ──► LANDED
 * </pre>
 *
 * <h2>RWF 例外</h2>
 * {@code TardisState.RWF}（真实世界飞行）也是飞行相位，但由 {@link doctor_m.tardis.flight.RwfManager}
 * 与 RwfTardisEntity 驱动，本类的 tick / 起飞入口一律跳过它。
 *
 * <h2>坠机红罩同步</h2>
 * 控件实体的 synced crashed 位是客户端红滤镜的唯一数据源（{@code TardisClientCrashState} 每帧镜像它）。
 * 本类负责活体翻转的两个广播点：
 * <ul>
 * <li>{@code finishCrash}：撞地置 CRASHED 后 {@code broadcastCrashed(true)} —— 红罩当场点亮</li>
 * <li>{@code tickCrashed} 修复分支：置 STANDBY 后 {@code broadcastCrashed(false)} —— 红罩当场退掉</li>
 * </ul>
 * 实体重建 / 读档时的对位由 {@code ConsoleControlEntity#syncFromTardis} 兜底，不在此处重复。
 * 顺序铁律：broadcast 永远排在 setState <b>之后</b>——其他逻辑读 state 时要看到新值。
 *
 * <h2>为什么降落一开始就放门</h2>
 * MAT 音效长达 20 秒。若等倒计时结束才放外壳，玩家会先听到声音、后看到门凭空出现。
 * 所以在 {@code startLanding} 里就结算落点坐标 + 落点体检（LandingScan）+ 放门 + 启动淡入，
 * 音效播放期间门逐渐显形。
 *
 * <h2>坠机不走红毯</h2>
 * 坠机有自己的管线：不用罗盘朝向、不走 LandingScan 落点体检——坠机要的就是失控，
 * 别让布置步（垂直检测/门前检测）把它救了。
 *
 * <h2>可见副作用在哪</h2>
 * 方块与声音都在 {@link TardisFlightEffects} —— 本类只管时序与状态流转。
 */
public final class TardisFlight {
    private TardisFlight() {}

    // =========================================================
    // 时序常量
    // =========================================================

    /** 起飞时长（tick）= DEMAT 音效时长 18 秒。 */
    private static final int TAKEOFF_TICKS = 360;

    /** 降落时长（tick）= MAT 音效时长 20 秒。 */
    private static final int LANDING_TICKS = 400;

    /** 飞行循环音效间隔（tick）。 */
    private static final int FLYING_SOUND_INTERVAL = 50;

    /** 起飞后多久开始淡出外壳（前面的时间留给关门动画）。 */
    private static final int FADE_START_DELAY = 30;

    // =========================================================
    // 坠机参数
    // =========================================================

    /** 坠落起点：目的地上空多少格。 */
    private static final int CRASH_HEIGHT = 64;

    /** 崩溃维修时长：1 个游戏日 = 20 分钟。 */
    private static final int CRASHED_TICKS = 24000;

    /** 坠机坑半径。 */
    private static final int CRASH_CRATER_RADIUS = 3;

    /** 坠落末速上限（格/tick）。 */
    private static final double CRASH_MAX_SPEED = 8.0;

    /**
     * 坠机维修期间回廊钟间隔（tick）：2.5 秒 = 50t。24000 % 50 == 0，整除无残拍。
     * 与客户端红罩呼吸同拍（DayFraction 一天 480 拍 → 50t 周期），钟声与红光感知上同步。
     */
    private static final int CLOISTER_INTERVAL_TICKS = 50;

    // =========================================================
    // 速度
    // =========================================================

    /**
     * 当前航速（格/tick）。
     *
     * <p>油门每档翻倍；手刹每拉一档减半（最多按 3 档计）。
     *
     * @param throttle 油门档位（0 = 停）
     * @param handbrake 手刹档位
     */
    public static double speedOf(int throttle, int handbrake) {
        if (throttle <= 0) return 0;
        double base = 2.0 * (1 << throttle);
        return handbrake > 0 ? base / (1 << Math.min(handbrake, 3)) : base;
    }

    // =========================================================
    // 位移
    // =========================================================

    /**
     * 每个 tick 朝目的地推进一次（同一维度内才移动）。
     *
     * @return 是否已抵达目的地（含本 tick 刚走到位）。
     * 速度为 0 / 无目的地 / 跨维度未移动 → false。
     */
    private static boolean tickMovement(MinecraftServer server, TardisData data) {
        double speed = speedOf(data.throttle(), data.handbrake());
        if (speed <= 0) return false;
        if (!data.hasDestination()) return false;
        if (!data.exteriorDim().equals(data.targetDim())) return false;
        BlockPos current = data.exteriorPos();
        BlockPos target = data.targetPos();
        double fromX = current.getX() + 0.5;
        double fromY = current.getY() + 0.5;
        double fromZ = current.getZ() + 0.5;
        double dx = (target.getX() + 0.5) - fromX;
        double dy = (target.getY() + 0.5) - fromY;
        double dz = (target.getZ() + 0.5) - fromZ;
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (distance < 1e-4) return true; // ★ 已停在目的地
        // 一步走到位，或按航速朝目标走。用标量算，避免每 tick 给每台飞行中的
        // TARDIS 分配一串 Vec3。
        double scale = (distance <= speed) ? 1.0 : speed / distance;
        BlockPos nextPos = BlockPos.containing(
                fromX + dx * scale, fromY + dy * scale, fromZ + dz * scale);
        if (!nextPos.equals(current)) {
            data.setExterior(data.exteriorDim(), nextPos, data.exteriorFacing());
        }
        return data.exteriorPos().equals(target); // ★ 本 tick 刚抵达
    }

    // =========================================================
    // 状态入口
    // =========================================================

    public static boolean startTakeoff(MinecraftServer server, TardisData data) {
        if (data.isInteriorChanging()) return false;
        // ★ RWF 飞行中：外壳实体正骑在天上，禁止再走 DEMAT（防御纵深——
        //   下面的 STANDBY 检查其实已覆盖，显式写出来做意图文档）。
        if (data.state() == TardisState.RWF) return false;
        // ★ 坠毁维修中：一切起飞尝试（推油门/指令/遥控器）一律失败 + 故障音 + 红字。
        if (data.state() == TardisState.CRASHED) {
            TardisFlightEffects.playInteriorSound(server, data, DMSounds.TAKEOFF, 1.0f, 1.0f);
            TardisFlightEffects.broadcastInteriorMessage(server, data,
                    Component.translatable("message.doctor_m.tardis.crashed.start_denied")
                            .withStyle(ChatFormatting.RED));
            return false;
        }
        // 仅待机（通电且已着陆）可起飞：关机、飞行相位、换内饰中一律拒绝。
        if (data.state() != TardisState.STANDBY) return false;
        TardisDoorManager.setDoorOpen(server, data, false);
        data.setState(TardisState.TAKEOFF, TAKEOFF_TICKS);
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.playSound(server, data, DMSounds.DEMAT, 1.0f, 1.0f);
        return true;
    }

    public static boolean startLanding(MinecraftServer server, TardisData data) {
        if (data.state() != TardisState.FLYING) return false;
        applyDestination(server, data);
        ServerLevel level = server.getLevel(data.exteriorDim());
        if (level != null) {
            // 目的地维度已卸载 → 跳过体检按原坐标硬落
            BlockPos pos = LandingScan.vertical(level, data.exteriorPos(), data);
            Direction facing = LandingScan.facing(level, pos, data.exteriorFacing(), data);
            data.setExterior(data.exteriorDim(), pos, facing); // 校准写回
        }
        TardisFlightEffects.placeExterior(server, data);
        data.setState(TardisState.LANDING, LANDING_TICKS);
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.playSound(server, data, DMSounds.MAT, 1.0f, 1.0f);
        return true;
    }

    /**
     * 坠机：飞行中拉驻车制动触发。有目的地就坠在目的地上空（跨维也跟过去），
     * 没有就坠在原地——升到 CRASH_HEIGHT 快速现形（无 400t 淡入，硬出场）→
     * CRASHING 重力坠落 → 撞地砸坑、外门坐进坑底 → CRASHED 维修 1 游戏日。
     *
     * <p>不走 applyDestination 的罗盘朝向、不走 LandingScan——坠机要的就是失控，
     * 别让布置步把它救了。
     *
     * <p>红罩点亮发生在撞地结算（{@link #finishCrash}），不在本方法——半空中的坠落
     * 阶段还没进维修期，红罩提前亮反而穿帮。
     */
    public static boolean startCrash(MinecraftServer server, TardisData data) {
        if (data.state() != TardisState.FLYING) return false;
        TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0); // 收油门（数据 + 杆）
        TardisFlightEffects.removeExterior(server, data); // 保险：飞行中外门本就拆了，改坐标前必须无残留
        // 有目的地 → 坠在目的地上空；没有 → 坠在原地。不应用罗盘朝向。
        if (data.hasDestination()) {
            data.setExterior(data.targetDim(), data.targetPos(), data.exteriorFacing());
            data.clearDestination();
        }
        ServerLevel level = server.getLevel(data.exteriorDim());
        if (level == null) return startLanding(server, data); // 目的地维度没加载：退化成普通降落，别卡死天上
        // 升到坠落起点
        BlockPos pos = data.exteriorPos();
        int highY = Mth.clamp(pos.getY() + CRASH_HEIGHT, level.getMinY() + 2, level.getMaxY() - 4);
        data.setExterior(data.exteriorDim(), new BlockPos(pos.getX(), highY, pos.getZ()), data.exteriorFacing());
        TardisFlightEffects.placeExterior(server, data); // ★ 快速现形
        data.setState(TardisState.CRASHING, 0); // stateTicks 从 0 递减，elapsed = -remaining
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.broadcastInteriorMessage(server, data,
                Component.translatable("message.doctor_m.tardis.crash.begin")
                        .withStyle(ChatFormatting.RED));
        return true;
    }

    // =========================================================
    // 每 tick 推进
    // =========================================================

    public static void tick(MinecraftServer server, TardisData data) {
        // ★ RWF 不归本状态机管（RwfTardisEntity 自己 tick）——防御纵深，
        //   TardisManager.tickAll 已在调用前拦掉，这里再拦一次。
        if (data.state() == TardisState.RWF) return;
        int t = data.stateTicks() - 1;
        switch (data.state()) {
            case TAKEOFF -> tickTakeoff(server, data, t);
            case FLYING -> tickFlying(server, data, t);
            case LANDING -> tickLanding(server, data, t);
            case CRASHING -> tickCrashing(server, data, t);
            case CRASHED -> tickCrashed(server, data, t);
            default -> {}
        }
    }

    /** 起飞：30t 关门动画后按 DEMAT 脉冲轨道淡出外壳，轨道播完（起飞后 215t）移除方块。 */
    private static void tickTakeoff(MinecraftServer server, TardisData data, int remaining) {
        int elapsed = TAKEOFF_TICKS - remaining;
        if (elapsed == FADE_START_DELAY) {
            TardisFlightEffects.startFadeOut(server, data);
        }
        if (elapsed == FADE_START_DELAY + TardisFadeTracks.DEMAT_DURATION_TICKS) {
            TardisFlightEffects.removeExterior(server, data);
        }
        if (remaining > 0) {
            data.setStateTicks(remaining);
            return;
        }
        data.setState(TardisState.FLYING, 0);
        TardisManager.getRegistry(server).setDirty();
    }

    /** 飞行：推进位移、稳定器抵达自动降落、按油门决定降落、循环播放飞行音效。 */
    private static void tickFlying(MinecraftServer server, TardisData data, int remaining) {
        boolean arrived = tickMovement(server, data);
        // ★ 稳定器自动降落：抵达 → 稳定器收油门（杆动画归零）→ LANDING。
        if (arrived && StabilizerBehavior.isActive(data)) {
            // 走广播版归零：数据 + 杆一起落。直写不广播，杆会一直停在第三格。
            TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0);
            startLanding(server, data);
            TardisManager.getRegistry(server).setDirty();
            TardisFlightEffects.broadcastInteriorMessage(server, data,
                    Component.translatable("message.doctor_m.stabilizer.auto_landing")
                            .withStyle(ChatFormatting.AQUA));
            return;
        }
        // 油门归零 → 立即降落（不等倒计时）
        if (data.throttle() == 0) {
            startLanding(server, data);
            TardisManager.getRegistry(server).setDirty();
            return;
        }
        if (remaining > 0) {
            data.setStateTicks(remaining);
            return;
        }
        TardisFlightEffects.playInteriorSound(server, data, DMSounds.FLY, 0.8f, 1.0f);
        data.setStateTicks(FLYING_SOUND_INTERVAL);
    }

    /** 降落：门在进入 LANDING 时已放好，这里只需等倒计时。 */
    private static void tickLanding(MinecraftServer server, TardisData data, int remaining) {
        if (remaining > 0) {
            data.setStateTicks(remaining);
            return;
        }
        data.setState(TardisState.STANDBY, 0); // 广播版归零：数据 + 杆一起落。⚠️ 别再补 data.setThrottle(0) 直写——
        // 直写排在前面会把值悄悄写掉，广播版一看值没变就短路 return，杆动画永远不发。
        TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0);
        TardisManager.getRegistry(server).setDirty();
    }

    /** 坠落：重力加速下移，撞到实心/世界底部 → 砸坑 + CRASHED。 */
    private static void tickCrashing(MinecraftServer server, TardisData data, int remaining) {
        ServerLevel level = server.getLevel(data.exteriorDim());
        BlockPos current = data.exteriorPos();
        if (level == null) {
            finishCrash(server, data, current);
            return;
        }
        // 维度中途卸载：就地判撞
        int elapsed = -remaining; // setState(0) 起跳，递增
        int speed = (int) Math.min(1 + elapsed / 5.0, CRASH_MAX_SPEED); // 重力加速：1 → 8 格/tick
        for (int i = 0; i < speed; i++) { // 逐格探，防高速穿模
            BlockPos below = current.below();
            if (below.getY() < level.getMinY()) {
                finishCrash(server, data, current);
                return;
            }
            if (solid(level, below)) {
                finishCrash(server, data, below);
                return;
            }
            current = below;
        }
        // 本 tick 没撞：外门整体下移。顺序铁律：先拆旧位（removeExterior 读的是 data 里的旧坐标）
        TardisFlightEffects.removeExterior(server, data);
        data.setExterior(data.exteriorDim(), current, data.exteriorFacing());
        TardisFlightEffects.placeExterior(server, data);
        data.setStateTicks(remaining); // 倒计时递减 → elapsed 增长，重力加速靠它
    }

    /**
     * 撞地结算：砸坑 → 外门坐进坑底 → CRASHED 维修计时开始 → 广播 crashed 位点亮红罩。
     *
     * <p>红罩点亮就在这一帧：{@code broadcastCrashed(true)} 排在 setState 之后，
     * 客户端（TardisClientCrashState 每 10 帧重扫）最迟半秒内接上，坠机当场见红。
     */
    private static void finishCrash(MinecraftServer server, TardisData data, BlockPos surface) {
        ServerLevel level = server.getLevel(data.exteriorDim());
        TardisFlightEffects.removeExterior(server, data); // 先拆旧位（data 还指着坠落坐标）
        if (level != null) {
            int r = CRASH_CRATER_RADIUS;
            // 砸坑：球形炸掉半径内方块，不掉落（碎块粒子补视觉）
            for (BlockPos p : BlockPos.betweenClosed(surface.offset(-r, -r, -r), surface.offset(r, r, r))) {
                if (p.distSqr(surface) > (double) r * r) continue;
                BlockState st = level.getBlockState(p);
                if (st.isAir() || st.getDestroySpeed(level, p) < 0) continue; // 空气 / 基岩砸不穿
                if (st.getCollisionShape(level, p).isEmpty()) continue;      // 草和花不配挨砸
                level.levelEvent(2001, p, Block.getId(st)); // 碎块粒子 + 破坏音
                level.setBlock(p, Blocks.AIR.defaultBlockState(), 3);
            }
        }
        // 坐进坑底：从撞击点往下找实心支撑（坑砸出来后自然下沉几格）
        BlockPos rest = surface;
        if (level != null) {
            while (rest.getY() > level.getMinY() && level.getBlockState(rest.below()).getCollisionShape(level, rest.below()).isEmpty()) {
                rest = rest.below();
            }
            level.setBlock(rest, Blocks.AIR.defaultBlockState(), 3); // 外门柱 1×2 头顶清场
            level.setBlock(rest.above(), Blocks.AIR.defaultBlockState(), 3);
        }
        data.setExterior(data.exteriorDim(), rest, data.exteriorFacing());
        TardisFlightEffects.placeExterior(server, data);
        data.setState(TardisState.CRASHED, CRASHED_TICKS);
        TardisManager.getRegistry(server).setDirty();
        TardisManager.broadcastCrashed(server, data, true); // ★ 撞地这帧：活体点亮客户端红罩
        TardisFlightEffects.playSound(server, data, SoundEvents.GENERIC_EXPLODE.value(), 1.4f, 0.7f);
        TardisFlightEffects.playInteriorSound(server, data, SoundEvents.GENERIC_EXPLODE.value(), 1.0f, 0.5f);
        TardisFlightEffects.spawnCrashEffects(server, data); // 撞击瞬间先来一撮大的
        TardisFlightEffects.broadcastInteriorMessage(server, data,
                Component.translatable("message.doctor_m.tardis.crash.impact")
                        .withStyle(ChatFormatting.RED));
    }

    /**
     * 崩溃维修：倒计时 1 游戏日，控制台每秒冒烟 + 火花，回廊钟每 2.5s 一响；
     * 结束回 STANDBY，并广播 crashed=false 当场退掉客户端红罩。
     */
    private static void tickCrashed(MinecraftServer server, TardisData data, int remaining) {
        if (remaining > 0) {
            data.setStateTicks(remaining);
            if (remaining % 20 == 0) TardisFlightEffects.spawnCrashEffects(server, data);
            if (remaining % CLOISTER_INTERVAL_TICKS == 0) {
                TardisFlightEffects.playInteriorSound(server, data, DMSounds.CLOISTER, 1.0f, 1.0f);
            }
            return;
        }
        data.setState(TardisState.STANDBY, 0);
        TardisManager.broadcastCrashed(server, data, false); // ★ 修完这帧：活体退红，别等实体重建
        TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0);
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.broadcastInteriorMessage(server, data,
                Component.translatable("message.doctor_m.tardis.crash.repaired")
                        .withStyle(ChatFormatting.GREEN));
    }

    private static boolean solid(ServerLevel level, BlockPos pos) {
        return !level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    // =========================================================
    // 调试直通车（状态咽喉：翻转 + 广播必须同处）
    // =========================================================

    /**
     * 调试用：跳过坠落动画，直接把待机中的 TARDIS 打进 CRASHED 维修期。
     * 外壳原地不动（不走 finishCrash 的砸坑流程）。
     *
     * @return false = 换内饰中或不在待机状态，拒绝。
     */
    public static boolean forceCrash(MinecraftServer server, TardisData data) {
        if (data.isInteriorChanging() || data.state() != TardisState.STANDBY) return false;
        data.setState(TardisState.CRASHED, CRASHED_TICKS);
        TardisManager.getRegistry(server).setDirty();
        TardisManager.broadcastCrashed(server, data, true); // ★ 同 finishCrash：翻转后广播，红罩当场点亮
        return true;
    }

    /**
     * 调试用：立即完成维修，CRASHED → STANDBY，效果与 tickCrashed 自然修完完全一致。
     *
     * @return false = 当前不在坠毁状态，拒绝。
     */
    public static boolean forceRepair(MinecraftServer server, TardisData data) {
        if (data.state() != TardisState.CRASHED) return false;
        data.setState(TardisState.STANDBY, 0);
        TardisManager.broadcastCrashed(server, data, false); // ★ 同 tickCrashed 修复分支：翻转后广播，红罩当场退
        TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0);
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.broadcastInteriorMessage(server, data,
                Component.translatable("message.doctor_m.tardis.crash.repaired")
                        .withStyle(ChatFormatting.GREEN));
        return true;
    }

    // =========================================================
    // 落点结算
    // =========================================================

    /**
     * 把目的地结算进 {@code exteriorPos}，并采用降落朝向罗盘指定的朝向。
     *
     * <p>没有目的地时"原地降落"，但仍会应用罗盘朝向。
     */
    private static void applyDestination(MinecraftServer server, TardisData data) {
        Direction landingFacing = LandingFacingBehavior.targetFacing(data);
        if (data.hasDestination()) {
            data.setExterior(data.targetDim(), data.targetPos(), landingFacing);
            data.clearDestination();
        } else {
            data.setExterior(data.exteriorDim(), data.exteriorPos(), landingFacing);
        }
        TardisManager.getRegistry(server).setDirty();
    }
}