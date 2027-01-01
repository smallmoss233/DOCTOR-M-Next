package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.handler.ClickType;
import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.console.control.handler.ControlBehavior;
import doctor_m.tardis.data.TardisData;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * 随机发生器控件：1 档脉冲（框架归一化成 2 档 CYCLE，见 {@code ConsoleControlEntity#setControlConfig}），
 * 点击在当前目标坐标基础上随机漂移。
 *
 * <p>漂移幅度随坐标步进档位（{@link TardisData#coordStep()}）走：每轴 ±4×step 均匀分布，
 * 步进为 0 就不漂。
 *
 * <p>潜行右键撤回：目的地重置为外门坐标。
 *
 * <p>反馈走 {@code ControlBehavior#sendActionBar}（实例方法）——所以本类所有要发反馈的
 * 辅助方法<b>都必须是实例方法</b>，不能是 static（静态上下文调不到实例方法）。
 */
public final class RandomizerBehavior implements ControlBehavior {

    /** 每轴漂移幅度 = ±DRIFT_GAIN × 坐标步进 */
    private static final int DRIFT_GAIN = 4;

    @Override
    public void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity, @Nullable ServerPlayer player, ClickType click, int oldTier, int newTier) {
        MinecraftServer server = level.getServer();
        if (server == null) return;
        if (click == ClickType.SNEAK_RIGHT) {
            resetToExterior(server, data, player);
            return;
        }
        ResourceKey<Level> dim = data.targetDim() != null ? data.targetDim() : data.exteriorDim();
        BlockPos base = data.targetPos() != null ? data.targetPos() : data.exteriorPos();
        if (dim == null || base == null) return;
        // 控件自己的随机源：跟世界种子走，不用静态 Random
        RandomSource random = entity.getRandom();
        int drift = Math.max(0, data.coordStep()) * DRIFT_GAIN;
        BlockPos next = base.offset(
                random.nextInt(drift * 2 + 1) - drift,
                random.nextInt(drift * 2 + 1) - drift,
                random.nextInt(drift * 2 + 1) - drift);
        // Y 夹到目标维度合法高度
        ServerLevel target = server.getLevel(dim);
        if (target != null) {
            int maxY = target.getMinY() + target.getHeight() - 1;
            next = new BlockPos(next.getX(), Mth.clamp(next.getY(), target.getMinY(), maxY), next.getZ());
        }
        TardisManager.setDestination(server, data, dim, next);
        if (player != null) {
            sendActionBar(player, Component.translatable(
                            "message.doctor_m.control.randomizer.current",
                            format(next.getX()), format(next.getY()), format(next.getZ()))
                    .withStyle(ChatFormatting.GOLD));
        }
    }

    /** ★ 实例方法（不是 static）：要调接口 default sendActionBar，静态上下文里调不到。 */
    private void resetToExterior(MinecraftServer server, TardisData data, @Nullable ServerPlayer player) {
        BlockPos exterior = data.exteriorPos();
        if (exterior == null) {
            if (player != null) {
                sendActionBar(player, Component.translatable("message.doctor_m.control.randomizer.reset_failed")
                        .withStyle(ChatFormatting.RED));
            }
            return;
        }
        TardisManager.setDestination(server, data, data.exteriorDim(), exterior);
        if (player != null) {
            sendActionBar(player, Component.translatable(
                            "message.doctor_m.control.randomizer.reset",
                            exterior.getX(), exterior.getY(), exterior.getZ())
                    .withStyle(ChatFormatting.GREEN));
        }
    }

    private static String format(int v) {
        return v >= 0 ? "+" + v : String.valueOf(v);
    }
}