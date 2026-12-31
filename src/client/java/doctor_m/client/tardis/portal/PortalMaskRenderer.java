package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import doctor_m.tardis.stp.StpConfig;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.util.Collection;

/**
 * 把当前所有门洞写进主渲染 pass 的深度遮罩。
 * 门洞集合低频变化，整个遮罩缓存成一个 VBO，仅在 holeRevision 变化时重传。
 */
public class PortalMaskRenderer {

    private static GpuBuffer buffer;
    private static long bufferRevision = Long.MIN_VALUE;
    private static int quadCount;

    // 常量 uniform 参数，避免每帧分配
    private static final Vector4f QUAD_COLOR = new Vector4f(1, 1, 1, 1);
    private static final Vector3f ZERO_LIGHT = new Vector3f(0, 0, 0);
    private static final Matrix4f IDENTITY = new Matrix4f();

    /** VBO usage 位：32 | 8 | 2 = vanilla 建 VBO 用的同一组（VERTEX | INDEX | UNIFORM） */
    private static final int VBO_USAGE = 32 | 8 | 2;

    public static void renderMask(RenderPass pass, CameraRenderState camera) {
        Collection<PortalDoorHole.DoorHole> holes = PortalViewManager.get().getActiveHoles();
        if (holes.isEmpty()) {
            closeBuffer();
            return;
        }
        long revision = PortalViewManager.get().holeRevision();
        // quadCount 兜底：若未来有过滤路径忘了 bump revision，强制重建防止 drawIndexed 越界
        if (buffer == null || revision != bufferRevision || quadCount != holes.size()) {
            closeBuffer();
            buffer = buildBuffer(holes);
            bufferRevision = revision;
            quadCount = holes.size();
        }
        if (buffer == null) return;
        pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.WATER_MASK));
        Matrix4f camMat = new Matrix4f(camera.viewRotationMatrix);
        camMat.translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);
        var transform = RenderSystem.getDynamicUniforms().writeTransform(camMat, QUAD_COLOR, ZERO_LIGHT, IDENTITY);
        pass.setUniform("DynamicTransforms", transform);
        pass.setVertexBuffer(0, buffer.slice());
        var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setIndexBuffer(autoIndices.getBuffer(quadCount * 4), autoIndices.type());
        pass.drawIndexed(quadCount * 6, 1, 0, 0, 0);
    }

    private static GpuBuffer buildBuffer(Collection<PortalDoorHole.DoorHole> holes) {
        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(256);
        try {
            BufferBuilder builder = new BufferBuilder(byteBuffer, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION);
            for (PortalDoorHole.DoorHole hole : holes) {
                putVertex(builder, hole.tl());
                putVertex(builder, hole.tr());
                putVertex(builder, hole.br());
                putVertex(builder, hole.bl());
            }
            MeshData meshData = builder.build();
            if (meshData == null) return null;
            try {
                GpuBuffer buf = RenderSystem.getDevice().createBuffer(
                        () -> "portal_mask_vbo", VBO_USAGE, meshData.vertexBuffer().remaining());
                try (var view = buf.map(false, true)) {
                    var src = meshData.vertexBuffer();
                    src.position(0);
                    view.data().put(src);
                }
                return buf;
            } finally {
                meshData.close();
            }
        } finally {
            byteBuffer.close();
        }
    }

    private static void closeBuffer() {
        if (buffer != null) {
            try {
                buffer.close();
            } catch (Exception e) {
                // 报错点：GPU 资源释放失败不该静默
                StpConfig.warn("portal mask VBO close failed", e);
            }
            buffer = null;
        }
        bufferRevision = Long.MIN_VALUE;
        quadCount = 0;
    }

    private static void putVertex(BufferBuilder builder, Vec3 pos) {
        builder.addVertex((float) pos.x, (float) pos.y, (float) pos.z);
    }
}