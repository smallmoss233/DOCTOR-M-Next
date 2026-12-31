package doctor_m.client.mixin.portal;

import doctor_m.client.tardis.portal.PortalTarget;
import net.minecraft.client.Camera;
import net.minecraft.world.attribute.EnvironmentAttributeProbe;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 提取器写死读 mainCamera().attributeProbe()。门户窗口内改读门户自养探针，
 * 主相机就不用再被劫持、也不用再调 Camera#tick()（眼高/FOV 的平滑就是被它打没的）。
 */
@Mixin(Camera.class)
public abstract class CameraMixin {
    @Inject(method = "attributeProbe", at = @At("HEAD"), cancellable = true)
    private void doctor_m$returnPortalProbe(CallbackInfoReturnable<EnvironmentAttributeProbe> cir) {
        EnvironmentAttributeProbe probe = PortalTarget.currentProbe();
        if (probe != null) cir.setReturnValue(probe);
    }
}
