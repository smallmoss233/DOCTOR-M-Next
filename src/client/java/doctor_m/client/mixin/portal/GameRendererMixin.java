package doctor_m.client.mixin.portal;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderTarget;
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

@Mixin(GameRenderer.class)
public class GameRendererMixin {

    private static final Identifier TARDIS_CRASHED_POST = Identifier.fromNamespaceAndPath("doctor_m", "tardis_crashed");

    @Shadow @Final private List<Identifier> requestedPostEffects;

    @Inject(method = "mainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void stp$redirectMainTarget(CallbackInfoReturnable<RenderTarget> cir) {
        RenderTarget target = PortalTarget.current();
        if (target != null) {
            cir.setReturnValue(target);
        }
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void stp$renderOffscreenPass(CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        PortalViewManager.get().renderOffscreenPass();
    }

    /**
     * 抓 vanilla 实际上传的 CPU 侧投影矩阵（bobHurt + bobView 已合成完毕）。
     *
     * <p>注入点 = {@code RenderSystem.setProjectionMatrix} 调用之前。此时局部变量
     * {@code projectionMatrix} 已完成 {@code P_base · bobHurt · bobView} 的合成，
     * 且尚未被传送门/恶心的屏幕空间特效修改（那部分与 bob 无关，抓早了反而更准）。
     *
     * <p><b>为什么不用 GPU 读</b>：{@code getProjectionMatrixBuffer()} 返回的
     * {@code GpuBufferSlice} 是 {@code USAGE_UNIFORM}，没有 {@code USAGE_MAP_READ}，
     * {@code map(true,false)} 必抛 {@code IllegalStateException: Buffer is not readable}
     * ——实测每帧一次，已刷 5697 条堆栈。CPU 侧截获是唯一可行路径。
     *
     * <p>{@code @Local} 按类型匹配：{@code renderLevel} 里只有一个 {@code Matrix4f}
     * 局部变量（{@code bobStack.last().pose()} 是表达式临时值，不是局部变量），
     * 所以不需要 ordinal。
     */
    @Inject(
            method = "renderLevel()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(" +
                            "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;" +
                            "Lcom/mojang/blaze3d/ProjectionType;)V"
            )
    )
    private void stp$captureLevelProjection(CallbackInfo ci, @Local Matrix4f projectionMatrix) {
        PortalViewManager.captureMainProjection(projectionMatrix);
    }

    @Inject(method = "update(Lnet/minecraft/client/DeltaTracker;)V", at = @At("TAIL"))
    private void stp$addCrashPostEffect(DeltaTracker deltaTracker, CallbackInfo ci) {
        if (TardisClientCrashState.isInCrashedTardis(Minecraft.getInstance())) {
            this.requestedPostEffects.add(TARDIS_CRASHED_POST);
        }
    }
}