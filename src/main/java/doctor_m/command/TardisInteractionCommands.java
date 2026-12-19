package doctor_m.command;

import com.mojang.brigadier.context.CommandContext;
import doctor_m.network.OpenAppearanceScreenPayload;
import doctor_m.network.OpenInteriorScreenPayload;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.interior.TardisInteriorRegistry;
import mosslib.core.api.CommandApi;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

/**
 * 交互类子命令：门开关、打开外观 / 内饰选择界面。
 *
 * <p>寻址由 {@link TardisCommandSupport#TARDIS} 解析，签名统一 {@code (ctx, data)}；
 * 弹界面的命令额外要求玩家——控制台拦截由接线处的
 * {@link TardisCommandSupport#playerOnly} 统一处理，本类不再重复判 null。
 */
public final class TardisInteractionCommands {

    private TardisInteractionCommands() {}

    // =========================================================
    // 门
    // =========================================================

    static int setDoor(CommandSourceStack source, TardisData data, boolean open) {
        TardisManager.setDoorOpen(source.getServer(), data, open);
        return CommandApi.success(source, false,
                open ? "doctor_m.command.tardis.door.opened" : "doctor_m.command.tardis.door.closed",
                data.id().toString());
    }

    // =========================================================
    // 外观界面
    // =========================================================

    static int openAppearance(CommandContext<CommandSourceStack> ctx, ServerPlayer player, TardisData data) {
        ServerPlayNetworking.send(player, new OpenAppearanceScreenPayload(data.id(), data.appearanceId()));
        return CommandApi.success(ctx.getSource(), false,
                "doctor_m.command.tardis.appearance.opened", data.id().toString());
    }

    // =========================================================
    // 内饰界面
    // =========================================================

    static int openInterior(CommandContext<CommandSourceStack> ctx, ServerPlayer player, TardisData data) {
        var list = TardisInteriorRegistry.getAvailableInteriors(ctx.getSource().getServer());
        ServerPlayNetworking.send(player, new OpenInteriorScreenPayload(data.id(), data.interiorId(), list));
        return CommandApi.success(ctx.getSource(), false,
                "doctor_m.command.tardis.interior.opened", data.id().toString());
    }
}