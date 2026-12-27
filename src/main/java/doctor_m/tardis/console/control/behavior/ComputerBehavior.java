package doctor_m.tardis.console.control.behavior;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.network.OpenControlScreenPayload;
import doctor_m.tardis.console.control.ClickType;
import doctor_m.tardis.console.control.ConsoleControlEntity;
import doctor_m.tardis.console.control.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.interior.TardisInteriorRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * 控制台电脑控件。单档按钮，点击后不推进档位、不触发飞行业务，
 * 而是向客户端发 S2C 包，请求打开控制台主页面（外观 / 内饰 / 自动巡航）。
 * <p>单档控件 {@code nextTier} 恒返回 0，档位永不变，因此
 * {@code onTierChanged}。{@code onTierChanged} 本身不做任何事。
 */
public final class ComputerBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(ServerLevel level, TardisData data,
                              ConsoleControlEntity entity, @Nullable ServerPlayer player,
                              ClickType click, int oldTier, int newTier) {
    }

    @Override
    public void onClick(ServerPlayer player, ConsoleControlEntity entity,
                        TardisConsoleBlockEntity console, TardisData data) {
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
        Identifier appearanceId = data.appearanceId();

        // 可用内饰列表（客户端用于内饰页；为空则内饰按钮不可用）
        List<Identifier> availableInteriors =
                TardisInteriorRegistry.getAvailableInteriors(server);

        // 玩家当前坐标，作为自动巡航 "~" 相对坐标的基准
        double x = player.getX();
        double z = player.getZ();

        ServerPlayNetworking.send(player, new OpenControlScreenPayload(
                tardisId, appearanceId, availableInteriors, x, z));
    }
}
