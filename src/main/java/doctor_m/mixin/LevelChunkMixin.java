package doctor_m.mixin;

import doctor_m.tardis.stp.StpChunkPump;
import doctor_m.tardis.stp.StpDirtyTracked;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 区块内容变更打时间戳——增量重灌（StpChunkPump.enqueueDirty）的信号源。
 *
 * <h2>为什么钩 setBlockState + RETURN 处过滤</h2>
 * 液体.tick / 随机刻大量调用 setBlockState 放置<b>相同状态</b>（空操作）。
 * 钩 HEAD 无条件打戳 = 水/岩浆/作物区每 tick 全量重标，增量直接被打回全量。
 * RETURN 处比较「返回的旧状态 == 传入的新状态」→ 同状态空操作不标，零误报。
 *
 * <h2>为什么邻块一并标脏</h2>
 * 光照跨区块传播（≤15 格）：在 x=15 放个火把，溢出到邻块的那部分光照存在
 * <b>邻块</b> 的 section 光照数组里。只重发改动块，门后边界一条 16 格宽的
 * 光照就是陈旧的。方块变化不受此影响（mesh 只读本块），纯为光照。
 *
 * <h2>为什么 hasStreamFor 闸门</h2>
 * 世界生成期间 setBlockState 每区块调用数万次，邻块查询 ×8 会实打实拖慢
 * chunk gen。非跟踪维度（99% 的世界生成）在闸门处零开销跳过；代价是
 * 「被跟踪维度里的世界生成」仍有开销（每次放置 +8 次查询），spark 盯一眼，
 * 真热再把闸门收紧到「仅内饰维度」。
 */
@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin implements StpDirtyTracked {

    @Unique
    private long stp$lastModifiedMs;

    @Override
    public long stp$lastModifiedMs() {
        return stp$lastModifiedMs;
    }

    @Override
    public void stp$markModified() {
        stp$lastModifiedMs = System.currentTimeMillis();
    }

    @Inject(
            method = "setBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN")
    )
    private void stp$onSetBlockState(BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> cir) {
        if (cir.getReturnValue() == null) return;
        this.stp$markModified();
        Level level = ((LevelChunk) (Object) this).getLevel();
        if (level == null || level.isClientSide()) return;
        if (!StpChunkPump.hasStreamFor(level.dimension())) return;   // 非跟踪维度跳过邻块查询
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        var source = level.getChunkSource();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (source.getChunkNow(cx + dx, cz + dz) instanceof StpDirtyTracked t) {
                    t.stp$markModified();
                }
            }
        }
    }
}
