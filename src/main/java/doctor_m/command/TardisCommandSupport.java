package doctor_m.command;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import mosslib.core.api.CommandApi;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 命令层的 doctor_m 语义：TARDIS 寻址、参数建议、维度解析。
 * 形状构建在 {@link CommandApi}（mosslib，S 泛型），这里只回答"目标是什么"。
 * 本类是全 mod 命令推断链的源头：S = CommandSourceStack 在这里钉死，
 * 下游 dual/byId/flagPair/sub 全部从这里推断。
 */
public final class TardisCommandSupport {

    private TardisCommandSupport() {}

    // =========================================================
    // 参数建议
    // =========================================================

    /** 建议所有已注册 TARDIS 的 UUID。
     *  S 由声明类型钉住——CommandApi.suggestions 本身是 &lt;S&gt; 泛型的。 */
    public static final SuggestionProvider<CommandSourceStack> TARDIS_IDS = CommandApi.suggestions(source -> {
        List<String> ids = new ArrayList<>();
        for (TardisData d : TardisManager.getRegistry(source.getServer()).all()) {
            ids.add(d.id().toString());
        }
        return ids;
    });

    /** 同 {@link #TARDIS_IDS}：dest 的 dim 位实际接受 TARDIS UUID（{@link #parseDestDimInput}
     *  负责补全）。旧版是逐字复制的两份实现——统一为别名，防止将来改一处漏一处。 */
    public static final SuggestionProvider<CommandSourceStack> DIMENSION_IDS = TARDIS_IDS;

    // =========================================================
    // TARDIS 寻址语义——整个 mod 声明这一次，所有命令共用
    // =========================================================

    /**
     * 附近 = 玩家所在 / 所站的 TARDIS；id = 注册表 UUID 查询。
     * S = CommandSourceStack 显式写出（寻址语义本来就是服务端的），
     * T = TardisData；下游 dual / byId / flagPair / sub 从这里推断。
     */
    public static final CommandApi.CommandTarget<CommandSourceStack, TardisData> TARDIS =
            CommandApi.CommandTarget.of(
                    TARDIS_IDS,
                    source -> {
                        ServerPlayer player = source.getPlayerOrException(); // 控制台 → 异常，同旧行为
                        TardisData data = TardisManager.findContextTardis(source.getServer(), player);
                        if (data == null) {
                            source.sendFailure(Component.translatable("doctor_m.command.tardis.nearby.none"));
                        }
                        return data;
                    },
                    TardisCommandSupport::resolveById);

    /** 控制台拦截：发 player_only 并返回 0。翻译键集中在这一个地方。
     *  S 已钉死为服务端（ServerPlayer / sendFailure 都是 CommandSourceStack 的）。 */
    public static <T> CommandApi.TargetExecutor<CommandSourceStack, T> playerOnly(
            CommandApi.PlayerTargetExecutor<T> action) {
        return CommandApi.requirePlayer(action,
                () -> Component.translatable("doctor_m.command.error.player_only"));
    }

    /** UUID 字符串 → TardisData；失败时已发失败消息，返回 null。 */
    public static @Nullable TardisData resolveById(CommandSourceStack source, String raw) {
        UUID id;
        try {
            id = UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            CommandApi.fail(source, "doctor_m.command.error.invalid_id", raw);
            return null;
        }
        TardisData data = TardisManager.get(source.getServer(), id);
        if (data == null) {
            CommandApi.fail(source, "doctor_m.command.tardis.not_found", id.toString());
            return null;
        }
        return data;
    }

    // =========================================================
    // 坐标 / 维度解析
    // =========================================================

    /** 兼容转发——x y z 的声明在 CommandApi.xyz，读取器同源；旧调用点可渐进迁移。 */
    public static BlockPos readXyz(CommandContext<CommandSourceStack> ctx) {
        return CommandApi.readXyz(ctx);
    }

    private static final Pattern BARE_UUID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /** 接受纯 UUID / {@code tardis/<uuid>} / {@code namespace:path}。非法返回 null。 */
    public static @Nullable Identifier parseDimInput(String input) {
        try {
            if (BARE_UUID.matcher(input).matches()) {
                return Identifier.fromNamespaceAndPath("doctor_m", "tardis/" + input);
            }
            if (input.contains(":")) {
                return CommandApi.parseIdentifier(input);
            }
            // "tardis/xxx" 与裸 "xxx" 落点相同（都是 doctor_m:tardis/xxx），无需分支
            return Identifier.fromNamespaceAndPath("doctor_m", "tardis/" + input);
        } catch (Exception e) {
            return null;
        }
    }

    /** dest 专用：比 {@link #parseDimInput} 多三个原版维度别名。
     *  ★ 修复：旧版漏了 parseDimInput 的完整语义，"tardis/xxx" 会
     *  双前缀成 doctor_m:tardis/tardis/xxx。 */
    public static @Nullable Identifier parseDestDimInput(String input) {
        return switch (input) {
            case "overworld" -> Identifier.withDefaultNamespace("overworld");
            case "the_nether", "nether" -> Identifier.withDefaultNamespace("the_nether");
            case "the_end", "end" -> Identifier.withDefaultNamespace("the_end");
            default -> parseDimInput(input);
        };
    }
}