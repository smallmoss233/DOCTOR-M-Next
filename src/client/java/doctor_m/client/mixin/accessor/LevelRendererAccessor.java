package doctor_m.client.mixin.accessor;

import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** LevelRenderer 内部状态：门户第二渲染器需要独立的 LevelRenderState 与可重建的天空渲染器。 */
@Mixin(LevelRenderer.class)
public interface LevelRendererAccessor {

    @Mutable
    @Accessor("levelRenderState")
    void doctor_m$setLevelRenderState(LevelRenderState state);

    /** FBO resize 后置 null，让 addSkyPass 按新尺寸重建。 */
    @Accessor("skyRenderer")
    void doctor_m$setSkyRenderer(@Nullable SkyRenderer renderer);

    @Accessor("cloudRenderer")
    CloudRenderer doctor_m$getCloudRenderer();
}