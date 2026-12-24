package doctor_m.client.mixin.rwf;

import com.mojang.blaze3d.vertex.PoseStack;
import doctor_m.client.tardis.RwfRenderStateDuck;
import doctor_m.tardis.entities.RwfTardisEntity;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * RWF 骑手从渲染层硬扣：骑着 RWF 实体的活体（玩家）整个 submit 取消——
 * 身体/盔甲/手持/名牌/幽灵一条全没。（原版对 isInvisible 的实体不是不画，是画 15% 幽灵，
 * 层里的盔甲手持也照画——半透明箱子一衬就看见了，setInvisible 靠不住。）
 * submit 手里只有 state 没实体，所以 extractRenderState 时经 duck 接口打标、submit 时读标。
 */
@Mixin(LivingEntityRenderer.class)
public abstract class LivingEntityRendererMixin {

    @Inject(method = "extractRenderState", at = @At("RETURN"))
    private void doctor_m$markRwfPilot(LivingEntity entity, LivingEntityRenderState state, float partialTick, CallbackInfo ci) {
        ((RwfRenderStateDuck) state).doctor_m$setSkipRwf(entity.getVehicle() instanceof RwfTardisEntity);
    }

    @Inject(method = "submit", at = @At("HEAD"), cancellable = true)
    private void doctor_m$skipRwfPilot(LivingEntityRenderState state, PoseStack poseStack,
                                       SubmitNodeCollector collector, CameraRenderState camera, CallbackInfo ci) {
        if (((RwfRenderStateDuck) state).doctor_m$skipRwf()) ci.cancel(); // 连 super.submit（名牌）一起不画
    }
}