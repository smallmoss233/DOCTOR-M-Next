package doctor_m.mixin;

import doctor_m.tardis.stp.StpDirtyTracked;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 方块实体数据变更 → 所属区块标脏。
 *
 * <p>没有这一钩，门后的 BE 内容（告示牌文字、旗帜图案、TARDIS 控制台的
 * 监视数据……）改了也不会触发区块重发——它们不走 setBlockState。
 * {@code setChanged} 是原版「BE 持久数据变了」的唯一信号（存档系统同款），
 * 钩它零漏报；误报方向是安全的（多标只多重发一块）。
 *
 * <p>只标所属块、不标邻块：BE 数据变更不影响光照。BE 的 tick 只在已加载
 * 区块里跑，getChunkNow 必中，不强载。
 */
@Mixin(BlockEntity.class)
public abstract class BlockEntityMixin {

    @Inject(method = "setChanged", at = @At("TAIL"))
    private void stp$onSetChanged(CallbackInfo ci) {
        BlockEntity self = (BlockEntity) (Object) this;
        Level level = self.getLevel();
        if (level == null || level.isClientSide()) return;
        BlockPos pos = self.getBlockPos();
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) instanceof StpDirtyTracked t) {
            t.stp$markModified();
        }
    }
}
