package doctor_m.client.mixin.portal;

import com.mojang.blaze3d.pipeline.RenderTarget;
import doctor_m.client.tardis.TardisClientCrashState;
import doctor_m.client.tardis.portal.PortalTarget;
import doctor_m.client.tardis.portal.PortalViewManager;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * 门户离屏渲染的两个钩子（输出目标重定向 + 离屏 pass 驱动）
 * + 坠机血红后期注入（往 vanilla 每帧重建的请求列表里塞我们的 post effect）。
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {

    /** 对应 assets/doctor_m/post_effect/tardis_crashed.json。 */
    private static final Identifier TARDIS_CRASHED_POST = Identifier.fromNamespaceAndPath("doctor_m", "tardis_crashed");

    @Shadow
    @Final
    private List<Identifier> requestedPostEffects;

    /**
     * 门户 pass 期间把主渲染目标换成门户 FBO。
     * 在 mainRenderTarget() 本体上拦一次即可覆盖 LevelRenderer 内全部调用点（含 lambda 与构造参数）。
     */
    @Inject(method = "mainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void stp$redirectMainTarget(CallbackInfoReturnable<RenderTarget> cir) {
        RenderTarget target = PortalTarget.current();
        if (target != null) {
            cir.setReturnValue(target);
        }
    }

    /**
     * 门户离屏 pass 驱动点。必须在 vanilla extract 之前跑，pass 蹭脏的 uniform/投影/fog 槽位
     * 才会被主流程自行恢复；GameRenderer.render 每帧恰好一次，也天然避免了挂
     * LevelRenderer.render 会产生的自身递归。
     *
     * <p>此驱动点读到的投影/pose 快照滞后一帧——由 PortalViewManager 的一帧自适应预测消去
     * （急停时 bob 幅度的几何衰减被 |A|/|B| 增益精确外推，稳态行走误差二阶小量）。
     * <b>勿把驱动点后移</b>：vanilla 的投影/fog/默认 uniform setup 完成后再跑离屏，
     * 会污染主渲染要绑定的槽位，而 restore 清单无法在本侧安全枚举。
     */
    @Inject(method = "render", at = @At("HEAD"))
    private void stp$renderOffscreenPass(CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        PortalViewManager.get().renderOffscreenPass();
    }

    /**
     * 坠机血红后期请求。update() 每帧先 clear 再重建 requestedPostEffects，
     * TAIL 注入天然幂等；人在坏船里就追加 doctor_m:tardis_crashed，
     * 加载/黑名单/每帧应用全由 vanilla 后期管线驱动（炸了也只进 failedPostEffects 拉黑，不崩游戏）。
     */
    @Inject(method = "update(Lnet/minecraft/client/DeltaTracker;)V", at = @At("TAIL"))
    private void stp$addCrashPostEffect(DeltaTracker deltaTracker, CallbackInfo ci) {
        if (TardisClientCrashState.isInCrashedTardis(Minecraft.getInstance())) {
            this.requestedPostEffects.add(TARDIS_CRASHED_POST);
        }
    }
}