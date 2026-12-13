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

/**
 * 飞行状态机。
 *
 * <h2>状态与时序</h2>
 * <pre>
 *   LANDED ──油门>0──► TAKEOFF(360t) ──倒计时结束──► FLYING
 *                                                      │
 *          ┌────────────油门==0───────────────┐         │
 *          ▼                                  │         │
 *      LANDING(400t) ◄────────────────────────┴─────────┘
 *          │
 *          └──倒计时结束──► LANDED(油门归零)
 *
 *   FLYING + 驻车制动拉起 ──► LANDING(100t)（坠机）
 * </pre>
 *
 * <h2>为什么降落一开始就放门</h2>
 * MAT 音效长达 20 秒。若等倒计时结束才放外壳，玩家会先听到声音、后看到门凭空出现。
 * 所以在 {@code startLanding} 里就结算落点坐标 + 放门 + 启动淡入，
 * 音效播放期间门逐渐显形。
 *
 * <h2>可见副作用在哪</h2>
 * 方块与声音都在 {@link TardisFlightEffects} —— 本类只管时序与状态流转。
 */
public final class TardisFlight {

    private TardisFlight() {}

    // =========================================================
    //                      时序常量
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
    //                      速度
    // =========================================================

    /**
     * 当前航速（格/tick）。
     *
     * <p>油门每档翻倍；手刹每拉一档减半（最多按 3 档计）。
     *
     * @param throttle  油门档位（0 = 停）
     * @param handbrake 手刹档位
     */
    public static double speedOf(int throttle, int handbrake) {
        if (throttle <= 0) return 0;
        double base = 2.0 * (1 << throttle);
        return handbrake > 0 ? base / (1 << Math.min(handbrake, 3)) : base;
    }

    /** 每个 tick 朝目的地推进一次（同一维度内才移动）。 */
    /**
     * 每个 tick 朝目的地推进一次（同一维度内才移动）。
     *
     * @return 是否已抵达目的地（含本 tick 刚走到位）。
     *         速度为 0 / 无目的地 / 跨维度未移动 → false。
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
        if (distance < 1e-4) return true;   // ★ 已停在目的地
        // 一步走到位，或按航速朝目标走。用标量算，避免每 tick 给每台飞行中的
        // TARDIS 分配一串 Vec3。
        double scale = (distance <= speed) ? 1.0 : speed / distance;
        BlockPos nextPos = BlockPos.containing(
                fromX + dx * scale,
                fromY + dy * scale,
                fromZ + dz * scale);
        if (!nextPos.equals(current)) {
            data.setExterior(data.exteriorDim(), nextPos, data.exteriorFacing());
        }
        return data.exteriorPos().equals(target);   // ★ 本 tick 刚抵达
    }

    // =========================================================
    //                      状态入口
    // =========================================================

    public static boolean startTakeoff(MinecraftServer server, TardisData data) {
        if (data.isInteriorChanging()) return false;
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
            BlockPos pos = LandingScan.vertical(level, data.exteriorPos(), data);
            Direction facing = LandingScan.facing(level, pos, data.exteriorFacing(), data);
            data.setExterior(data.exteriorDim(), pos, facing);
        }

        TardisFlightEffects.placeExterior(server, data);
        data.setState(TardisState.LANDING, LANDING_TICKS);
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.playSound(server, data, DMSounds.MAT, 1.0f, 1.0f);
        return true;
    }

    public static boolean startCrash(MinecraftServer server, TardisData data) {
        if (data.state() != TardisState.FLYING) return false;
        data.clearDestination();
        TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0);
        data.setThrottle(0);
        applyDestination(server, data);
        TardisFlightEffects.placeExterior(server, data);
        data.setState(TardisState.LANDING, LANDING_TICKS);
        TardisManager.getRegistry(server).setDirty();
        TardisFlightEffects.playSound(server, data, DMSounds.MAT, 1.4f, 0.6f);
        return true;
    }

    // =========================================================
    //                      每 tick 推进
    // =========================================================

    public static void tick(MinecraftServer server, TardisData data) {
        int t = data.stateTicks() - 1;
        switch (data.state()) {
            case TAKEOFF -> tickTakeoff(server, data, t);
            case FLYING  -> tickFlying(server, data, t);
            case LANDING -> tickLanding(server, data, t);
            default      -> {}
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
        data.setState(TardisState.STANDBY, 0);
        data.setThrottle(0);
        TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), 0);
        TardisManager.getRegistry(server).setDirty();
    }

    // =========================================================
    //                      落点结算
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
