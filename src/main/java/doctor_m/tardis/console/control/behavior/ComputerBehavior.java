package doctor_m.tardis.console.control.behavior;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.network.DMPayloads;
import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.console.control.handler.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.entities.ConsoleControlEntity;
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
 * 控制台电脑控件：点击后打开控制台主页面（外观 / 内饰 / 实时状态），不推进档位。
 * 主入口是 {@link #onTierChanged}——框架把 1 档归一化成 2 档 CYCLE，每次点击档位必变；
 * {@link #onClick} 仅作兼容转发，两条路径行为一致。
 */
public final class ComputerBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity, @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        if (player == null) return;
        BlockPos cp = entity.getConsolePos();
        if (cp == null || !(level.getBlockEntity(cp) instanceof TardisConsoleBlockEntity console)) return;
        openScreen(player, console, data);
    }

    @Override
    public void onClick(ServerPlayer player, ConsoleControlEntity entity, TardisConsoleBlockEntity console, TardisData data) {
        openScreen(player, console, data);
    }

    private static void openScreen(ServerPlayer player, TardisConsoleBlockEntity console, @Nullable TardisData data) {
        UUID tardisId = console.getTardisId();
        if (tardisId == null) {
            // 装饰品控制台不绑定 TARDIS，不开 GUI
            player.sendSystemMessage(Component.translatable("message.doctor_m.control.computer.not_bound")
                    .withStyle(ChatFormatting.RED));
            return;
        }
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        Identifier appearanceId = data == null ? null : data.appearanceId();
        Identifier currentInterior = data == null ? null : data.interiorId();
        List<Identifier> availableInteriors = TardisInteriorRegistry.getAvailableInteriors(server);
        ServerPlayNetworking.send(player, new DMPayloads.OpenControlScreen(
                tardisId, appearanceId, availableInteriors, currentInterior, player.getX(), player.getZ()));
    }
}