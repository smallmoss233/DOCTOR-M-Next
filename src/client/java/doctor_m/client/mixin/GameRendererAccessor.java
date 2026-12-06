package doctor_m.client.mixin;

import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(GameRenderer.class)
public interface GameRendererAccessor {

    /** 类型实锤（反编译 paste）：update 签名见调用处。复用主实例的 buffer，
     *  vanilla 每帧 render 体自己会重新 update + setGlobalSettingsUniform，零恢复逻辑。 */
    @Accessor("globalSettingsUniform")
    GlobalSettingsUniform doctor_m$getGlobalSettingsUniform();
}