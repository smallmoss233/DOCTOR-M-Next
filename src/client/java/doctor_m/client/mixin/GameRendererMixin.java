package doctor_m.client.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import doctor_m.client.tardis.portal.PortalTarget;
import doctor_m.client.tardis.portal.PortalViewManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 门户离屏渲染的两个钩子：输出目标重定向 + 离屏 pass 驱动。 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {

    /** 门户 pass 期间把主渲染目标换成门户 FBO。
     *  在 mainRenderTarget() 本体上拦一次即可覆盖 LevelRenderer 内全部调用点（含 lambda 与构造参数）。 */
    @Inject(method = "mainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void stp$redirectMainTarget(CallbackInfoReturnable<RenderTarget> cir) {
        RenderTarget target = PortalTarget.current();
        if (target != null) {
            cir.setReturnValue(target);
        }
    }

    /** 门户离屏 pass 驱动点。必须在 vanilla extract 之前跑，pass 蹭脏的 uniform/投影/fog 槽位
     *  才会被主流程自行恢复；GameRenderer.render 每帧恰好一次，也天然避免了挂
     *  LevelRenderer.render 会产生的自身递归。 */
    @Inject(method = "render", at = @At("HEAD"))
    private void stp$renderOffscreenPass(CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        PortalViewManager.get().renderOffscreenPass();
    }
}