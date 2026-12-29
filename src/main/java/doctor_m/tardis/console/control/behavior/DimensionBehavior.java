package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.ClickType;
import doctor_m.tardis.console.control.ConsoleControlEntity;
import doctor_m.tardis.console.control.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;

/**
 * 维度切换控件：单档按钮，左键 = 上一个、右键 = 下一个，在可前往维度列表里循环。
 *
 * <p>可前往维度 = 已加载维度 − {@code doctor_m:tardis/<uuid>} 内部维度，按 ID 排序：
 * 顺序跨重启稳定，别的模组的维度自动兼容。
 *
 * <p>不占档位：当前位置从已选的目的地维度反查，点一下走一格，所以维度数量不设上限。
 *
 * <p>动作栏提示维度名，键 {@code dimension.<ns>.<path>}，缺键时拆路径拼英文兜底。
 */
public final class DimensionBehavior implements ControlBehavior {

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity,
                              @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        MinecraftServer server = level.getServer();
        if (server == null) return;

        List<ResourceKey<Level>> dims = availableDimensions(server);
        if (dims.isEmpty()) return;

        // 当前位置 = 目的地维度在列表里的下标；没选过 / 选的是内部维度 → 从外门所在维度起步
        int current = indexOf(dims, data.targetDim());
        if (current < 0) current = indexOf(dims, data.exteriorDim());
        if (current < 0) current = 0;

        boolean prev = click == ClickType.LEFT || click == ClickType.SNEAK_LEFT;
        ResourceKey<Level> dim = dims.get(Math.floorMod(prev ? current - 1 : current + 1, dims.size()));

        // 沿用当前目的地；没设过就用外门位置。都没有就不动——绝不默认 0,0,0
        BlockPos pos = data.targetPos() != null ? data.targetPos() : data.exteriorPos();
        if (pos == null) {
            if (player != null) {
                player.sendOverlayMessage(Component.translatable("message.doctor_m.control.dimension.no_pos")
                        .withStyle(ChatFormatting.RED));
            }
            return;
        }

        // 换维度后 Y 可能超出新维度合法范围（主世界 320 → 下界 128）
        ServerLevel target = server.getLevel(dim);
        if (target != null) {
            int maxY = target.getMinY() + target.getHeight() - 1;
            pos = new BlockPos(pos.getX(), Mth.clamp(pos.getY(), target.getMinY(), maxY), pos.getZ());
        }

        TardisManager.setDestination(server, data, dim, pos);

        if (player != null) {
            player.sendOverlayMessage(Component.translatable(
                            "message.doctor_m.control.dimension.current", dimensionName(dim))
                    .withStyle(ChatFormatting.GOLD));
        }
    }

    /** 已加载维度 − 塔迪斯内部维度，按 ID 排序。levelKeys 里的就是真能去的地方。 */
    private static List<ResourceKey<Level>> availableDimensions(MinecraftServer server) {
        return server.levelKeys().stream()
                .filter(k -> !isTardisDimension(k))
                .sorted(Comparator.comparing(k -> k.identifier().toString()))
                .toList();
    }

    /** targetDim / exteriorDim 都可能为 null，所以不直接 List.indexOf */
    private static int indexOf(List<ResourceKey<Level>> dims, @Nullable ResourceKey<Level> key) {
        return key == null ? -1 : dims.indexOf(key);
    }

    private static boolean isTardisDimension(ResourceKey<Level> key) {
        Identifier id = key.identifier();
        return "doctor_m".equals(id.getNamespace()) && id.getPath().startsWith("tardis/");
    }

    /** 维度名交给客户端翻译（服务器语言无关）；键来自任意模组的维度 ID，缺键就拼英文兜底 */
    private static Component dimensionName(ResourceKey<Level> dim) {
        Identifier id = dim.identifier();
        return Component.translatableWithFallback(
                "dimension." + id.getNamespace() + "." + id.getPath(), englishFromPath(id.getPath()));
    }

    /** {@code the_end} → {@code The End}；{@code titan} → {@code Titan}。只在缺键时露面。 */
    private static String englishFromPath(String path) {
        StringBuilder sb = new StringBuilder(path.length());
        for (String part : path.split("[_/.]")) {
            if (part.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }
}