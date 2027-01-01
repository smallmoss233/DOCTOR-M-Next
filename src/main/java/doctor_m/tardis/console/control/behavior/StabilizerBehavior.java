package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.handler.ControlBehavior;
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
 * <p><b>巡航后门</b>：自动巡航进行中（{@link TardisData#autopilotActive()}）限制整体让路，
 * {@code autoDrive} 可以把档位随便推高（油门 3 / 手刹 1 → 推力 ×6.43）。
 * 巡航一结束限制立刻复活，被推高的档位由 {@code cancelAutopilot} 调 {@link #clampNow} 当场撤回。
 *
 * <p>限制是各行为<b>实时查</b>的：{@link #limitsActive} 是唯一判断入口——
 * 关掉稳定器、或巡航结束，限制自动生效，无需清理。
 */
public final class StabilizerBehavior implements ControlBehavior {

    /** 手刹最高档（0 起算）。 */
    private static final int HANDBRAKE_MAX = ControlTypes.HANDBRAKE.defaultTiers() - 1;

    /** 稳定器开关本身。存档/多控制台同步/绑定判断用它——巡航中它仍然是"开着的"。 */
    public static boolean isActive(TardisData data) {
        return data.stabilizer();
    }

    /**
     * 档位限制此刻是否生效 = 开关开着 且 没在自动巡航。
     * 手刹/油门的夹取钩子、autoDrive 的封顶逻辑都调这个——巡航给电脑开的后门就在这一行。
     */
    public static boolean limitsActive(TardisData data) {
        return data.stabilizer() && !data.autopilotActive();
    }

    /**
     * 把档位表拉回稳定器要求的形态：手刹到顶、油门压回上限。
     * 开稳定器时调；巡航结束时也调（电脑推高的档位瞬间撤回）。
     */
    public static void clampNow(MinecraftServer server, TardisData data) {
        // 直接写档位表，不走 HandbrakeBehavior 的业务回调——只动杆子
        TardisManager.setControlTier(server, data, ControlTypes.HANDBRAKE.id(), HANDBRAKE_MAX);
        if (data.throttle() > ThrottleBehavior.STABILIZER_CAP) {
            TardisManager.setControlTier(server, data, ControlTypes.THROTTLE.id(), ThrottleBehavior.STABILIZER_CAP);
        }
    }

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity, @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        if (newTier <= 0) return; // 关闭：限制是实时查的，自动解除
        MinecraftServer server = level.getServer();
        if (server == null) return;
        if (limitsActive(data)) {
            clampNow(server, data); // 手刹到顶 + 油门压回上限
        }
        // 巡航中开稳定器不夹档位：电脑正用高档位跑，夹了等于掐断巡航
        if (player != null) {
            boolean ap = data.autopilotActive();
            // ★ 旧版用 sendOverlayMessage：overlay 通道弹不出来 → 改走接口 default
            sendActionBar(player, Component.translatable(
                            ap ? "message.doctor_m.stabilizer.on_autopilot" : "message.doctor_m.stabilizer.on")
                    .withStyle(ChatFormatting.AQUA));
        }
    }
}