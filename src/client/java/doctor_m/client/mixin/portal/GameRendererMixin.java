package doctor_m.client.mixin.portal;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import doctor_m.client.tardis.TardisClientCrashState;
import doctor_m.client.tardis.portal.PortalTarget;
import doctor_m.client.tardis.portal.PortalViewManager;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

import static doctor_m.DOCTOR_M.MOD_ID;

/**
 * GameRenderer 上的门户钩子。
 *
 * <p>{@code render} HEAD 是离屏入口，跑完所有门户离屏 pass；窗口（{@link PortalTarget}）由
 * PortalViewManager 开关，窗口内重定向 mainRenderTarget / lightmap 两个取值口，窗口外一律走 vanilla。
 * 时序契约见 PortalDimRenderContext 类注释。
 *
 * <p>末尾两个钩子与窗口无关：抓主投影（bob 补偿唯一数据源）、坠毁后处理。
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {

    private static final Identifier TARDIS_CRASHED_POST = Identifier.fromNamespaceAndPath(MOD_ID, "tardis_crashed");

    @Shadow
    @Final
    private List<Identifier> requestedPostEffects;

    // ---- 离屏 pass 入口 ----

    /** vanilla extract 之前跑完所有门户离屏 pass；之后主流程全量重写共享槽。 */
    @Inject(method = "render", at = @At("HEAD"))
    private void stp$renderOffscreenPass(CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        PortalViewManager.get().renderOffscreenPass();
    }

    // ---- 主视角捕获（与窗口无关）----

    /**
     * 抓 vanilla 实际上传的 CPU 侧投影矩阵：此时 bobHurt / bobView 已合成，屏幕空间特效尚未叠加。
     *
     * <p>不读 GPU：getProjectionMatrixBuffer() 的 slice 是 USAGE_UNIFORM，没有 MAP_READ，
     * map 必抛 IllegalStateException——CPU 侧截获是唯一可行路径。
     *
     * <p>@Local 按类型匹配：renderLevel 里只有这一个 Matrix4f 局部变量，不需要 ordinal。
     */
    @Inject(
            method = "renderLevel()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix("
                            + "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
                            + "Lcom/mojang/blaze3d/ProjectionType;)V"
            )
    )
    private void stp$captureLevelProjection(CallbackInfo ci, @Local Matrix4f projectionMatrix) {
        PortalViewManager.captureMainProjection(projectionMatrix);
    }

    // ---- 窗口内重定向：窗口外 current() 为 null，直接走 vanilla ----

    /** LevelRenderer / SkyRenderer / OIT / depthBounds 取主目标全经此（8 处调用点）。 */
    @Inject(method = "mainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void stp$redirectMainTarget(CallbackInfoReturnable<RenderTarget> cir) {
        RenderTarget target = PortalTarget.current();
        if (target != null) cir.setReturnValue(target);
    }

    /**
     * lightmap() / levelLightmap() 消费点分散在两边，共用同一份重定向。
     *
     * <p><b>注意</b>：多目标 @Inject 是全有或全无——两个方法必须同时存在，
     * 少一个整个注入点失效（不会只失效一半）。升级 MC 版本时先确认这两个方法还在。
     */
    @Inject(method = {"lightmap", "levelLightmap"}, at = @At("HEAD"), cancellable = true)
    private void stp$redirectLightmap(CallbackInfoReturnable<GpuTextureView> cir) {
        GpuTextureView view = PortalTarget.currentLightmap();
        if (view != null) cir.setReturnValue(view);
    }

    // ---- 坠毁后处理（与门户无关）----

    @Inject(method = "update(Lnet/minecraft/client/DeltaTracker;)V", at = @At("TAIL"))
    private void stp$addCrashPostEffect(DeltaTracker deltaTracker, CallbackInfo ci) {
        if (TardisClientCrashState.isInCrashedTardis(Minecraft.getInstance())) {
            this.requestedPostEffects.add(TARDIS_CRASHED_POST);
        }
    }
}