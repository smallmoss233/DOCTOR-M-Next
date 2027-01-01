package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.handler.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisState;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * 油门控件。
 *
 * <p>档位同时管两件事：
 * <ul>
 * <li><b>起飞触发</b>：LANDED 时档位从 0 变正数 → {@link TardisManager#startTakeoff}
 * （驻车制动拉起时被拦截，见 {@code ParkingBrakeBehavior}）</li>
 * <li><b>飞行速度</b>：档位写入 {@link TardisData#setThrottle}，
 * 实际航速再被手刹档位折减（见 {@code TardisFlight.speedOf}）</li>
 * </ul>
 *
 * <p>档位归零 + 处于 FLYING → 触发降落。
 *
 * <p>坠机维修中（{@link TardisState#CRASHED}）推杆被拒：拒绝音 + 舱内红字 + 杆弹回 0，
 * 档位不记录——维修倒计时结束时不会自己起飞。
 *
 * <p>稳定器<b>限制生效</b>时（{@link StabilizerBehavior#limitsActive}）封顶 {@link #STABILIZER_CAP} 档
 * （见 {@link #limitTargetTier}）。自动巡航中限制让路，电脑可以推高档位。
 */
public final class ThrottleBehavior implements ControlBehavior {

    /** 稳定器开启时的油门上限（0 起算的第 3 格；如果你说的「第三档」是从 1 数的，改成 2）。 */
    public static final int STABILIZER_CAP = 2;

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity, @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        MinecraftServer server = level.getServer();
        if (server == null) return;
        // ★ 坠机维修中：推杆 = 试图起飞 → startTakeoff 的 CRASHED 分支播拒绝音 + 红字。
        // 档位不记录、杆弹回 0——不学驻车制动的「记档位等条件满足再飞」：
        // 修了 20 分钟突然自己起飞，吓死人。
        if (newTier > 0 && data.state() == TardisState.CRASHED) {
            TardisManager.startTakeoff(server, data); // 专属拒绝音 + 舱内红字（单一真相，拒绝逻辑不复制）
            TardisManager.setControlTier(server, data, entity.getControlTypeId(), 0); // 数据归零 + 杆弹回
            return;
        }
        // 1. 更新档位（速度）
        data.setThrottle(newTier);
        // 2. 从 0 → 正数 且处于 LANDED → 触发起飞
        // 驻车制动拉起时禁止起飞（油门仍然记录，松开制动后按 ParkingBrakeBehavior 处理）
        if (oldTier == 0 && newTier > 0 && data.state() == TardisState.STANDBY) {
            if (data.parkingBrake()) return;
            TardisManager.startTakeoff(server, data);
            return;
        }
        // 3. 归零且处于 FLYING → 触发降落
        // （FLYING tick 里也会兜底检查，这里只是即时响应，不重复触发）
        if (newTier == 0 && data.state() == TardisState.FLYING) {
            TardisManager.startLanding(server, data);
        }
    }

    @Override
    public int limitTargetTier(TardisData data, @Nullable ServerPlayer player, ClickType click, int oldTier, int targetTier) {
        if (StabilizerBehavior.limitsActive(data) && targetTier > STABILIZER_CAP) {
            if (player != null) {
                // ★ 旧版用 sendOverlayMessage：overlay 通道弹不出来 → 改走接口 default
                sendActionBar(player, Component.translatable("message.doctor_m.stabilizer.throttle_capped")
                        .withStyle(ChatFormatting.GOLD));
            }
            return STABILIZER_CAP; // 潜行右键「拉到顶」→ 直接跳到上限而不是原地不动
        }
        return targetTier;
    }

    @Override
    public boolean canInteract(ServerPlayer player, ConsoleControlEntity entity, TardisData data) {
        // 降落过程中 / 更换内饰期间（禁止起飞）锁死控件，其余状态允许操作。
        // ⚠️ CRASHED 不锁——锁了杆推不动，拒绝音效就没机会响。
        return data.state() != TardisState.LANDING && !data.isInteriorChanging();
    }
}