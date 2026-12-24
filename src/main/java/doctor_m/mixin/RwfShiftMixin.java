package doctor_m.mixin;

import doctor_m.tardis.entities.RwfTardisEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Shift 漏斗拦截。这版 handlePlayerInput 和 handleInteract 都会 setShiftKeyDown
 * （handlePlayerCommand 里已经没有 sneak 动作），打在漏斗上一处拦全。
 * 骑 RWF 时：不下发 shift 标志（下坐骑检查永远读不到 true），转给实体处理——
 * 着地窗口开着 → 退出流程；飞行中 → 吞掉（下降键是客户端本地读的，不走这）。
 */
@Mixin(Entity.class)
public abstract class RwfShiftMixin {

    @Inject(method = "setShiftKeyDown", at = @At("HEAD"), cancellable = true)
    private void doctor_m$rwf$interceptShift(boolean keyDown, CallbackInfo ci) {
        if (!keyDown) return;   // 松开放行（本来就是 false，无害）
        if (!((Object) this instanceof ServerPlayer player)) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity rwf)) return;
        ci.cancel();
        rwf.handleShiftPress(player);
    }
}