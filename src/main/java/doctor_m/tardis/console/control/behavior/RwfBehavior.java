package doctor_m.tardis.console.control.behavior;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.handler.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.entities.RwfTardisEntity;
import doctor_m.tardis.flight.RwfManager;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * 控制台 RWF 控件。脉冲式按钮，点击切换 RWF（真实世界飞行）模式：
 * <ul>
 * <li>TARDIS 未在 RWF → 进入 RWF（清外壳方块、生成骑乘实体、玩家传送过去骑上）</li>
 * <li>已在 RWF 且玩家正骑乘 → 退出 RWF（交棒落地、回舱）</li>
 * <li>已在 RWF 但玩家不在骑乘 → 强制降落（跨维度不受限）</li>
 * </ul>
 *
 * <p>★ 入口是 {@link #onTierChanged}。框架把 1 档声明归一化成 2 档 CYCLE
 * （见 {@code ConsoleControlEntity#setControlConfig}），所以每次点击档位都会变
 * （0↔1），每次点击都会触发一次 {@code onTierChanged}。
 *
 * <p>旧版把逻辑写在 {@link #onClick} 里——那是归一化之前「档位没变才算点击」时代的入口。
 * 归一化之后档位必变，{@code onClick} 不再被框架调用，RWF 就点不动了。
 * 现在 {@code onTierChanged} 是唯一主入口，{@code onClick} 只保留为兼容转发。
 *
 * <p><b>注意</b>：两个入口绝不能同时触发——{@code onTierChanged} 进 RWF 之后
 * {@code onClick} 会看到「已在 RWF 且玩家未骑乘」而立刻强制降落。框架分派是二选一
 * （档位变了只调 onTierChanged），所以当前安全；等确认后建议把接口里的 {@code onClick} 删掉，
 * 彻底消除这个陷阱。
 *
 * <p>档位值本身没有业务含义（0/1 只是脉冲计数），不参与任何状态。
 */
public final class RwfBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity,
                              @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        if (player == null) return;
        // 从控件实体反查所属控制台 BE（onClick 里是框架直接传进来的，这里自己拿一次）
        BlockPos cp = entity.getConsolePos();
        if (cp == null || !(level.getBlockEntity(cp) instanceof TardisConsoleBlockEntity console)) return;
        toggle(player, console, data);
    }

    @Override
    public void onClick(ServerPlayer player, ConsoleControlEntity entity, TardisConsoleBlockEntity console, TardisData data) {
        toggle(player, console, data); // 兼容转发，见类 javadoc
    }

    /** 真正的切换逻辑：两条入口共用，避免以后又改出分叉。 */
    private static void toggle(ServerPlayer player, TardisConsoleBlockEntity console, @Nullable TardisData data) {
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
        if (data == null) {
            player.sendSystemMessage(Component.translatable(
                    "message.doctor_m.control.rwf.fail").withStyle(ChatFormatting.RED));
            return;
        }
        boolean ok = RwfManager.enter(player, data);
        if (!ok) {
            player.sendSystemMessage(Component.translatable(
                    "message.doctor_m.control.rwf.fail").withStyle(ChatFormatting.RED));
        }
    }
}