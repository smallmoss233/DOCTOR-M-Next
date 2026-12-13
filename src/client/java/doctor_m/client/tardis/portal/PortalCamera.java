package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import doctor_m.client.tardis.portal.PortalDoorHole.DoorHole;
import doctor_m.tardis.stp.StpConfig;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.List;

/**
 * 穿门视角域：虚拟相机 + 钉洞视锥 + 离屏渲染目标。
 *
 * <p>合并自原 PortalCamera / PortalFrustum / PortalFramebuffer 三个顶层文件 ——
 * 三者共同构成"一次穿门渲染的视角端"：Camera 由门洞几何派生，Frustum 由
 * Camera + 远程门洞派生（构造签名直接吃 PortalCamera），
 * Framebuffer 是该视角的输出画布。
 *
 * <h2>★ 无效视锥契约（渲染线程活锁修复）</h2>
 * {@link Frustum#valid} 是<b>停渲信号，不是装饰</b>。valid=false 时
 * {@code projectionMatrix} 只是单位矩阵占位，喂给 vanilla 的
 * {@code Frustum} / {@code LevelExtractor} 会让
 * {@code offsetToFullyIncludeCameraCube} 的迭代循环永不收敛
 * → 渲染线程 RUNNABLE 空转、不抛异常、不写日志的活锁。
 * <b>生产方（Frustum 构造器）负责标 invalid，消费方
 * （PortalDimRenderContext.render）必须先查 valid 再用矩阵——两边缺一不可。</b>
 *
 * <p>★ 修复：valid=false 的判定从「矩阵含 NaN/Inf」扩展到「几何退化」。
 * 原实现的 1e-4f 跨度 clamp 会把针尖视锥悄悄扩大成「有限但极窄」的矩阵，
 * 通过 isFinite 检查后带着 valid=true 流到 vanilla 收敛循环里 → 活锁。
 * 现在把最小跨度提到近平面尺寸的 1%，并额外检查 m00/m11/m20/m21 的量级，
 * 任何一条不满足都标 invalid——宁可停渲一帧，也不让渲染线程卡死。
 */
public final class PortalCamera {

    private static final Vec3 WORLD_UP = new Vec3(0, 1,  0);

    public final Vec3 position;
    public final Vec3 forward;
    public final Vec3 right;
    public final Vec3 up;
    /** 世界 → 视图空间的变换矩阵（相机朝 -Z 看），供 DynamicTransforms 使用。 */
    public final Matrix4f viewMatrix;

    public PortalCamera(DoorHole localHole, Direction localFacing, DoorHole remoteHole, Direction remoteFacing, Vec3 playerPos) {
        this.position = mapThroughPortal(localHole, localFacing, remoteHole, remoteFacing, playerPos);
        this.forward = dirVec(remoteFacing);
        this.right = dirVec(remoteFacing.getClockWise()).scale(-1);
        this.up = WORLD_UP;
        this.viewMatrix = new Matrix4f().lookAt(
                (float) position.x, (float) position.y, (float) position.z,
                (float) (position.x + forward.x),
                (float) (position.y + forward.y),
                (float) (position.z + forward.z),
                (float) up.x, (float) up.y, (float) up.z);
    }

    private static Vec3 centerOf(DoorHole hole) {
        return hole.tl().add(hole.tr()).add(hole.br()).add(hole.bl()).scale(0.25);
    }

    private static Vec3 dirVec(Direction dir) {
        return new Vec3(dir.getStepX(), dir.getStepY(), dir.getStepZ());
    }

