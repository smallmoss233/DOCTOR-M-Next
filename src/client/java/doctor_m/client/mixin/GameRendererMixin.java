package doctor_m.client.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import doctor_m.client.tardis.portal.PortalViewManager;
import doctor_m.client.stp.StpPortalTarget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public class GameRendererMixin {

    /**
     * 输出目标重定向 —— 全工程唯一需要的渲染目标注入点。
     *
     * <p>{@code mainRenderTarget()} 在 LevelRenderer 里被调用 8 处
     * （frame graph importExternal / clearPass lambda / SkyRenderer 构造 /
     * executeOit ×2 / executeDepthBoundsCull …），在方法本体上拦一次全部覆盖，
     * 包括 lambda 和构造参数里的间接调用。窗口外（GUI/HUD）返回 null 走原版。
     */
    @Inject(method = "mainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void stp$redirectMainTarget(CallbackInfoReturnable<RenderTarget> cir) {
        RenderTarget target = StpPortalTarget.current();
        if (target != null) {
            cir.setReturnValue(target);
        }
    }

    /**
     * 门户离屏 pass 驱动点 —— 从 LevelRenderer.render HEAD 迁移过来。
     *
     * <p>迁移动机：
     * <ol>
     *   <li>时序：必须在 vanilla extract <b>之前</b>跑，门户 pass 蹭脏的
     *       GlobalSettingsUniform / 投影矩阵 / fog 槽位才会被主流程自己恢复；</li>
     *   <li>递归：LevelRenderer 是按类注入的，挂它 HEAD 会在 lr2.render 上再次
     *       触发自己 → 无限递归。GameRenderer.render 每帧恰好一次，机制上免疫。</li>
     * </ol>
     */
    @Inject(method = "render", at = @At("HEAD"))
    private void stp$renderOffscreenPass(CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        PortalViewManager.get().renderOffscreenPass();
    }
}
