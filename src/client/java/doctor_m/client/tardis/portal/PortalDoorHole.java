package doctor_m.client.tardis.portal;

import doctor_m.tardis.appearance.TardisAsset;
import doctor_m.tardis.stp.StpConfig;
import mosslib.core.bedrock.BedrockGeometryModel;
import mosslib.core.bedrock.BedrockModelRef;
import mosslib.core.render.BedrockRenderPipeline;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * 从 TARDIS 外观的 boti_portal 骨骼立方体中提取门洞矩形（世界坐标四角）。
 *
 * <p>★ 修复：新增三重合理性检查。原实现只查 width/height &lt; 0.1，坐标异常
 * （骨骼字段缺失 → 默认值 0、资源版本不一致 → 极端值）会一路传到
 * PortalCamera.mapThroughPortal，把相机位置映射到世界边界外 →
 * vanilla offsetToFullyIncludeCameraCube 活锁。检查点：
 * <ul>
 *   <li>单 cube 检查（warn 但不拒——多 cube 门洞外观合法，AABB 会包含空隙但
 *   不会致命）；</li>
 *   <li>世界边界检查（±3.1e7，26.x 世界 ±3e7 的保守上限）；</li>
 *   <li>尺寸上限（8 格，正常门洞 &lt; 3 格，超过此值一定是解析异常）。</li>
 * </ul>
 */
public final class PortalDoorHole {

    public static final String PORTAL_BONE = "boti_portal";

    /** 26.x 世界边界（±3e7）；留余量到 3.1e7。 */
    private static final double WORLD_BOUND = 3.1e7;
    /** Y 方向合法范围远小于水平：build height 通常 [-64, 320]，±1e4 是保守上限。 */
    private static final double Y_BOUND = 1.0e4;
    /** 门洞尺寸上限（格）：正常门洞 &lt; 3 格，8 是保守上限。 */
    private static final double MAX_HOLE_SIZE = 8.0;

    private PortalDoorHole() {}

    public record DoorHole(Vec3 tl, Vec3 tr, Vec3 br, Vec3 bl) {}

