package doctor_m.item;

import doctor_m.block.TardisConsoleBlock;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisState;
import mosslib.util.Text;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 斯滕海姆遥控装置：远程召回 TARDIS。
 *
 * <p>右键地面 → 目的地 = 点击面那格；潜行右键 → 目的地 = 脚下；
 * 潜行右键控制台方块 → 绑定这台 TARDIS（UUID 存 CUSTOM_DATA）。
 * 不能召回进它自己的内部维度。
 *
 * <p>召回 = 目的地 → 松驻车制动 → 开稳定器 → 手刹锁顶 → 满油门（被稳定器封顶）
 * → 起飞。所有控件写入走 {@link TardisManager#setControlTier}（数据 + 杆动画同步），
 * 稳定器的不变量（油门上限 / 手刹只紧不松）由咽喉钳子 ControlConstraints 兜底。
 */
public class StattenheimRemoteItem extends Item {

    private static final String TAG_ID = "TardisId";

    public StattenheimRemoteItem(Properties props) {
        super(props);
    }

    // ---------- 绑定存取（DataComponents，报错单里全绿，原样不动） ----------

    private static void bind(ItemStack stack, UUID id) {
        CompoundTag tag = new CompoundTag();
        tag.store(TAG_ID, UUIDUtil.CODEC, id);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    }

    public static UUID getBoundId(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data == null ? null : data.copyTag().read(TAG_ID, UUIDUtil.CODEC).orElse(null);
    }

    // ---------- 交互 ----------

    /** ★ useOn 回归 InteractionResult：26.3 没有 ItemInteractionResult/sidedSuccess */
    @Override
    public InteractionResult useOn(UseOnContext ctx) {
        Player player = ctx.getPlayer();
        if (player == null) return InteractionResult.PASS;

        Level level = ctx.getLevel();
        if (level.isClientSide()) return InteractionResult.SUCCESS; // 客户端：挥手+预测成功

        if (!(level instanceof ServerLevel server)) return InteractionResult.PASS;

        // 潜行 + 点的是控制台方块 → 绑定（别的方块不认）
        if (player.isShiftKeyDown() && level.getBlockState(ctx.getClickedPos()).getBlock() instanceof TardisConsoleBlock) {
            return tryBind(player, ctx.getItemInHand(), server);
        }

        BlockPos dest = player.isShiftKeyDown()
                ? player.blockPosition()                                   // 潜行：脚下
                : ctx.getClickedPos().relative(ctx.getClickedFace());      // 点击面那格

        return launch(player, ctx.getItemInHand(), server, level.dimension(), dest)
                ? InteractionResult.SUCCESS
                : InteractionResult.FAIL;
    }

    private InteractionResult tryBind(Player player, ItemStack stack, ServerLevel level) {
        UUID id = TardisManager.tardisIdFromDimension(level.dimension());
        if (id == null) {
            msg(player, "doctor_m.item.stattenheim.bind.fail");
            return InteractionResult.FAIL;
        }
        bind(stack, id);
        msg(player, "doctor_m.item.stattenheim.bind.ok");
        return InteractionResult.SUCCESS;
    }

    /**
     * 召回：目的地 → 松驻车制动 → 开稳定器 → 手刹锁顶 → 满油门（被稳定器封顶）→ 起飞。
     *
     * <p>写入顺序是契约的一部分：先开稳定器（1），咽喉钳子对后续写入才开始咬合；
     * 然后手刹锁顶（2）、油门拉满（3）。就算 setControlTier 内部还会触发行为回调，
     * 各步全部幂等——重复压一遍结果一样。
     */
    private boolean launch(Player player, ItemStack stack, ServerLevel level,
                           ResourceKey<Level> destDim, BlockPos dest) {
        UUID id = getBoundId(stack);
        if (id == null) { msg(player, "doctor_m.item.stattenheim.unbound"); return false; }

        TardisData data = TardisManager.get(level.getServer(), id);
        if (data == null) { msg(player, "doctor_m.item.stattenheim.gone"); return false; }

        // 自己的内部维度不是目的地——塔迪斯不能飞进自己肚子里
        // 自己的内部维度不是目的地——塔迪斯不能飞进自己肚子里
        if (id.equals(TardisManager.tardisIdFromDimension(destDim))) {
            msg(player, "doctor_m.item.stattenheim.self_interior");
            return false;
        }
        // ★ 坠机维修中：斯滕海姆装置无响应。必须排在 isFlightPhase 前面——
        // CRASHED 也在 isFlightPhase 里，反了就被 busy 抢答。
        if (data.state() == TardisState.CRASHED) {
            msg(player, "doctor_m.item.stattenheim.crashed");
            return false;
        }
        if (data.state().isFlightPhase()) {
            msg(player, "doctor_m.item.stattenheim.busy");
            return false;
        }

        if (data.state().isFlightPhase()) { msg(player, "doctor_m.item.stattenheim.busy"); return false; }

        TardisManager.setDestination(level.getServer(), data, destDim, dest);
        data.setParkingBrake(false); // 松驻车制动（起飞前置条件）

        // 1) 开稳定器——写意图 1，广播让稳定器杆动起来
        TardisManager.setControlTier(level.getServer(), data, ControlTypes.STABILIZER.id(), 1);

        // 2) 手刹锁到顶——稳定器语义（只紧不松）的初始状态。
        //    之后咽喉钳子保证：稳定器开着时，任何写入者都松不了它。
        TardisManager.setControlTier(level.getServer(), data,
                ControlTypes.HANDBRAKE.id(), ControlTypes.HANDBRAKE.defaultTiers() - 1);

        // 3) “拉满”油门——写的是意图（满档），咽喉钳子把实际值封在稳定器上限。
        //    遥控器不需要知道 STABILIZER_CAP 是几：改常量这里自动跟随。
        TardisManager.setControlTier(level.getServer(), data,
                ControlTypes.THROTTLE.id(), ControlTypes.THROTTLE.defaultTiers() - 1);

        if (data.state() == TardisState.STANDBY
                && !TardisManager.startTakeoff(level.getServer(), data)) {
            msg(player, "doctor_m.item.stattenheim.fail");
            return false;
        }
        TardisManager.getRegistry(level.getServer()).setDirty();

        player.sendSystemMessage(
                Text.tr("doctor_m.item.stattenheim.launched", dest.getX(), dest.getY(), dest.getZ()));
        player.sendSystemMessage(Text.tr("doctor_m.item.stattenheim.stabilizer_on")
                .withStyle(ChatFormatting.AQUA));
        return true;
    }

    private static void msg(Player player, String key) {
        player.sendSystemMessage(Text.tr(key)); // 普通聊天消息（测试期反而方便截图）
    }

    // ---------- 悬停信息 ----------

    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
                                Consumer<Component> textConsumer, TooltipFlag flag) {
        UUID id = getBoundId(stack);
        textConsumer.accept(id == null
                ? Text.tr("item.doctor_m.stattenheim_remote.tooltip.unbound").withStyle(ChatFormatting.GRAY)
                : Text.tr("item.doctor_m.stattenheim_remote.tooltip.bound", id.toString()).withStyle(ChatFormatting.AQUA));
        textConsumer.accept(Text.tr("item.doctor_m.stattenheim_remote.tooltip.hint")
                .withStyle(ChatFormatting.DARK_GRAY));
    }
}