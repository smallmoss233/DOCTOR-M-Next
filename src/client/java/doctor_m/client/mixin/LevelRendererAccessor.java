package doctor_m.client.mixin;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LevelRenderer.class)
public interface LevelRendererAccessor {

    /**
     * 覆写构造器里从 gameRenderer.gameRenderState() 烤进来的共享 state。
     * lr2 必须持有独立 LevelRenderState，否则 extract2 会把对侧实体灌进主世界。
     * 只在上下文创建时写一次（渲染线程、任何 render 调用之前）。
     *
     * 若 final 字段写入在运行时出问题，退路是构造窗口期
     * WrapOperation 拦 gameRenderState()，见方案 B。
     */
    @Accessor("levelRenderState")
    LevelRenderState doctor_m$getLevelRenderState();

    /** FBO resize 后置 null，让 addSkyPass 用新尺寸重建（对齐 shouldResetSkyRenderer 语义） */
    @Accessor("skyRenderer")
    void doctor_m$setSkyRenderer(@Nullable SkyRenderer renderer);

    @Mutable
    @Accessor("levelRenderState")
    void doctor_m$setLevelRenderState(LevelRenderState state);

}