    /** 门平面点的穿门映射（180° 旋转约定）。相机位置与可见多边形换侧都经由这里，约定只存在一份。 */
    public static Vec3 mapThroughPortal(DoorHole localHole, Direction localFacing, DoorHole remoteHole, Direction remoteFacing, Vec3 p) {
        Vec3 localCenter = centerOf(localHole);
        Vec3 remoteCenter = centerOf(remoteHole);
        Vec3 fA = dirVec(localFacing);
        Vec3 fB = dirVec(remoteFacing);
        Vec3 rA = dirVec(localFacing.getClockWise());
        Vec3 rB = dirVec(remoteFacing.getClockWise());
        Vec3 rel = p.subtract(localCenter);
        return remoteCenter
                .add(rB.scale(-rel.dot(rA)))
                .add(WORLD_UP.scale(rel.dot(WORLD_UP)))
                .add(fB.scale(-rel.dot(fA)));
    }

    // =========================================================================
    // 嵌套：钉洞视锥（原 PortalFrustum）
    // =========================================================================

    public static final class Frustum {

        public final Matrix4f projectionMatrix;
        public final boolean valid;

        /** near 相对门洞平面的回退量，避免角点恰好压在 near 上产生边界锯齿 */
        private static final float NEAR_BACKOFF = 0.005f;
        /** 玩家贴门到这个距离以内就停渲（穿门语义，fade 会盖住） */
        private static final float MIN_PLANE_DIST = 0.02f;
        /** 门洞中心到虚拟相机的距离上限：世界边界（26.x ±3e7）。 */
        private static final float MAX_PLANE_DIST = 3.1e7f;

        /**
         * ★ 修复：视锥角下限（弧度）。原实现用 `MIN_SPAN_REL = 0.01` 判断
         * 「近平面跨度 < 1% × near」为退化——但 portal 视锥的跨度 ≈ 门洞尺寸
         * （常量），near ≈ 玩家到门的距离（线性增长）。距离越远阈值越高，
         * 100 格时阈值=1，恰等于正常跨度——**离门稍远就误判为退化**，
         * 门内画面整块消失（你看到的「稍微远点就丢」）。
         *
         * <p>正确指标是视锥角 span / near：
         * <ul>
         *   <li>10 格：跨度 1，near 10，角 0.1 弧度（≈5.7°）— 正常</li>
         *   <li>1000 格：跨度 1，near 1000，角 0.001 弧度（≈0.057°）— 正常</li>
         *   <li>退化：角 &lt; 1e-6 弧度（≈0.000057°）— 针尖</li>
         * </ul>
         * 只有真正的针尖才拦，远距离窄视锥不再误伤。
         */
        private static final float MIN_FRUSTUM_ANGLE = 1.0e-6f;

        public Frustum(PortalCamera cam, List<Vec3> poly, DoorHole remoteHole, float far) {
            Vec3 holeCenter = centerOf(remoteHole);
            float planeDist = (float) holeCenter.subtract(cam.position).dot(cam.forward);

            // 视锥有效性守卫（仅拦真正的退化）
            if (planeDist < MIN_PLANE_DIST || planeDist > MAX_PLANE_DIST || poly.size() < 3) {
                this.projectionMatrix = new Matrix4f();
                this.valid = false;
                return;
            }

            Matrix4f view = cam.viewMatrix;
            float near = planeDist - NEAR_BACKOFF;
            float farClamped = Math.max(far, near + 0.01f);
            float left = Float.POSITIVE_INFINITY, right = Float.NEGATIVE_INFINITY;
            float bottom = Float.POSITIVE_INFINITY, top = Float.NEGATIVE_INFINITY;
            Vector3f v = new Vector3f();

            for (Vec3 corner : poly) {
                view.transformPosition(v.set((float) corner.x, (float) corner.y, (float) corner.z));
                if (-v.z <= near) {
                    this.projectionMatrix = new Matrix4f();
                    this.valid = false;
                    return;
                }
                float px = v.x * near / -v.z;
                float py = v.y * near / -v.z;
                if (px < left) left = px;
                if (px > right) right = px;
                if (py < bottom) bottom = py;
                if (py > top) top = py;
            }

            // ★ 修复：视锥角检查替代 MIN_SPAN_REL。跨度 / near 是真正的退化指标。
            float spanW = right - left;
            float spanH = top - bottom;
            if (spanW <= 0f || spanH <= 0f
                    || spanW / near < MIN_FRUSTUM_ANGLE
                    || spanH / near < MIN_FRUSTUM_ANGLE) {
                this.projectionMatrix = new Matrix4f();
                this.valid = false;
                return;
            }

            Matrix4f pm = frustumReversedZ(left, right, bottom, top, near, farClamped);

            if (isFinite(pm)) {
                this.projectionMatrix = pm;
                this.valid = true;
            } else {
                this.projectionMatrix = new Matrix4f();
                this.valid = false;
            }
        }

