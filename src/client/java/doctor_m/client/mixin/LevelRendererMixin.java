package doctor_m.client.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import doctor_m.client.tardis.portal.PortalMaskRenderer;
import doctor_m.client.tardis.portal.PortalViewManager;
import doctor_m.client.stp.StpPortalTarget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class LevelRendererMixin {

    // NOTE: 原 render HEAD 的 renderOffscreenPass 注入已迁移至 GameRendererMixin ——
    // 新管线会从离屏 pass 内调用第二个 LevelRenderer 实例的 render()，
    // 类级注入会在该实例上再次触发自身导致无限递归。

    @Inject(method = "executeSolid", at = @At("HEAD"))
    private void onExecuteSolidHead(ChunkSectionsToRender chunkSectionsToRender,
                                    FeatureRenderDispatcher.PreparedFrame featureFrame,
                                    RenderPass renderPass, CallbackInfo ci) {
        // 重入闸门：门户 FBO 离屏渲染期间，遮罩必须静默 ——
        // 此时 gameRenderState 里是主相机状态，且不能往 FBO 里挖洞
        if (StpPortalTarget.active()) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        PortalMaskRenderer.renderMask(renderPass, camera);
    }

    @Inject(method = "executeSolid", at = @At("TAIL"))
    private void onExecuteSolidTail(ChunkSectionsToRender chunkSectionsToRender,
                                    FeatureRenderDispatcher.PreparedFrame featureFrame,
                                    RenderPass renderPass, CallbackInfo ci) {
        // 重入闸门：否则门户 FBO 会在自己里面贴自己（同纹理采样+渲染，未定义行为）
        if (StpPortalTarget.active()) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        PortalViewManager.get().renderPortalQuad(renderPass);
    }
}