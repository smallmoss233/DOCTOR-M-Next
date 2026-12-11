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
 * Camera + 远程门洞派生（构造签名直接吃 PortalCamera），Framebuffer 是该视角的输出画布。
 *
 * <p>对外引用变化：
 * <pre>
 * PortalFrustum → PortalCamera.Frustum
 * PortalFramebuffer → PortalCamera.Framebuffer
 * </pre>
 */
public final class PortalCamera {

    private static final Vec3 WORLD_UP = new Vec3(0, 1, 0);

    public final Vec3 position;
    public final Vec3 forward;
    public final Vec3 right;
    public final Vec3 up;

    /** 世界 → 视图空间的变换矩阵（相机朝 -Z 看），供 DynamicTransforms 使用。 */
    public final Matrix4f viewMatrix;

    public PortalCamera(DoorHole localHole, Direction localFacing, DoorHole remoteHole, Direction remoteFacing, Vec3 playerPos) {
        // 相机位置 = 玩家眼位的穿门映射，与门平面点映射共用同一份实现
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

        /** false 表示视锥无效，当前视角已超出安全范围，应跳过渲染 */
        public final boolean valid;

        /** near 相对门洞平面的回退量，避免角点恰好压在 near 上产生边界锯齿 */
        private static final float NEAR_BACKOFF = 0.005f;

        /** 玩家贴门到这个距离以内就停渲（穿门语义，fade 会盖住） */
        private static final float MIN_PLANE_DIST = 0.02f;

        /**
         * 按"屏幕可见多边形"钉扎的视锥：只覆盖玩家实际看得到的那片门洞。
         * poly = 对侧门平面上的凸多边形（本地可见多边形经 mapThroughPortal 映射，≤9 顶点）。
         * 密度恒≈1 的根源：虚拟相机正对门平面 → 平面↔近平面是仿射对应，
         * 钉住 poly 的近平面包围盒 = FBO 恰好覆盖 poly 的门坐标包围矩形。
         */
        public Frustum(PortalCamera cam, List<Vec3> poly, DoorHole remoteHole, float far) {
            Vec3 holeCenter = centerOf(remoteHole);
            float planeDist = (float) holeCenter.subtract(cam.position).dot(cam.forward);
            if (planeDist < MIN_PLANE_DIST || poly.size() < 3) {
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
                if (-v.z <= near) { // 顶点都在门平面上，防御性检查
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
            // 贴边掠射时某轴可能退化为零跨度 → 除零 NaN，夹最小跨度
            if (right - left < 1e-4f) right = left + 1e-4f;
            if (top - bottom < 1e-4f) top = bottom + 1e-4f;
            this.projectionMatrix = frustumReversedZ(left, right, bottom, top, near, farClamped);
            this.valid = true;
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
            if (target != null
                    && width <= target.width && height <= target.height
                    && width >= target.width * 3 / 4 && height >= target.height * 3 / 4) {
                return;
            }
            int gw = grow(width);
            int gh = grow(height);
            if (target == null) {
                target = new TextureTarget("Tardis_Portal_Target", gw, gh,
                        GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
            } else {
                target.resize(gw, gh);
            }
        }

        /** 需求 → 分配尺寸：×1.3 预占 → 256px 对齐 → config 上限 clamp。
         *  256 步进（原 64）把逼近门同一段路的销毁重建次数砍一半以上，多占显存平均 <15%；
         *  clamp 是显存安全阀——4096 上限时贴脸 fullscreen 门单只 FBO 峰值 ~134MB，
         *  2048 下 ~34MB，4K 窗口的极端贴近场景以轻微模糊换取驱动限制内的安全。 */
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