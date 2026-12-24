package doctor_m.client.mixin.portal;

import com.mojang.renderpearl.api.commands.RenderPass;
import doctor_m.client.tardis.portal.PortalTarget;
import doctor_m.client.tardis.portal.PortalMaskRenderer;
import doctor_m.client.tardis.portal.PortalViewManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 门户在主渲染通道上的两个绘制点：遮罩（挖洞）与最终贴图。
 *
 * <p>离屏驱动点<b>不在这里</b>：vanilla 的投影/fog/默认 uniform setup 完成后再跑离屏，
 * 会污染主渲染要绑定的槽位；驱动点保留在 GameRenderer.render HEAD（见 GameRendererMixin），
 * 快照滞后由 PortalViewManager 的一帧自适应预测消去。
 */
@Mixin(LevelRenderer.class)
public class LevelRendererMixin {

    /** 实体通道开头画遮罩。重入闸门：门户离屏 pass 期间 gameRenderState 是主相机状态，且不能往 FBO 里挖洞。 */
    @Inject(method = "executeSolid", at = @At("HEAD"))
    private void onExecuteSolidHead(ChunkSectionsToRender chunkSectionsToRender, FeatureRenderDispatcher.PreparedFrame featureFrame, RenderPass renderPass, CallbackInfo ci) {
        if (PortalTarget.active()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        PortalMaskRenderer.renderMask(renderPass, camera);
    }

    /** 实体通道结尾贴门户 quad。重入闸门：防止门户 FBO 在自己里面采样+渲染自己。 */
    @Inject(method = "executeSolid", at = @At("TAIL"))
    private void onExecuteSolidTail(ChunkSectionsToRender chunkSectionsToRender, FeatureRenderDispatcher.PreparedFrame featureFrame, RenderPass renderPass, CallbackInfo ci) {
        if (PortalTarget.active()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        PortalViewManager.get().renderPortalQuad(renderPass);
    }
}
