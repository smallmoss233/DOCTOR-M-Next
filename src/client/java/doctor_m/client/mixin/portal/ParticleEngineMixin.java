package doctor_m.client.mixin.portal;

import doctor_m.client.mixin.accessor.ParticleAccessor;
import doctor_m.client.tardis.stp.StpClientState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 池维度粒子改道：部分生成路径绕过 ClientLevel 直接往主引擎 add
 * （本版本 ClientLevel 里 createFireworks / addBreakingParticles 就是先例）。
 * 在主引擎 add 的 HEAD 拦截：粒子所属 level 是池维度 → 改道池引擎并取消原 add。
 * 池引擎自己 add（createParticle 内部）时 this != 主引擎，直接放行，无递归、无双份。
 */
@Mixin(ParticleEngine.class)
public class ParticleEngineMixin {

    @Inject(method = "add(Lnet/minecraft/client/particle/Particle;)V", at = @At("HEAD"), cancellable = true)
    private void doctor_m$redirectPoolParticle(Particle particle, CallbackInfo ci) {
        if (particle == null || (Object) this != Minecraft.getInstance().particleEngine) return; // 只拦主引擎
        ClientLevel lvl = ((ParticleAccessor) particle).getLevel();
        if (StpClientState.redirectParticleToPool(lvl, particle)) {
            ci.cancel();
        }
    }
}
