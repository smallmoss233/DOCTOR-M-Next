package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.ClickType;
import doctor_m.tardis.console.control.ConsoleControlEntity;
import doctor_m.tardis.console.control.ControlBehavior;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.data.TardisData;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * 稳定器：2 档开关（0 = 关，1 = 开）。开关状态就是本控件在 {@link TardisData}
 * 全局档位表里的档位（{@code data.stabilizer()}）——存档、多控制台同步、动画对位
 * 全部免费继承，不需要任何额外字段。
 *
 * <p>开启时：手刹<b>拉到顶</b>且之后不许放松（{@link HandbrakeBehavior#limitTargetTier}），
 * 油门封顶 {@link ThrottleBehavior#STABILIZER_CAP} 档（{@link ThrottleBehavior#limitTargetTier}）。
 *
 * <p>限制是各行为<b>实时查</b>稳定器档位生效的——关闭后自动解除，无需清理。
 */
public final class StabilizerBehavior implements ControlBehavior {

    /** 手刹最高档（0 起算）。 */
    private static final int HANDBRAKE_MAX = ControlTypes.HANDBRAKE.defaultTiers() - 1;

    /** 稳定器是否开启。手刹/油门的夹取钩子实时调它。 */
    public static boolean isActive(TardisData data) {
        return data.stabilizer();
    }

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity,
                              @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        if (newTier <= 0) return;  // 关闭：限制是实时查档位的，自动解除

        MinecraftServer server = level.getServer();
        if (server == null) return;

        // 1. 手刹拉到顶：写全局档位表 + 广播（所有控制台的手刹实体动画同步跳到顶）。
        //    直接写档位表，不走 HandbrakeBehavior 的回调——只动杆子，不触发业务。
        TardisManager.setControlTier(server, data, ControlTypes.HANDBRAKE.id(), HANDBRAKE_MAX);

        // 2. 油门超限压回上限（同样只动杆子，不触发起飞/降落业务）。
        //    飞行中航速由 TardisFlight.speedOf 读档位表折算，一行飞行代码都不用动。
        int throttle = data.tier(ControlTypes.THROTTLE.id());
        if (throttle > ThrottleBehavior.STABILIZER_CAP) {
            TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), ThrottleBehavior.STABILIZER_CAP);
        }

        // 3. 操作者反馈
        if (player != null) {
            player.sendOverlayMessage(Component.translatable("message.doctor_m.stabilizer.on")
                    .withStyle(ChatFormatting.AQUA));
        }
    }
}