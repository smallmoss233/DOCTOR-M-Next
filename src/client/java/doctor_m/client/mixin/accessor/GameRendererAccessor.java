package doctor_m.client.mixin.accessor;

import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 门户离屏 pass 复用主渲染器的全局设置 uniform。 */
@Mixin(GameRenderer.class)
public interface GameRendererAccessor {

    /** vanilla 每帧会自己 update 并重设，复用后无需恢复逻辑。 */
    @Accessor("globalSettingsUniform")
    GlobalSettingsUniform doctor_m$getGlobalSettingsUniform();
}