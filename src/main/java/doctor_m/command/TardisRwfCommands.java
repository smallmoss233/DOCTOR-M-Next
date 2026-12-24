package doctor_m.command;

import com.mojang.brigadier.context.CommandContext;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.entities.RwfTardisEntity;
import doctor_m.tardis.flight.RwfManager;
import mosslib.core.api.CommandApi;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

/**
 * RWF（真实世界飞行）子命令：起飞 / 强制降落。
 *
 * <p>start 走 {@link TardisCommandSupport#TARDIS} 寻址（舱内 / 附近 / 按 id，跨维度不受限）；
 * stop 故意不寻址——飞行中门方块已变成实体，附近寻址必然失败，
 * 直接按"执行者骑的是哪只"落地。
 */
public final class TardisRwfCommands {
    private TardisRwfCommands() {}

    /** /tardis rwf [id] —— 起飞进 RWF。 */
    static int start(CommandContext<CommandSourceStack> ctx, TardisData data) {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return CommandApi.fail(source, "doctor_m.command.tardis.rwf.player_only");
        }
        if (RwfManager.active(data.id()) != null) {
            return CommandApi.fail(source, "doctor_m.command.tardis.rwf.already_active");
        }
        if (!RwfManager.enter(player, data)) {
            return CommandApi.fail(source, "doctor_m.command.tardis.rwf.fail");
        }
        return CommandApi.success(source, true, "doctor_m.command.tardis.rwf.start");
    }

    /** /tardis rwfland <id> —— 强制降落（控制台可用，跨维度不受限）。 */
    static int forceLand(CommandContext<CommandSourceStack> ctx, TardisData data) {
        return RwfManager.forceLand(data.id())
                ? CommandApi.success(ctx.getSource(), true, "doctor_m.command.tardis.rwf.land")
                : CommandApi.fail(ctx.getSource(), "doctor_m.command.tardis.rwf.not_active");
    }

    /** /tardis rwfstop —— 强制降落：不寻址，按执行者骑乘的 RWF 实体落地。 */
    static int stop(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null || !(player.getVehicle() instanceof RwfTardisEntity rwf)) {
            return CommandApi.fail(source, "doctor_m.command.tardis.rwf.not_riding");
        }
        RwfManager.exit(player, rwf);
        return CommandApi.success(source, true, "doctor_m.command.tardis.rwf.stop");
    }
}
