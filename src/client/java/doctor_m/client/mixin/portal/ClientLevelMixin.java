package doctor_m.client.mixin.portal;

import doctor_m.client.tardis.stp.StpClientState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.ParticleOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public class ClientLevelMixin {

    /**
     * doAddParticle 是 ClientLevel 所有环境粒子的唯一漏斗：
     * addParticle(7参/9参)、addAlwaysVisibleParticle(7参/8参) 全部委托到这里。
     * 钩它一个 = 全覆盖，不用管篝火到底走哪个重载。
     */
    @Inject(method = "doAddParticle(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDDDD)V",
            at = @At("HEAD"), cancellable = true)
    private void doctor_m$doAddParticle(ParticleOptions particle, boolean overrideLimiter, boolean alwaysShowParticles,
                                        double x, double y, double z,
                                        double xd, double yd, double zd, CallbackInfo ci) {
        if (StpClientState.tryAddParticleToPool((ClientLevel) (Object) this, particle, x, y, z, xd, yd, zd)) {
            ci.cancel();
        }
    }
}