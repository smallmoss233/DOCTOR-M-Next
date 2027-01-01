package doctor_m.command;

import com.mojang.brigadier.context.CommandContext;
import doctor_m.network.DMPayloads;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.interior.TardisInteriorRegistry;
import mosslib.core.api.CommandApi;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

/** 交互类子命令：门开关、打开外观 / 内饰选择界面。弹界面的命令由接线处保证玩家非空。 */
public final class TardisInteractionCommands {

    private TardisInteractionCommands() {}

    static int setDoor(CommandSourceStack source, TardisData data, boolean open) {
        TardisManager.setDoorOpen(source.getServer(), data, open);
        return CommandApi.success(source, false,
                open ? "doctor_m.command.tardis.door.opened" : "doctor_m.command.tardis.door.closed",
                data.id().toString());
    }

    static int openAppearance(CommandContext<CommandSourceStack> ctx, ServerPlayer player, TardisData data) {
        ServerPlayNetworking.send(player, new DMPayloads.OpenAppearanceScreen(data.id(), data.appearanceId()));
        return CommandApi.success(ctx.getSource(), false,
                "doctor_m.command.tardis.appearance.opened", data.id().toString());
    }

    static int openInterior(CommandContext<CommandSourceStack> ctx, ServerPlayer player, TardisData data) {
        var list = TardisInteriorRegistry.getAvailableInteriors(ctx.getSource().getServer());
        ServerPlayNetworking.send(player, new DMPayloads.OpenInteriorScreen(data.id(), data.interiorId(), list));
        return CommandApi.success(ctx.getSource(), false,
                "doctor_m.command.tardis.interior.opened", data.id().toString());
    }
}