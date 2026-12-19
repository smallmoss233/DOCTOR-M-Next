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
 * cube 的 8 角点投影到门平面坐标系（right = facing.getClockWise，up = (0,1,0)，
 * facing = 门法向）取 u/v 的 min/max 作为宽高——无论 cube 绕 Y 转多少度，
 * 投影 AABB 都是紧的、方向正确的。
 */
public final class PortalDoorHole {

    public static final String PORTAL_BONE = "boti_portal";

    private static final double WORLD_BOUND = 3.1e7; // 26.x 世界边界（±3e7）留余量
    private static final double Y_BOUND = 1.0e4;     // build height 的保守上限
    private static final double MAX_HOLE_SIZE = 8.0;  // 正常门洞 < 3 格，超过一定是解析异常

    private PortalDoorHole() {}

    public record DoorHole(Vec3 tl, Vec3 tr, Vec3 br, Vec3 bl) {}

    public static DoorHole extract(BlockPos pos, Direction facing, TardisAsset.Bedrock asset) {
        if (asset == null) return null;
        BedrockModelRef ref = BedrockRenderPipeline.resolve(asset.geometry(), asset.texture());
        if (ref == null) return null;
        BedrockGeometryModel.Bone bone = ref.geometry().byName().get(PORTAL_BONE);
        if (bone == null || bone.cubes().isEmpty()) return null;

        float scale = asset.scale() / 16f;
        float rotDeg = Direction.NORTH.toYRot() - facing.toYRot();
        Matrix4f worldMat = new Matrix4f()
                .translate(pos.getX() + 0.5f, pos.getY(), pos.getZ() + 0.5f)
                .rotateY((float) Math.toRadians(rotDeg));
        Vector3f assetOffset = new Vector3f(
                asset.offset().x / 16f, asset.offset().y / 16f, asset.offset().z / 16f);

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
        if (width < 0.1 || height < 0.1) return null;
        if (width > MAX_HOLE_SIZE || height > MAX_HOLE_SIZE) {
            StpConfig.warn("portal bone {} size out of range: {}x{} blocks", PORTAL_BONE, width, height);
            return null;
        }

        double uC = (uMin + uMax) / 2.0;
        double vC = (vMin + vMax) / 2.0;
        double wC = wSum / wCount;
        Vec3 center = rightAxis.scale(uC)
                .add(upAxis.scale(vC))
                .add(facingAxis.scale(wC))
                .add(facingAxis.scale(0.02)); // 沿法向偏移避免与门平面 z-fighting
        Vec3 halfW = rightAxis.scale(width / 2.0);
        Vec3 halfH = upAxis.scale(height / 2.0);

        for (Vec3 corner : new Vec3[]{
                center.add(halfH).subtract(halfW), center.add(halfH).add(halfW),
                center.subtract(halfH).add(halfW), center.subtract(halfH).subtract(halfW)}) {
            if (Math.abs(corner.x) > WORLD_BOUND || Math.abs(corner.y) > Y_BOUND || Math.abs(corner.z) > WORLD_BOUND) {
                StpConfig.warn("portal bone {} world coords out of bounds after projection", PORTAL_BONE);
                return null;
            }
        }

        return new DoorHole(
                center.add(halfH).subtract(halfW),
                center.add(halfH).add(halfW),
                center.subtract(halfH).add(halfW),
                center.subtract(halfH).subtract(halfW));
    }
}