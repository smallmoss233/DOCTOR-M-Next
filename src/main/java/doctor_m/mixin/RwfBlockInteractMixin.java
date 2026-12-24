package doctor_m.mixin;

import doctor_m.tardis.entities.RwfTardisEntity;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 骑 RWF 时拦截右键：对方块交互（放块/开箱/门）+ 用物品（吃/喝/桶）全走这两个包。 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class RwfBlockInteractMixin {

    @Inject(method = "handleUseItemOn", at = @At("HEAD"), cancellable = true)
    private void doctor_m$rwf$blockUseOn(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
        if (this.doctor_m$rwf$isRiding()) ci.cancel();
    }

    @Inject(method = "handleUseItem", at = @At("HEAD"), cancellable = true)
    private void doctor_m$rwf$blockUse(ServerboundUseItemPacket packet, CallbackInfo ci) {
        if (this.doctor_m$rwf$isRiding()) ci.cancel();
    }

    @Inject(method = "handleInteract", at = @At("HEAD"), cancellable = true)
    private void doctor_m$rwf$blockInteract(ServerboundInteractPacket packet, CallbackInfo ci) {
        if (this.doctor_m$rwf$isRiding()) ci.cancel();
    }

    private boolean doctor_m$rwf$isRiding() {
        return ((ServerGamePacketListenerImpl) (Object) this).player.getVehicle() instanceof RwfTardisEntity;
    }
}
