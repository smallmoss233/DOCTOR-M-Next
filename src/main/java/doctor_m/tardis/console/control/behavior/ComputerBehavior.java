package doctor_m.tardis.console.control.behavior;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.network.OpenControlScreenPayload;
import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.handler.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.interior.TardisInteriorRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * 控制台电脑控件。脉冲式按钮：点击后不推进档位、不触发飞行业务，
 * 而是向客户端发 S2C 包，请求打开控制台主页面（外观 / 内饰 / 自动巡航）。
 *
 * <p>★ 入口是 {@link #onTierChanged}。框架把 1 档声明归一化成 2 档 CYCLE
 * （见 {@code ConsoleControlEntity#setControlConfig}），所以每次点击档位都会变
 * （0↔1），每次点击都会触发一次 {@code onTierChanged}。
 *
 * <p>旧版把逻辑写在 {@link #onClick} 里——那是归一化之前「档位没变才算点击」时代的入口。
 * 归一化之后档位必变，{@code onClick} 不再被框架调用，电脑就点不开了。
 * 现在 {@code onTierChanged} 是主入口，{@code onClick} 只保留为兼容转发
 * （万一哪天框架又走纯点击分支，两条路径行为一致）。
 *
 * <p>档位值本身没有业务含义（0/1 只是脉冲计数），不参与任何状态。
 */
public final class ComputerBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity,
                              @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        if (player == null) return;
        // 从控件实体反查所属控制台 BE（onClick 里是框架直接传进来的，这里自己拿一次）
        BlockPos cp = entity.getConsolePos();
        if (cp == null || !(level.getBlockEntity(cp) instanceof TardisConsoleBlockEntity console)) return;
        openScreen(player, console, data);
    }

    @Override
    public void onClick(ServerPlayer player, ConsoleControlEntity entity, TardisConsoleBlockEntity console, TardisData data) {
        openScreen(player, console, data); // 兼容转发，见类 javadoc
    }

    /** 真正的开屏逻辑：两条入口共用，避免以后又改出分叉。 */
    private static void openScreen(ServerPlayer player, TardisConsoleBlockEntity console, @Nullable TardisData data) {
        UUID tardisId = console.getTardisId();
        if (tardisId == null) {
            // 装饰品控制台，不绑定 TARDIS，不开 GUI
            player.sendSystemMessage(Component.translatable(
                    "message.doctor_m.control.computer.not_bound").withStyle(ChatFormatting.RED));
            return;
        }
        MinecraftServer server = player.level().getServer();
        if (server == null) return;

        // 当前外观（客户端用于高亮 "已应用"；未知则传 null，UI 自行回退）
        Identifier appearanceId = data == null ? null : data.appearanceId();

        // 可用内饰列表（客户端用于内饰页；为空则内饰按钮不可用）
        List<Identifier> availableInteriors = TardisInteriorRegistry.getAvailableInteriors(server);

        // 玩家当前坐标，作为自动巡航 "~" 相对坐标的基准
        double x = player.getX();
        double z = player.getZ();

        ServerPlayNetworking.send(player, new OpenControlScreenPayload(
                tardisId, appearanceId, availableInteriors, x, z));
    }
}