package doctor_m.mixin;   // ★ 照你现有 Shift mixin 的包名

import doctor_m.tardis.entities.RwfTardisEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 骑 RWF 时免伤：坠落/窒息/摔落/任何 DamageSource 全拦。
 * 这版映射没有 setInvulnerable——直接拦伤害漏斗 hurtServer，
 * 比 invulnerable flag 更彻底（连 fallDamage 结算都进不来）。
 */
@Mixin(ServerPlayer.class)
public abstract class RwfRiderNoDamageMixin {

    @Inject(method = "hurtServer", at = @At("HEAD"), cancellable = true)
    private void doctor_m$rwf$noDamage(ServerLevel level, DamageSource source, float amount,
                                      CallbackInfoReturnable<Boolean> cir) {
        if (((Entity) (Object) this).getVehicle() instanceof RwfTardisEntity) {
            cir.setReturnValue(false);
        }
    }
}
