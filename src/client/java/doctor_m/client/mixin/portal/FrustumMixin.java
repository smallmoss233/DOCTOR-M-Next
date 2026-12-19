package doctor_m.client.mixin.portal;

import doctor_m.client.tardis.portal.PortalPassContext;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.FrustumIntersection;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 26.x 的 offsetToFullyIncludeCameraCube 是收敛循环：每轮沿 -viewVector 倒退 4 格，
 * 直到相机所在 cube 完全进锥（intersectAab == -2）。
 *
 * <h2>修复 1：活锁保险丝（卡死）</h2>
 * 反编译实锤的三个死循环入口：viewVector 零向量/NaN；intersectAab 永不返回 -2
 * （视锥针尖化）；cubeSize &lt;= 0。本 mixin 手写偏移逻辑，加：
 * 守卫 0-3（cubeSize/相机有限/世界边界/viewVector）+ 迭代上限 1024 轮。
 * 保险丝触发时恢复 camX/camY/camZ（上一版不恢复，导致后续剔除全错）。
 *
 * <h2>修复 2：portal 期间 no-op（剔除方向反转）</h2>
 * portal 视锥是钉洞斜投影视锥（m20/m21 非零），破坏了 vanilla「viewVector =
 * matrix^T * (0,0,1,0) 等于真实视线方向」的假设。offset 沿错误 viewVector
 * 倒退相机，把 camX 退到离真实虚拟相机很远的位置。后续 cubeInFrustum 用
 * 错误 camX 算相对坐标——近处区块相对位置变化最大，被错误剔除（用户实测
 * 「越远越近被剔除」）。{@link PortalPassContext#isActive()} 时直接 no-op。
 *
 * <p><b>维护契约</b>：若未来升级 26.x 修改 offsetToFullyIncludeCameraCube
 * 语义（偏移方向、cubeSize 用法、返回值约定），本 mixin 必须同步——它完全
 * 接管方法体，不再转发 vanilla 实现。
 */
@Mixin(Frustum.class)
public class FrustumMixin {

    private static final double WORLD_BOUND = 3.1e7;
    private static final double Y_BOUND = 1.0e4;
    private static final int MAX_OFFSET_ITERATIONS = 1024;
    /** 仅用于错误日志限流（每 256 次活锁打 1 条） */
    private static int doctor_m$livelockEvents = 0;

    @Shadow private FrustumIntersection intersection;
    @Shadow private Vector4f viewVector;
    @Shadow private double camX;
    @Shadow private double camY;
    @Shadow private double camZ;

    @Inject(
            method = "offsetToFullyIncludeCameraCube(I)Lnet/minecraft/client/renderer/culling/Frustum;",
            at = @At("HEAD"), cancellable = true
    )
    private void doctor_m$guardedOffsetToFullyIncludeCameraCube(int cubeSize, CallbackInfoReturnable<Frustum> cir) {
        Frustum self = (Frustum) (Object) this;

        // ---- 守卫：portal 期间 no-op（剔除方向反转问题）----
        if (PortalPassContext.isActive()) {
            cir.setReturnValue(self);
            return;
        }
        // ---- 守卫 0：cubeSize 必须为正 ----
        if (cubeSize <= 0) {
            cir.setReturnValue(self);
            return;
        }
        // ---- 守卫 1+2：相机坐标有限且在世界边界内 ----
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)
                || Math.abs(camX) > WORLD_BOUND || Math.abs(camY) > Y_BOUND || Math.abs(camZ) > WORLD_BOUND) {
            cir.setReturnValue(self);
            return;
        }
        // ---- 守卫 3：viewVector 必须有效且非零 ----
        if (viewVector == null
                || !Float.isFinite(viewVector.x) || !Float.isFinite(viewVector.y) || !Float.isFinite(viewVector.z)
                || (viewVector.x == 0f && viewVector.y == 0f && viewVector.z == 0f)) {
            cir.setReturnValue(self);
            return;
        }

        // ---- 手写偏移：vanilla 数学 + 迭代上限 ----
        final double originalCamX = camX;
        final double originalCamY = camY;
        final double originalCamZ = camZ;
        final double cubeSizeD = cubeSize;
        // 步进向量与 cubeSize 提到循环外，热路径上省掉每次迭代的重复乘法/装箱
        final double stepX = -viewVector.x * 4.0;
        final double stepY = -viewVector.y * 4.0;
        final double stepZ = -viewVector.z * 4.0;

        int iter = 0;
        for (; iter < MAX_OFFSET_ITERATIONS; iter++) {
            double camX1 = Math.floor(camX / cubeSizeD) * cubeSizeD;
            double camY1 = Math.floor(camY / cubeSizeD) * cubeSizeD;
            double camZ1 = Math.floor(camZ / cubeSizeD) * cubeSizeD;
            double camX2 = Math.ceil(camX / cubeSizeD) * cubeSizeD;
            double camY2 = Math.ceil(camY / cubeSizeD) * cubeSizeD;
            double camZ2 = Math.ceil(camZ / cubeSizeD) * cubeSizeD;

            int result = intersection.intersectAab(
                    (float) (camX1 - camX), (float) (camY1 - camY), (float) (camZ1 - camZ),
                    (float) (camX2 - camX), (float) (camY2 - camY), (float) (camZ2 - camZ));
            if (result == -2) {
                break;
            }
            camX += stepX;
            camY += stepY;
            camZ += stepZ;
        }

        if (iter >= MAX_OFFSET_ITERATIONS) {
            camX = originalCamX;
            camY = originalCamY;
            camZ = originalCamZ;
            // 报错点：限流输出（每 256 次活锁 1 条），只带定位所需的最小诊断信息
            if ((++doctor_m$livelockEvents & 0xFF) == 1) {
                System.err.println("[doctor_m/Frustum] livelock guard tripped, cam=("
                        + originalCamX + "," + originalCamY + "," + originalCamZ
                        + ") viewVector=(" + viewVector.x + "," + viewVector.y + "," + viewVector.z + ")");
            }
        }

        cir.setReturnValue(self);
    }
}