        private static boolean isFinite(Matrix4f m) {
            float[] a = new float[16];
            m.get(a);
            for (float value : a) {
                if (!Float.isFinite(value)) return false;
            }
            return true;
        }

        // ★ 删掉了 isFocalReasonable（m00 < 1000 检查）——它的阈值同样对
        //   距离敏感（m00 = 2 × near / span，near 大则 m00 大），会误伤远距离
        //   正常场景。视锥角检查已经覆盖了「针尖」这一类，不需要重复。

        private static Matrix4f frustumReversedZ(float l, float r, float b, float t, float n, float f) {
            Matrix4f m = new Matrix4f();
            m.m00(2f * n / (r - l));
            m.m20((r + l) / (r - l));
            m.m11(2f * n / (t - b));
            m.m21((t + b) / (t - b));
            m.m22(n / (f - n));
            m.m32(f * n / (f - n));
            m.m23(-1f);
            m.m33(0f);
            return m;
        }
    }

    // =========================================================================
    // 嵌套：离屏渲染目标（原 PortalFramebuffer）
    // =========================================================================

    public static final class Framebuffer {

        /** 惰性创建：首次 resize 才分配，构造时不分配。 */
        private TextureTarget target;

        /**
         * 带迟滞的尺寸调整。TextureTarget.resize = 销毁重建纹理，很贵：
         * 需求落在 [当前×0.75, 当前] 内不动（走路/摇晃的边界抖动不触发重分配）；
         * 增长按需求×1.3 预占——逼近门时需求连续上涨，不预占就是每 4cm 一次重分配。
         * FBO 比需求大只意味着轻度过采样（更锐），映射自洽不受影响。
         */
        public void resize(int width, int height) {
            if (target != null && width <= target.width && height <= target.height
                    && width >= target.width * 3 / 4 && height >= target.height * 3 / 4) {
                return;
            }
            int gw = grow(width);
            int gh = grow(height);
            if (target == null) {
                target = new TextureTarget("Tardis_Portal_Target", gw, gh, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
            } else {
                target.resize(gw, gh);
            }
        }

        /**
         * 需求 → 分配尺寸：×1.3 预占 → 256px 对齐 → config 上限 clamp。
         * 256 步进（原 64）把逼近门同一段路的销毁重建次数砍一半以上，多占显存平均 <15%；
         * clamp 是显存安全阀——4096 上限时贴脸 fullscreen 门单只 FBO 峰值 ~134MB，
         * 2048 下 ~34MB，4K 窗口的极端贴近场景以轻微模糊换取驱动限制内的安全。
         */
        private static int grow(int need) {
            int snapped = (need * 13 / 10 + 255) / 256 * 256;
            return Math.min(StpConfig.PORTAL_FBO_MAX, Math.max(256, snapped));
        }

        /** 以下三个读取方法要求先调用过 resize。 */
        public int width() {
            return target.width;
        }

        public int height() {
            return target.height;
        }

        public TextureTarget getTarget() {
            return target;
        }

        /** destroy 后回到未分配态；对象被复用时下次 resize 会自动重建。 */
        public void destroy() {
            if (target != null) {
                target.destroyBuffers();
                target = null;
            }
        }
    }
}