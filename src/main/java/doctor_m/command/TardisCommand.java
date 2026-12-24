package doctor_m.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.LiteralCommandNode;
import mosslib.core.api.CommandApi;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * {@code /doctor_m} 命令树。
 *
 * <h2>本类只负责"结构"</h2>
 * 树用 {@link CommandApi} 的三层词汇表声明：规整形状用组合子一行一条，
 * 容器节点用 {@code children} 压平成一列（缩进即层级，漏接兄弟命令直接可见），
 * 异形命令（dest / throttle）用 {@code sub(...)} 流式拼装。
 * 业务实现按领域分散在：
 * <ul>
 * <li>{@link TardisLifecycleCommands} —— 创建 / 传送 / 删除 / 查询 / 列表</li>
 * <li>{@link TardisInteractionCommands} —— 门开关、外观 / 内饰界面</li>
 * <li>{@link TardisFlightCommands} —— 目的地 / 油门 / 制动</li>
 * <li>{@link TardisCommandSupport} —— 参数建议、TARDIS 寻址语义、ID / 维度解析</li>
 * <li>{@link TardisDebugCommand} —— {@code debug} 子命令</li>
 * </ul>
 *
 * <p>寻址语义集中在 {@link TardisCommandSupport#TARDIS}（{@code CommandApi.CommandTarget}），
 * 业务方法签名统一为 {@code (ctx, data)}——目标已解析好。
 */
public final class TardisCommand {

    private TardisCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralArgumentBuilder<CommandSourceStack> tardis = CommandApi.children("tardis",
                // -- 生命周期 --
                CommandApi.command("create", TardisLifecycleCommands::createTardis),
                CommandApi.dual("tp", TardisCommandSupport.TARDIS, TardisLifecycleCommands::tp),
                CommandApi.byId("release", TardisCommandSupport.TARDIS, TardisLifecycleCommands::release),
                CommandApi.dual("info", TardisCommandSupport.TARDIS, TardisLifecycleCommands::info),
                CommandApi.command("list", TardisLifecycleCommands::listAll),
                // -- 交互 --
                CommandApi.flagPair("door", "open", "close", TardisCommandSupport.TARDIS,
                        TardisInteractionCommands::setDoor),
                CommandApi.dual("appearance", TardisCommandSupport.TARDIS, TardisCommandSupport.playerOnly(TardisInteractionCommands::openAppearance)),
                CommandApi.dual("interior", TardisCommandSupport.TARDIS, TardisCommandSupport.playerOnly(TardisInteractionCommands::openInterior)),
                // -- 飞行 --
                // ★ brake 曾在转录时被丢过一次（setParkingBrake 差点成死代码）——
                //   children 压平后所有兄弟排成一列，这类事故模式被消灭
                CommandApi.flagPair("brake", "on", "off", TardisCommandSupport.TARDIS,
                        TardisFlightCommands::setParkingBrake),
                CommandApi.sub("dest", TardisCommandSupport.TARDIS)
                        .nearbyXyz(TardisFlightCommands::setDestNearby,
                                TardisFlightCommands::setDestNearbyWithDim, TardisCommandSupport.DIMENSION_IDS)
                        .byIdXyz(TardisFlightCommands::setDestById,
                                TardisFlightCommands::setDestByIdWithDim, TardisCommandSupport.DIMENSION_IDS)
                        .build(),
                // -- RWF（真实世界飞行）--
                CommandApi.dual("rwf", TardisCommandSupport.TARDIS, TardisRwfCommands::start),
                CommandApi.command("rwfstop", TardisRwfCommands::stop),
                CommandApi.byId("rwfland", TardisCommandSupport.TARDIS, TardisRwfCommands::forceLand),

                CommandApi.sub("throttle", TardisCommandSupport.TARDIS)
                        .argDual(Commands.argument("tier", IntegerArgumentType.integer(0, 4)),
                                TardisFlightCommands::setThrottleFromCtx)
                        .build());

        LiteralCommandNode<CommandSourceStack> root = dispatcher.register(
                Commands.literal("doctor_m")
                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .then(tardis));

        TardisDebugCommand.register(dispatcher, root);
    }
}