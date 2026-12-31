package doctor_m.client.mixin.accessor;

import net.minecraft.client.renderer.CloudRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(CloudRenderer.class)
public interface CloudRendererAccessor {

    @Accessor("texture")
    CloudRenderer.TextureData doctor_m$getTexture();

    @Accessor("texture")
    void doctor_m$setTexture(CloudRenderer.TextureData value);
}