    /**
     * 从 boti_portal 骨骼提取门洞矩形。
     *
     * <p>★ 修复：不再用世界 AABB + facing 轴选 width。原实现假设「门宽沿 facing 的
     * 垂直世界轴」，但 boti_portal cube 有 90° Y 旋转，宽高方向被互换，取错轴会
     * 产出「窄高」门洞——形状合法、坐标合法、尺寸合法，逃过所有守卫，最终把
     * 退化视锥喂给 vanilla offsetToFullyIncludeCameraCube 死循环。
     *
     * <p>新实现把 cube 的 8 角点投影到<b>门平面坐标系</b>（right = facing.getClockWise，
     * up = (0,1,0)，facing = 门法向），取 u/v 的 min/max 作为宽高。无论 cube 绕 Y
     * 转多少度（90°、45°、任意角），投影后的 AABB 都是紧的、方向正确的。
     */
    public static DoorHole extract(BlockPos pos, Direction facing, TardisAsset.Bedrock asset) {
        if (asset == null) return null;
        BedrockModelRef ref = BedrockRenderPipeline.resolve(asset.geometry(), asset.texture());
        if (ref == null) return null;
        BedrockGeometryModel.Bone bone = ref.geometry().byName().get(PORTAL_BONE);
        if (bone == null || bone.cubes().isEmpty()) return null;

        if (bone.cubes().size() > 1) {
            StpConfig.warn("portal bone {} has {} cubes; merged AABB may include gaps",
                    PORTAL_BONE, bone.cubes().size());
        }

        float scale = asset.scale() / 16f;
        float rotDeg = Direction.NORTH.toYRot() - facing.toYRot();

        Matrix4f worldMat = new Matrix4f()
                .translate(pos.getX() + 0.5f, pos.getY(), pos.getZ() + 0.5f)
                .rotateY((float) Math.toRadians(rotDeg));
        Vector3f assetOffset = new Vector3f(
                asset.offset().x / 16f, asset.offset().y / 16f, asset.offset().z / 16f);

        // ★ 门平面坐标系：right 沿门宽，up 沿门高，facing 沿门法向
        Vec3 rightAxis = new Vec3(facing.getClockWise().getStepX(), 0, facing.getClockWise().getStepZ());
        Vec3 upAxis = new Vec3(0, 1, 0);
        Vec3 facingAxis = new Vec3(facing.getStepX(), facing.getStepY(), facing.getStepZ());

        double uMin = Double.MAX_VALUE, uMax = -Double.MAX_VALUE;
        double vMin = Double.MAX_VALUE, vMax = -Double.MAX_VALUE;
        double wSum = 0;
        int wCount = 0;

        for (BedrockGeometryModel.Cube c : bone.cubes()) {
            Vector3f min = c.origin();
            Vector3f size = c.size();

            Matrix4f cMat = new Matrix4f();
            Vector3f pivot = c.pivot();
            if (pivot != null) cMat.translate(pivot.x, pivot.y, pivot.z);
            if (c.rotation() != null) {
                cMat.rotateXYZ(
                        (float) Math.toRadians(c.rotation().x),
                        (float) Math.toRadians(c.rotation().y),
                        (float) Math.toRadians(c.rotation().z));
            }
            if (pivot != null) cMat.translate(-pivot.x, -pivot.y, -pivot.z);

            for (int i = 0; i < 8; i++) {
                Vector3f v = new Vector3f(
                        min.x + ((i & 1) == 0 ? 0 : size.x),
                        min.y + ((i & 2) == 0 ? 0 : size.y),
                        min.z + ((i & 4) == 0 ? 0 : size.z));
                cMat.transformPosition(v);
                v.mul(scale);
                v.add(assetOffset);
                worldMat.transformPosition(v);

                // ★ 投影到门平面三轴
                double u = v.x * rightAxis.x + v.y * rightAxis.y + v.z * rightAxis.z;
                double vv = v.x * upAxis.x + v.y * upAxis.y + v.z * upAxis.z;
                double w = v.x * facingAxis.x + v.y * facingAxis.y + v.z * facingAxis.z;

                uMin = Math.min(uMin, u);
                uMax = Math.max(uMax, u);
                vMin = Math.min(vMin, vv);
                vMax = Math.max(vMax, vv);
                wSum += w;
                wCount++;
            }
        }
        if (uMax < uMin || vMax < vMin || wCount == 0) return null;

        double width = uMax - uMin;
        double height = vMax - vMin;

        // 尺寸合理性（原有下限 + 上限）
        if (width < 0.1 || height < 0.1) return null;
        if (width > MAX_HOLE_SIZE || height > MAX_HOLE_SIZE) {
            StpConfig.warn("portal bone {} size out of range: {}x{} blocks", PORTAL_BONE, width, height);
            return null;
        }

        // ★ center = right*uC + up*vC + facing*wC，世界坐标
        double uC = (uMin + uMax) / 2.0;
        double vC = (vMin + vMax) / 2.0;
        double wC = wSum / wCount;
        Vec3 center = rightAxis.scale(uC)
                .add(upAxis.scale(vC))
                .add(facingAxis.scale(wC));

        // 沿法向偏移 0.02 避免与门平面 z-fighting
        center = center.add(facingAxis.scale(0.02));

        Vec3 halfW = rightAxis.scale(width / 2.0);
        Vec3 halfH = upAxis.scale(height / 2.0);

        // 世界边界检查（防御性，正常门洞绝不会触发）
        for (Vec3 corner : new Vec3[]{
                center.add(halfH).subtract(halfW),
                center.add(halfH).add(halfW),
                center.subtract(halfH).add(halfW),
                center.subtract(halfH).subtract(halfW)}) {
            if (Math.abs(corner.x) > WORLD_BOUND || Math.abs(corner.y) > Y_BOUND
                    || Math.abs(corner.z) > WORLD_BOUND) {
                StpConfig.warn("portal bone {} world coords out of bounds after projection", PORTAL_BONE);
                return null;
            }
        }

        return new DoorHole(
                center.add(halfH).subtract(halfW),        // tl
                center.add(halfH).add(halfW),             // tr
                center.subtract(halfH).add(halfW),        // br
                center.subtract(halfH).subtract(halfW)    // bl
        );
    }
}