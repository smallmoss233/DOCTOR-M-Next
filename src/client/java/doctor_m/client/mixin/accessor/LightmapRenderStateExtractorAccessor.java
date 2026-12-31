package doctor_m.client.mixin.accessor;

import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LightmapRenderStateExtractor.class)
public interface LightmapRenderStateExtractorAccessor {
    @Accessor("needsUpdate")
    void doctor_m$setNeedsUpdate(boolean value);
}
