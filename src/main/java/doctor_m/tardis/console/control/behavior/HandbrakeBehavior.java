package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.handler.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * 手刹控件。
 *
 * <p>3 档（0 = 松开）。拉得越紧飞行越慢：每拉一档，航速减半 ——
 * {@code 实际航速 = 基础航速 / 2^手刹档位}（折减在 {@code TardisFlight.speedOf} 里做）：
 * <pre>
 *   档位 0 → 全速        档位 2 → 1/4 速
 *   档位 1 → 1/2 速      档位 3 → 1/8 速
 * </pre>
 *
 * <p>任何状态都可以操作（落地时预设、飞行中随时拉紧），只写状态不触发事件。
 *
 * <p>稳定器<b>限制生效</b>时（{@link StabilizerBehavior#limitsActive}，= 开关开着 且 没在自动巡航）
 * <b>只许紧不许松</b>：任何把档位往下拉的点击被夹回当前档（见 {@link #limitTargetTier}）；
 * 稳定器开启那一刻手刹会被程序拉到顶。自动巡航中限制让路，电脑可以随便松手刹加速。
 */
public final class HandbrakeBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity, @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        data.setHandbrake(newTier);
    }

    @Override
    public int limitTargetTier(TardisData data, @Nullable ServerPlayer player, ClickType click, int oldTier, int targetTier) {
        if (StabilizerBehavior.limitsActive(data) && targetTier < oldTier) {
            if (player != null) {
                // ★ 旧版用 sendOverlayMessage：overlay 通道弹不出来 → 改走接口 default
                sendActionBar(player, Component.translatable("message.doctor_m.stabilizer.handbrake_locked")
                        .withStyle(ChatFormatting.GOLD));
            }
            return oldTier; // 顶回当前档 → handler 判无变化 → 不播动画
        }
        return targetTier;
    }
}