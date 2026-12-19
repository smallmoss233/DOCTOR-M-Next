package doctor_m.client.mixin.portal;

import doctor_m.client.mixin.accessor.ParticleAccessor;
import doctor_m.client.tardis.stp.StpClientState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.CampfireSmokeParticle;
import net.minecraft.client.particle.SingleQuadParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 【临时/可删】池维度篝火烟强制 OPAQUE 层：TRANSLUCENT 组在门户 pass 里
 * 还没验证能出图，先用已验证的 OPAQUE 提交路径保底可见。
 * 只对池维度粒子生效——主世界篝火照旧半透明。
 */
@Mixin(CampfireSmokeParticle.class)
public class CampfireSmokeParticleMixin {

    @Inject(method = "getLayer", at = @At("HEAD"), cancellable = true)
    private void doctor_m$forceOpaqueInPool(CallbackInfoReturnable<SingleQuadParticle.Layer> cir) {
        ClientLevel lvl = ((ParticleAccessor) this).getLevel();
        if (StpClientState.isPoolLevel(lvl)) {
            cir.setReturnValue(SingleQuadParticle.Layer.OPAQUE);
        }
    }
}
