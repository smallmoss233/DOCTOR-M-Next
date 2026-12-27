package doctor_m.tardis.console.control.behavior;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.tardis.console.control.ClickType;
import doctor_m.tardis.console.control.ConsoleControlEntity;
import doctor_m.tardis.console.control.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.entities.RwfTardisEntity;
import doctor_m.tardis.flight.RwfManager;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * 控制台 RWF 控件。单档按钮，点击切换 RWF（真实世界飞行）模式：
 * <ul>
 *   <li>TARDIS 未在 RWF → 进入 RWF（清外壳方块、生成骑乘实体、玩家传送过去骑上）</li>
 *   <li>已在 RWF 且玩家正骑乘 → 退出 RWF（交棒落地、回舱）</li>
 *   <li>已在 RWF 但玩家不在骑乘 → 强制降落（跨维度不受限）</li>
 * </ul>
 */
public final class RwfBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(net.minecraft.server.level.ServerLevel level,
                              TardisData data, ConsoleControlEntity entity,
                              @Nullable ServerPlayer player, ClickType click,
                              int oldTier, int newTier) {
        // 单档 RWF 控件永不推进档位，本方法不触发任何业务
    }

    @Override
    public void onClick(ServerPlayer player, ConsoleControlEntity entity,
                        TardisConsoleBlockEntity console, TardisData data) {
        UUID tardisId = console.getTardisId();
        if (tardisId == null) {
            player.sendSystemMessage(Component.translatable(
                    "message.doctor_m.control.rwf.not_bound").withStyle(ChatFormatting.RED));
            return;
        }

        RwfTardisEntity active = RwfManager.active(tardisId);
        if (active != null) {
            // 已在 RWF：如果玩家正骑乘 → 退出回舱；否则 → 强制降落
            if (player.getVehicle() == active) {
                RwfManager.exit(player, active);
            } else {
                boolean ok = RwfManager.forceLand(tardisId);
                if (ok && player.level().getServer() != null) {
                    player.sendSystemMessage(Component.translatable(
                            "message.doctor_m.control.rwf.landed").withStyle(ChatFormatting.GREEN));
                } else {
                    player.sendSystemMessage(Component.translatable(
                            "message.doctor_m.control.rwf.fail").withStyle(ChatFormatting.RED));
                }
            }
            return;
        }

        // 未在 RWF：进入 RWF（仅待机可起飞，RwfManager 内部已校验）
        boolean ok = RwfManager.enter(player, data);
        if (!ok) {
            player.sendSystemMessage(Component.translatable(
                    "message.doctor_m.control.rwf.fail").withStyle(ChatFormatting.RED));
        }
    }
}
