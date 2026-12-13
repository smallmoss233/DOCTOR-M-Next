package doctor_m.client.mixin;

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
 * <p>反编译实锤的三个死循环入口：
 * <ol>
 *   <li><b>viewVector 零向量/NaN</b>：每轮 camX -= viewVector.x*4 = 0，camX/camY/camZ
 *   不变，intersectAab 参数不变，永不退出；</li>
 *   <li><b>intersectAab 永远不返回 -2</b>：视锥针尖化/退化时，cube 倒退到宇宙尽头
 *   也不"完全在内"；</li>
 *   <li><b>cubeSize &lt;= 0</b>：floor/ceil 出 Inf/NaN，intersectAab 参数非法。</li>
 * </ol>
 * 纯 Java 活锁：RUNNABLE 空转、不抛异常、不写日志，渲染线程永久卡死。
 * 生产环境 JIT 把死循环编译成紧循环（DEV 下 debugger 让它退化成慢循环，
 * 所以 DEV 只是卡顿、生产才死）。
 *
 * <p>本 mixin <b>完全重写</b>该方法（@Inject HEAD cancellable），保留 vanilla
 * 数学逻辑，增加：
 * <ul>
 *   <li>相机坐标 NaN / 世界边界外守卫；</li>
 *   <li>viewVector 零向量/NaN 守卫；</li>
 *   <li>cubeSize &lt;= 0 守卫；</li>
 *   <li>迭代上限 {@link #MAX_OFFSET_ITERATIONS}（= 1024 轮 × 4 格 = 4096 格倒退，
 *   远超正常场景所需的几十到几百格），超限即止——宁可少画几个区块边界，
 *   不让渲染线程卡死。</li>
 * </ul>
 *
 * <p><b>维护契约</b>：若未来升级 26.x 修改了 offsetToFullyIncludeCameraCube 的语义
 * （偏移方向、cubeSize 用法、返回值约定），本 mixin 必须同步——它不再转发
 * vanilla 实现，完全接管了方法体。
 *
 * <p>为什么不 @Redirect 只拦 intersectAab：@Redirect 需要额外的计数器状态管理
 * （@Inject HEAD 重置 + @Redirect 里增减），且 camZ2 是 vanilla 循环初始化里的
 * 局部变量，未来结构变化时 @Redirect 的计数器语义会漂移。整体重写虽然会屏蔽
 * 未来 vanilla 的小改动，但可读性和确定性远胜——且这个方法的数学语义（倒退
 * 相机使 cube 进锥）本身极其稳定，不太可能大改。
 */
@Mixin(Frustum.class)
public class FrustumMixin {

    /** 26.x 世界边界（±3e7）；留余量到 3.1e7。 */
    private static final double WORLD_BOUND = 3.1e7;
    /** Y 方向合法范围远小于水平：build height 通常 [-64, 320]，±1e4 是保守上限。 */
    private static final double Y_BOUND = 1.0e4;

    /**
     * 迭代上限：1024 轮 × 4 格/轮 = 4096 格倒退。
     * <p>正常场景所需轮数：主视角的 cube 就在相机附近，几轮到几十轮；
     * 门户视角的 cube 也在虚拟相机附近，同样。4096 格是极端贴脸 + 极端
     * 视角下的保守上限，正常路径永远不会触发。
     */
    private static final int MAX_OFFSET_ITERATIONS = 1024;

    /** 保险丝触发计数（节流日志用；每 256 次触发打一条）。 */
    private static long doctor_m$livelockEvents = 0;

    @Shadow private FrustumIntersection intersection;
    @Shadow private Vector4f viewVector;
    @Shadow private double camX;
    @Shadow private double camY;
    @Shadow private double camZ;

    @Inject(
            method = "offsetToFullyIncludeCameraCube(I)Lnet/minecraft/client/renderer/culling/Frustum;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void doctor_m$guardedOffsetToFullyIncludeCameraCube(int cubeSize, CallbackInfoReturnable<Frustum> cir) {
        Frustum self = (Frustum) (Object) this;

        // ---- 守卫 0：cubeSize 必须为正 ----
        if (cubeSize <= 0) {
            cir.setReturnValue(self);
            return;
        }

        // ---- 守卫 1：相机坐标必须有限 ----
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            cir.setReturnValue(self);
            return;
        }

        // ---- 守卫 2：相机坐标必须在世界边界内 ----
        // 超出必然来自上游坐标污染（异常 DoorHole、错误的 mapThroughPortal 结果等）；
        // 从这里倒退 4 格永远追不到区块 → 活锁。
        if (Math.abs(camX) > WORLD_BOUND || Math.abs(camY) > Y_BOUND || Math.abs(camZ) > WORLD_BOUND) {
            cir.setReturnValue(self);
            return;
        }

        // ---- 守卫 3：viewVector 必须有效且非零 ----
        // 零向量 → 每轮 camX -= 0，循环参数不变 → 死循环。
        if (viewVector == null
                || !Float.isFinite(viewVector.x)
                || !Float.isFinite(viewVector.y)
                || !Float.isFinite(viewVector.z)
                || (viewVector.x == 0f && viewVector.y == 0f && viewVector.z == 0f)) {
            cir.setReturnValue(self);
            return;
        }

        // ---- 手写偏移：vanilla 数学逻辑 + 迭代上限 ----
        // cube 角在循环外算，与 vanilla 一致（camZ2 是 vanilla 循环初始化里的
        // 局部变量，同样只算一次）。
        double camX1 = Math.floor(camX / (double) cubeSize) * (double) cubeSize;
        double camY1 = Math.floor(camY / (double) cubeSize) * (double) cubeSize;
        double camZ1 = Math.floor(camZ / (double) cubeSize) * (double) cubeSize;
        double camX2 = Math.ceil(camX / (double) cubeSize) * (double) cubeSize;
        double camY2 = Math.ceil(camY / (double) cubeSize) * (double) cubeSize;
        double camZ2 = Math.ceil(camZ / (double) cubeSize) * (double) cubeSize;

        int iter = 0;
        for (; iter < MAX_OFFSET_ITERATIONS; iter++) {
            int result = intersection.intersectAab(
                    (float) (camX1 - camX), (float) (camY1 - camY), (float) (camZ1 - camZ),
                    (float) (camX2 - camX), (float) (camY2 - camY), (float) (camZ2 - camZ));
            if (result == -2) {
                break;   // 完全在内，收敛
            }
            camX -= (double) (viewVector.x * 4.0f);
            camY -= (double) (viewVector.y * 4.0f);
            camZ -= (double) (viewVector.z * 4.0f);
        }

        // ---- 保险丝触发：退化视锥 + 不收敛 ----
        // 此时已经做了 1024 轮偏移，camX/camY/camZ 退到 -4096 格方向。
        // 保持在这个位置返回：画面可能少画几个区块边界（视锥外的正常剔除），
        // 但绝不卡死。下一帧 prepare() 会重置 camX/camY/camZ 到主相机位置，
        // 循环重新开始。
        if (iter >= MAX_OFFSET_ITERATIONS) {
            // 节流日志：每 256 次触发打一条，避免洪水
            if ((++doctor_m$livelockEvents & 0xFFL) == 1L) {
                System.err.println("[doctor_m/Frustum] livelock guard tripped after "
                        + MAX_OFFSET_ITERATIONS + " iterations; cam=("
                        + camX + "," + camY + "," + camZ + ") viewVector=("
                        + viewVector.x + "," + viewVector.y + "," + viewVector.z + ")");
            }
        }

        cir.setReturnValue(self);
    }
}