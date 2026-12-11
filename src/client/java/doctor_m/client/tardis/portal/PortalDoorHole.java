package doctor_m.client.tardis.portal;

import doctor_m.tardis.appearance.TardisAsset;
import mosslib.core.bedrock.BedrockGeometryModel;
import mosslib.core.bedrock.BedrockModelRef;
import mosslib.core.render.BedrockRenderPipeline;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** 从 TARDIS 外观的 boti_portal 骨骼立方体中提取门洞矩形（世界坐标四角）。 */
public final class PortalDoorHole {

    public static final String PORTAL_BONE = "boti_portal";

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

        double minWX = Double.MAX_VALUE, minWY = Double.MAX_VALUE, minWZ = Double.MAX_VALUE;
        double maxWX = -Double.MAX_VALUE, maxWY = -Double.MAX_VALUE, maxWZ = -Double.MAX_VALUE;

        // 循环不变量提前：世界矩阵只依赖门位姿，asset 偏移是常量
        Matrix4f worldMat = new Matrix4f()
                .translate(pos.getX() + 0.5f, pos.getY(), pos.getZ() + 0.5f)
                .rotateY((float) Math.toRadians(rotDeg));
        Vector3f assetOffset = new Vector3f(
                asset.offset().x / 16f, asset.offset().y / 16f, asset.offset().z / 16f);

        for (BedrockGeometryModel.Cube c : bone.cubes()) {
            Vector3f min = c.origin();
            Vector3f size = c.size();

            // cube 变换矩阵只依赖 cube 自身，8 个角点共用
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

                minWX = Math.min(minWX, v.x);
                maxWX = Math.max(maxWX, v.x);
                minWY = Math.min(minWY, v.y);
                maxWY = Math.max(maxWY, v.y);
                minWZ = Math.min(minWZ, v.z);
                maxWZ = Math.max(maxWZ, v.z);
            }
        }
        if (maxWX < minWX) return null;

        Vec3 center = new Vec3((minWX + maxWX) / 2.0, (minWY + maxWY) / 2.0, (minWZ + maxWZ) / 2.0);

        double width, height = maxWY - minWY;
        if (facing.getAxis() == Direction.Axis.Z) {
            width = maxWX - minWX;
        } else {
            width = maxWZ - minWZ;
        }
        if (width < 0.1 || height < 0.1) return null;

        Vec3 n = new Vec3(facing.getStepX(), facing.getStepY(), facing.getStepZ());
        center = center.add(n.scale(0.02));

        Vec3 right = new Vec3(
                facing.getClockWise().getStepX(),
                0,
                facing.getClockWise().getStepZ());
        Vec3 up = new Vec3(0, 1, 0);
        Vec3 halfW = right.scale(width / 2.0);
        Vec3 halfH = up.scale(height / 2.0);

        return new DoorHole(
                center.add(halfH).subtract(halfW),        // tl
                center.add(halfH).add(halfW),             // tr
                center.subtract(halfH).add(halfW),        // br
                center.subtract(halfH).subtract(halfW)    // bl
        );
    }
}