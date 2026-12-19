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
 * 穿门视角端：虚拟相机 + 钉洞视锥 + 离屏渲染目标。
 *
 * <p>视锥契约：{@link Frustum#valid} 是停渲信号——valid=false 时 projectionMatrix
 * 只是单位矩阵占位，喂给 vanilla 的 Frustum / LevelExtractor 会让
 * offsetToFullyIncludeCameraCube 的迭代永不收敛 → 渲染线程无异常无日志的活锁。
 * 生产方负责标 invalid，消费方（PortalDimRenderContext.render）必须先查 valid 再用矩阵。
 */
public final class PortalCamera {

    private static final Vec3 WORLD_UP = new Vec3(0, 1, 0);

    public final Vec3 position;
    public final Vec3 forward;
    public final Vec3 right;
    public final Vec3 up;
    /** 世界 → 视图空间的变换矩阵（相机朝 -Z 看） */
    public final Matrix4f viewMatrix;

    public PortalCamera(DoorHole localHole, Direction localFacing, DoorHole remoteHole, Direction remoteFacing, Vec3 playerPos) {
        this.position = mapThroughPortal(localHole, localFacing, remoteHole, remoteFacing, playerPos);
        this.forward = dirVec(remoteFacing);
        this.right = dirVec(remoteFacing.getClockWise()).scale(-1);
        this.up = WORLD_UP;
        this.viewMatrix = new Matrix4f().lookAt(
                (float) position.x, (float) position.y, (float) position.z,
                (float) (position.x + forward.x), (float) (position.y + forward.y), (float) (position.z + forward.z),
                (float) up.x, (float) up.y, (float) up.z);
    }

    private static Vec3 centerOf(DoorHole hole) {
        return hole.tl().add(hole.tr()).add(hole.br()).add(hole.bl()).scale(0.25);
    }

    private static Vec3 dirVec(Direction dir) {
        return new Vec3(dir.getStepX(), dir.getStepY(), dir.getStepZ());
    }

    /** 门平面点的穿门映射（180° 旋转约定）。相机位置与可见多边形换侧共用这一份约定。 */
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

    /** 钉洞视锥：由虚拟相机 + 远程门洞多边形构造。 */
    public static final class Frustum {

        public final Matrix4f projectionMatrix;
        public final boolean valid;

        /** near 相对门洞平面的回退量，避免角点恰好压在 near 上产生边界锯齿 */
        private static final float NEAR_BACKOFF = 0.005f;
        /** 玩家贴门到这个距离以内就停渲（穿门语义，fade 会盖住） */
        private static final float MIN_PLANE_DIST = 0.02f;
        /** 门洞中心到虚拟相机的距离上限：世界边界（26.x ±3e7） */
        private static final float MAX_PLANE_DIST = 3.1e7f;
        /**
         * 视锥角下限（弧度）。退化判定必须用 span/near 而不是绝对跨度：
         * near ≈ 玩家到门的距离，用绝对阈值会在离门稍远时把正常窄视锥误判为针尖。
         */
        private static final float MIN_FRUSTUM_ANGLE = 1.0e-6f;

        public Frustum(PortalCamera cam, List<Vec3> poly, DoorHole remoteHole, float far) {
            Vec3 holeCenter = centerOf(remoteHole);
            float planeDist = (float) holeCenter.subtract(cam.position).dot(cam.forward);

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

            float spanW = right - left;
            float spanH = top - bottom;
            if (spanW <= 0f || spanH <= 0f
                    || spanW / near < MIN_FRUSTUM_ANGLE || spanH / near < MIN_FRUSTUM_ANGLE) {
                this.projectionMatrix = new Matrix4f();
                this.valid = false;
                return;
            }

            Matrix4f pm = frustumReversedZ(left, right, bottom, top, near, farClamped);
            this.valid = isFinite(pm);
            this.projectionMatrix = this.valid ? pm : new Matrix4f();
        }

        /** 无逐帧 64 字节的 float[] 分配；JOML 较新版本可直接用 m.isFinite() */
        private static boolean isFinite(Matrix4f m) {
            return Float.isFinite(m.m00()) && Float.isFinite(m.m01()) && Float.isFinite(m.m02()) && Float.isFinite(m.m03())
                    && Float.isFinite(m.m10()) && Float.isFinite(m.m11()) && Float.isFinite(m.m12()) && Float.isFinite(m.m13())
                    && Float.isFinite(m.m20()) && Float.isFinite(m.m21()) && Float.isFinite(m.m22()) && Float.isFinite(m.m23())
                    && Float.isFinite(m.m30()) && Float.isFinite(m.m31()) && Float.isFinite(m.m32()) && Float.isFinite(m.m33());
        }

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

    /** 离屏渲染目标。 */
    public static final class Framebuffer {

        /** 惰性创建：首次 resize 才分配 */
        private TextureTarget target;

        /**
         * 带迟滞的尺寸调整。resize = 销毁重建纹理，很贵：需求落在
         * [当前×0.75, 当前] 内不动；增长按需求×1.3 预占，避免逼近门时连续重分配。
         * FBO 比需求大只是轻度过采样，映射自洽不受影响。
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

        /** 需求 → 分配尺寸：×1.3 预占 → 256px 对齐 → PORTAL_FBO_MAX 显存安全阀 clamp */
        private static int grow(int need) {
            int snapped = (need * 13 / 10 + 255) / 256 * 256;
            return Math.min(StpConfig.PORTAL_FBO_MAX, Math.max(256, snapped));
        }

        /** 以下三个读取方法要求先调用过 resize。 */
        public int width() { return target.width; }
        public int height() { return target.height; }
        public TextureTarget getTarget() { return target; }

        /** destroy 后回到未分配态；对象被复用时下次 resize 会自动重建。 */
        public void destroy() {
            if (target != null) {
                target.destroyBuffers();
                target = null;
            }
        }
    }
}