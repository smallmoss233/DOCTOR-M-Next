package doctor_m.mixin;

import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 半物质化穿墙：载具 noPhysics 时跳过 handleMoveVehicle 的回弹。
 * isEntityCollidingWithAnythingNew 连方块碰撞一起查（getPreMoveCollisions），
 * 是船在方块边缘被推回的真凶；noPhysics 直接判"没碰到"。
 * 不用 @At(target)，没有 owner/描述符校验的问题。
 */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class ServerGamePacketListenerMixin {

    @Inject(method = "isEntityCollidingWithAnythingNew", at = @At("HEAD"), cancellable = true)
    private void doctor_m$phasingNoNewCollision(LevelReader level, Entity entity, AABB oldBox,
                                                double x, double y, double z, CallbackInfoReturnable<Boolean> cir) {
        if (entity.noPhysics) {
            cir.setReturnValue(false);
        }
    }
}