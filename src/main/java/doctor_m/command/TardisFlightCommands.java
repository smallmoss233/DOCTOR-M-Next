package doctor_m.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisState;
import doctor_m.tardis.dimension.TardisDimensions;
import mosslib.util.Text;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

/**
 * 飞行相关子命令：目的地坐标、油门、驻车制动。
 *
 * <p>三者都直接改 {@link TardisData} 里的档位 / 目的地字段，然后
 * {@code TardisFlight} 在 tick 里据此推进状态机。
 *
 * <p>寻址由 {@link TardisCommandSupport#TARDIS} 解析，签名统一 {@code (ctx, data)}。
 */
public final class TardisFlightCommands {
    private TardisFlightCommands() {}

    // =========================================================
    // 油门 / 制动
    // =========================================================

    /** throttle 入口：从 ctx 读 tier——附近 / id 两条分支共用同一个方法。 */
    static int setThrottleFromCtx(CommandContext<CommandSourceStack> ctx, TardisData data) {
        return setThrottle(ctx.getSource(), data, IntegerArgumentType.getInteger(ctx, "tier"));
    }

    static int setThrottle(CommandSourceStack source, TardisData data, int tier) {
        // ★ 坠机维修中：拒绝一切正档位。拒绝音走 startTakeoff 的 CRASHED 分支，
        // 档位不落盘（旧逻辑会成功写进去还报 success——洞）。归零档放行，无害。
        if (tier > 0 && data.state() == TardisState.CRASHED) {
            TardisManager.startTakeoff(source.getServer(), data);
            source.sendFailure(Component.translatable("message.doctor_m.tardis.crashed.start_denied"));
            return 0;
        }
        data.setThrottle(tier);
        if (tier > 0) {
            data.setParkingBrake(false);
            if (data.state() == TardisState.STANDBY) {
                if (!TardisManager.startTakeoff(source.getServer(), data)) {
                    source.sendFailure(Component.translatable("doctor_m.command.tardis.fly.fail"));
                    return 0;
                }
            }
        }
        TardisManager.getRegistry(source.getServer()).setDirty();
        source.sendSuccess(() -> Text.tr("doctor_m.command.tardis.throttle.set", tier), true);
        return 1;
    }

    static int setParkingBrake(CommandSourceStack source, TardisData data, boolean state) {
        data.setParkingBrake(state);
        TardisManager.getRegistry(source.getServer()).setDirty();
        source.sendSuccess(() -> Component.translatable(
                state ? "doctor_m.command.tardis.brake.on" : "doctor_m.command.tardis.brake.off"), true);
        return 1;
    }

    // =========================================================
    // 目的地
    // =========================================================

    /** 裸 dest x y z：维度 = 执行者所在维度（附近路径上玩家由寻址层保证非空，兜底仅为编译器）。 */
    static int setDestNearby(CommandContext<CommandSourceStack> ctx, TardisData data) {
        ServerPlayer player = ctx.getSource().getPlayer();
        ResourceKey<Level> dim = player != null ? player.level().dimension() : ctx.getSource().getLevel().dimension();
        return doSetDest(ctx.getSource(), data, dim, TardisCommandSupport.readXyz(ctx));
    }

    static int setDestNearbyWithDim(CommandContext<CommandSourceStack> ctx, TardisData data) {
        return doSetDestWithDim(ctx.getSource(), data, TardisCommandSupport.readXyz(ctx), StringArgumentType.getString(ctx, "dim"));
    }

    /** dest id x y z：控制台可用，维度 = source 所在维度（同旧行为）。 */
    static int setDestById(CommandContext<CommandSourceStack> ctx, TardisData data) {
        return doSetDest(ctx.getSource(), data, ctx.getSource().getLevel().dimension(), TardisCommandSupport.readXyz(ctx));
    }

    static int setDestByIdWithDim(CommandContext<CommandSourceStack> ctx, TardisData data) {
        return doSetDestWithDim(ctx.getSource(), data, TardisCommandSupport.readXyz(ctx), StringArgumentType.getString(ctx, "dim"));
    }

    private static int doSetDest(CommandSourceStack source, TardisData data, ResourceKey<Level> dim, BlockPos pos) {
        TardisManager.setDestination(source.getServer(), data, dim, pos);
        source.sendSuccess(() -> Text.tr("doctor_m.command.tardis.dest.set", pos.getX(), pos.getY(), pos.getZ(), dim.identifier().toString()), true);
        return 1;
    }

    private static int doSetDestWithDim(CommandSourceStack source, TardisData data, BlockPos pos, String dimInput) {
        Identifier dimId = TardisCommandSupport.parseDestDimInput(dimInput);
        if (dimId == null) {
            source.sendFailure(Component.translatable(
                    "doctor_m.command.tardis.dest.bad_dim", dimInput));
            return 0;
        }
        ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, dimId);
        ServerLevel targetLevel = source.getServer().getLevel(dimKey);
        // TARDIS 动态维度可能尚未加载 —— 显式创建一次
        if (targetLevel == null && TardisManager.isTardisDimension(dimKey)) {
            targetLevel = TardisDimensions.MANAGER.getOrCreate(source.getServer(), dimKey);
        }
        if (targetLevel == null) {
            source.sendFailure(Component.translatable(
                    "doctor_m.command.tardis.dest.dim_not_loaded", dimId.toString()));
            return 0;
        }
        return doSetDest(source, data, dimKey, pos);
    }
}