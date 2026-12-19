package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.api.textures.FilterMode;
import doctor_m.block.AbstractTardisDoorBlock;
import doctor_m.block.entity.TardisDoorBlockEntity;
import doctor_m.client.tardis.stp.StpClientState;
import doctor_m.tardis.stp.StpConfig;
import doctor_m.tardis.appearance.TardisAppearance;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.appearance.TardisAsset;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import java.util.*;

/**
 * TARDIS 门户渲染管理器：vanilla 渲染栈复用版。
 *
 * <p>离屏阶段不再自绘网格：每个对侧维度一套 {@link PortalDimRenderContext}
 * 对 prepared ClientLevel 跑原版「提取 → 状态 → 绘制」，输出进门户 FBO
 * （GameRendererMixin 把 mainRenderTarget 重定向到 {@link PortalTarget} 窗口内的目标）。
 * 主 pass（{@link #renderPortalQuad}）把 FBO 画面按门洞角点真实投影 UV 贴回门洞 quad。
 *
 * <p><b>多门契约</b>：每扇门按自己的对侧维度从预加载池取数
 * （{@code portalLevelFor(dim)}），查不到本轮不渲染，<b>绝不回退</b>到别的门的数据。
 *
 * <p><b>渲染表契约</b>：可见门<b>全部上屏</b>；{@link #MAX_ACTIVE_PER_FRAME} 只是
 * FBO 刷新槽位数（最近门钉扎一槽，其余按饥饿度分配）。没轮到刷新的门沿用上帧
 * FBO（冻结显示）——quadVp 与 FBO 内容自洽，只有有界的视差滞后。
 * 首见门 lastRenderMs=0 天然最饿 → 落地即渲。缓存无容量上限，
 * 回收信号只有时间（FBO 空闲销毁 / 条目闲置整条释放）。
 *
 * <p><b>闸门契约</b>：干旱期已渲染过的门走冻结显示，未渲染过的门不出图；
 * 簿记照常运行；超时强推帧只刷最近一扇门。
 *
 * <p><b>一致性约束</b>：mask（{@link #getActiveHoles}）与 quad 必须严格同源于
 * {@code activeThisFrame}——两边各自剔除会出现「洞打了但没画 quad」的黑洞门。
 */
public final class PortalViewManager {

    private static PortalViewManager INSTANCE;
    public static PortalViewManager get() {
        if (INSTANCE == null) INSTANCE = new PortalViewManager();
        return INSTANCE;
    }

    private record DoorKey(ResourceKey<Level> dimension, BlockPos pos) {}

    private static final class CacheEntry {
        ClientLevel sourceLevel;
        BlockPos anchor;
        Identifier appearanceId;
        Direction facing;
        PortalCamera.Framebuffer framebuffer;
        /** 当前门的门洞（当前维度，主 pass quad 用）。 */
        PortalDoorHole.DoorHole hole;
        /** 对面门的门洞（FBO 视锥用）——视锥必须钉在对侧坐标上，用本地门洞会完全错位。 */
        PortalDoorHole.DoorHole remoteHole;
        Direction remoteFacing;
        GpuBuffer quadBuffer;
        PortalDoorHole.DoorHole quadHole;
        float lastQuadAlpha = -1f;
        /** FBO 与 quad 采样接近 1:1 时用 NEAREST（避免亚像素重采样软化），否则 LINEAR。 */
        boolean quadSamplerNearest;
        /** 上帧 quad UV（8 floats）——跳过不变的数据覆写。 */
        float[] lastQuadUvs;
        /** FBO 视锥投影 × 虚拟相机视图（quad 贴回 UV 用）。冻结门沿用上帧值，与上帧 FBO 自洽。 */
        Matrix4f quadVp;
        /** 本帧淡入透明度快照（quad 与 mask 共用）。 */
        float fadeAlpha = 1.0f;
        /** 本帧是否上屏——mask 与 quad 的唯一事实来源，两边不得各自剔除。 */
        boolean activeThisFrame;
        /** 本帧 FBO 是否实际刷新。上屏但未刷新 = 冻结显示。 */
        boolean renderedThisFrame;
        /** 最近一次 FBO 刷新时刻——渲染表的饥饿时钟；0 = 从未渲染（首见最饿）。 */
        long lastRenderMs;
        /** 本门对侧维度。null = 服务端未同步，本轮不渲染。 */
        Identifier counterpartDim;
        /** 最近一次实际上屏时刻——空闲 FBO 销毁 + 闲置回收依据。 */
        long lastActiveMs;
    }

    /** FBO 空闲销毁阈值：连续这么久未上屏就释放显存，再用时重建。 */
    private static final long FBO_IDLE_MS = 2_000L;
    /** 每帧实际刷新几个门的 FBO。帧率吃紧第一步降这个数，别动调度结构。 */
    private static final int MAX_ACTIVE_PER_FRAME = 4;
    private static final long RENDER_CACHE_IDLE_MS = 60_000L;

    private final LinkedHashMap<DoorKey, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
    /** 上屏洞集合指纹——冻结门进出集合不经过门洞刷新，mask 靠它感知变化。 */
    private int lastDisplayedSig;
    private final Set<TardisDoorBlockEntity> activeDoors = new HashSet<>();
    private volatile boolean invalidateRequested;
    private long holeRevision;

    // ---- 每帧复用的 scratch（仅渲染线程访问）----
    private static final Vector3f SCRATCH_V3 = new Vector3f();
    private static final Vector4f SCRATCH_P4 = new Vector4f();
    private static final float[] SCRATCH_UV = new float[8];
    private static final Matrix4f SCRATCH_ROT_T = new Matrix4f();
    private static final Vector3f SCRATCH_N = new Vector3f();
    private static final Matrix4f SCRATCH_TRANSPOSE = new Matrix4f();
    private static final Matrix4f SCRATCH_CAM_MAT = new Matrix4f();
    private static final Vector4f QUAD_COLOR = new Vector4f(1, 1, 1, 1);
    private static final Vector3f ZERO_LIGHT = new Vector3f();
    private static final Matrix4f IDENTITY = new Matrix4f();
    private static final double[][] UV_CORNERS = {{-1, -1}, {1, -1}, {1, 1}, {-1, 1}};

    public long holeRevision() {
        return holeRevision;
    }

    public static final RenderPipeline PORTAL_PLANE = RenderPipeline.builder()
            .withLocation("pipeline/portal_plane")
            .withVertexShader("core/position_tex_color")
            .withFragmentShader("core/position_tex_color")
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withCull(false)
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
            .build();

    static {
        RenderPipelines.register(PORTAL_PLANE);
    }

    private PortalViewManager() {}

    public static void register() {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(
                new SimpleSynchronousResourceReloadListener() {
                    @Override
                    public Identifier getFabricId() {
                        return Identifier.fromNamespaceAndPath("doctor_m", "tardis_portal_meshes");
                    }
                    @Override
                    public void onResourceManagerReload(ResourceManager rm) {
                        PortalViewManager.get().requestInvalidate();
                    }
                });
    }

    public void trackActiveDoor(TardisDoorBlockEntity door) {
        if (door.getLevel() != null && door.getLevel() == Minecraft.getInstance().level) {
            activeDoors.add(door);
        }
    }

    public void renderOffscreenPass() {
        var mc = Minecraft.getInstance();
        if (mc.level == null) {
            // 断线/加载屏期间也要转池代际，否则飞行资源压着旧代不释放
            PortalDimRenderContext.endFrameAll();
            return;
        }

        if (invalidateRequested) {
            invalidateRequested = false;
            for (CacheEntry e : cache.values()) {
                e.hole = null;
                e.remoteHole = null;
                e.lastQuadUvs = null;
            }
            holeRevision++;
        }

        CommitGate.beginFrame();
        boolean heavyAllowed = CommitGate.allowHeavyWork() && !StpClientState.inHandoverGrace();
        boolean forcedSparse = CommitGate.forcedOpen();
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        long sweepNow = System.currentTimeMillis();

        for (CacheEntry e : cache.values()) {
            e.activeThisFrame = false;
            e.renderedThisFrame = false;
            if (e.framebuffer != null && sweepNow - e.lastActiveMs > FBO_IDLE_MS) {
                e.framebuffer.destroy();
                e.framebuffer = null;
            }
        }
        cache.entrySet().removeIf(entry -> {
            DoorKey key = entry.getKey();
            if (!mc.level.dimension().equals(key.dimension())) {
                return dispose(entry.getValue());
            }
            BlockEntity be = mc.level.getBlockEntity(key.pos());
            boolean gone = !(be instanceof TardisDoorBlockEntity door) || door.isRemoved() || !door.isOpen();
            if (gone) return dispose(entry.getValue());
            return sweepNow - entry.getValue().lastActiveMs > RENDER_CACHE_IDLE_MS && dispose(entry.getValue());
        });
        PortalDimRenderContext.retainOnlyLive();

        List<CacheEntry> candidates = new ArrayList<>(activeDoors.size());
        Map<Identifier, List<BlockPos>> priorityByDim = new HashMap<>();
        for (TardisDoorBlockEntity door : activeDoors) {
            if (door.isRemoved() || !door.isOpen()) continue;
            BlockPos counterpart = door.getCounterpartPos();
            Identifier counterpartDim = door.getCounterpartDim();
            if (counterpart == null || counterpartDim == null) continue;
            // 登记必须放在 portalLevelFor 判空之前：池里还没有这个维度时恰恰最需要优先级
            priorityByDim.computeIfAbsent(counterpartDim, k -> new ArrayList<>()).add(counterpart);
            ClientLevel prepared = StpClientState.portalLevelFor(counterpartDim);
            if (prepared == null) continue;
            StpClientState.keepAliveFor(counterpartDim);
            if (!(door.getBlockState().getBlock() instanceof AbstractTardisDoorBlock)) continue;
            Direction facing = door.getBlockState().getValue(AbstractTardisDoorBlock.FACING);
            Identifier appearanceId = door.getAppearance();
            Level doorLevel = door.getLevel();
            if (doorLevel == null) continue;
            DoorKey key = new DoorKey(doorLevel.dimension(), door.getBlockPos());
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                entry = new CacheEntry();
                entry.lastActiveMs = System.currentTimeMillis();
                cache.put(key, entry);
            }
            boolean inputChanged = entry.sourceLevel != prepared || !counterpart.equals(entry.anchor)
                    || entry.facing != facing || !Objects.equals(entry.appearanceId, appearanceId)
                    || !counterpartDim.equals(entry.counterpartDim);
            if (inputChanged || entry.hole == null || entry.remoteHole == null) {
                entry.sourceLevel = prepared;
                entry.anchor = counterpart;
                entry.facing = facing;
                entry.appearanceId = appearanceId;
                entry.counterpartDim = counterpartDim;
                TardisAppearance app = TardisAppearanceRegistry.get(appearanceId);
                entry.hole = PortalDoorHole.extract(door.getBlockPos(), facing, bedrockOf(app, door.isExterior()));
                entry.remoteFacing = door.getCounterpartFacing();
                entry.remoteHole = PortalDoorHole.extract(
                        counterpart, entry.remoteFacing, bedrockOf(app, !door.isExterior()));
                holeRevision++;
            }
            if (entry.hole == null || entry.remoteHole == null) continue;
            entry.fadeAlpha = Mth.clamp(door.getFadeAlpha(), 0.0f, 1.0f);
            candidates.add(entry);
        }
        StpClientState.setPriorityAnchors(priorityByDim);
        activeDoors.clear();

        Vec3 eyeEff = effectiveEyePos(camera);
        float[][] planes = screenPlanes(camera, eyeEff);
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        Matrix4f screenProj = new Matrix4f().perspective(
                (float) Math.toRadians(mc.options.fov().get().floatValue()),
                (float) winW / winH, 0.05f, 1000f);
        Matrix4f screenView = new Matrix4f(camera.viewRotationMatrix);
        screenView.translate(-(float) eyeEff.x, -(float) eyeEff.y, -(float) eyeEff.z);

        Map<CacheEntry, List<Vec3>> polys = new IdentityHashMap<>();
        for (Iterator<CacheEntry> it = candidates.iterator(); it.hasNext(); ) {
            CacheEntry entry = it.next();
            List<Vec3> poly = clipHoleToScreen(entry.hole, planes);
            if (poly.size() < 3) {
                it.remove();
                continue;
            }
            polys.put(entry, poly);
        }

        // 渲染表：最近门钉扎一槽，其余按饥饿度
        CacheEntry nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (CacheEntry e : candidates) {
            double cx = (e.hole.tl().x + e.hole.br().x) * 0.5 - camera.pos.x;
            double cy = (e.hole.tl().y + e.hole.br().y) * 0.5 - camera.pos.y;
            double cz = (e.hole.tl().z + e.hole.br().z) * 0.5 - camera.pos.z;
            double d = cx * cx + cy * cy + cz * cz;
            if (d < nearestDist) {
                nearestDist = d;
                nearest = e;
            }
        }
        Set<CacheEntry> toRender = Collections.newSetFromMap(new IdentityHashMap<>());
        if (nearest != null) toRender.add(nearest);
        List<CacheEntry> starving = new ArrayList<>(candidates);
        if (nearest != null) starving.remove(nearest);
        starving.sort(Comparator.comparingLong(e -> e.lastRenderMs));
        for (CacheEntry e : starving) {
            if (toRender.size() >= MAX_ACTIVE_PER_FRAME) break;
            toRender.add(e);
        }

        for (CacheEntry entry : candidates) {
            List<Vec3> poly = polys.get(entry);
            if (poly == null) continue;
            if (toRender.contains(entry) && heavyAllowed && (!forcedSparse || entry == nearest)) {
                if (entry.framebuffer == null) {
                    entry.framebuffer = new PortalCamera.Framebuffer();
                }
                int[] fbo = visibleFootprintPx(entry, poly, screenView, screenProj);
                entry.framebuffer.resize(fbo[0], fbo[1]);
                float ratioW = fbo[2] > 0 ? (float) entry.framebuffer.width() / fbo[2] : 1f;
                float ratioH = fbo[3] > 0 ? (float) entry.framebuffer.height() / fbo[3] : 1f;
                entry.quadSamplerNearest = ratioW <= 1.35f && ratioH <= 1.35f;
                if (doRenderToTarget(entry, camera, poly, eyeEff)) {
                    entry.renderedThisFrame = true;
                    entry.lastRenderMs = System.currentTimeMillis();
                }
            }
            if (entry.renderedThisFrame || (entry.framebuffer != null && entry.lastRenderMs > 0)) {
                entry.activeThisFrame = true;
                entry.lastActiveMs = sweepNow;
            }
        }

        // 上屏洞集合变化必须 bump holeRevision（mask 靠它重建 VBO）
        int displayedSig = 0;
        for (CacheEntry e : cache.values()) {
            if (e.activeThisFrame && e.hole != null && e.fadeAlpha >= 0.999f) {
                displayedSig = Objects.hash(displayedSig, e.hole);
            }
        }
        if (displayedSig != lastDisplayedSig) {
            lastDisplayedSig = displayedSig;
            holeRevision++;
        }

        PortalDimRenderContext.endFrameAll();
    }

    private static float[][] screenPlanes(CameraRenderState camera, Vec3 eyeEff) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        float t = (float) Math.tan(Math.toRadians(mc.options.fov().get().floatValue()) * 0.5f) * 1.1f;
        float ta = t * winW / winH;
        float[][] viewPlanes = {
                { 1, 0, -ta, 0 }, { -1, 0, -ta, 0 },
                { 0, 1, -t, 0 }, { 0, -1, -t, 0 },
                { 0, 0, -1, -0.05f } };
        Matrix4f rotT = SCRATCH_ROT_T.set(camera.viewRotationMatrix).transpose();
        Vector3f n = SCRATCH_N;
        float[][] out = new float[5][4];
        for (int i = 0; i < 5; i++) {
            float[] vp = viewPlanes[i];
            rotT.transformPosition(n.set(vp[0], vp[1], vp[2]));
            out[i][0] = n.x;
            out[i][1] = n.y;
            out[i][2] = n.z;
            out[i][3] = vp[3] - (n.x * (float) eyeEff.x + n.y * (float) eyeEff.y + n.z * (float) eyeEff.z);
        }
        return out;
    }

    private static float planeValue(float[] pl, Vec3 p) {
        return (float) (pl[0] * p.x + pl[1] * p.y + pl[2] * p.z) + pl[3];
    }

    private static List<Vec3> clipHoleToScreen(PortalDoorHole.DoorHole hole, float[][] planes) {
        List<Vec3> poly = new ArrayList<>(8);
        poly.add(hole.tl());
        poly.add(hole.tr());
        poly.add(hole.br());
        poly.add(hole.bl());
        for (float[] pl : planes) {
            if (poly.size() < 3) break;
            List<Vec3> out = new ArrayList<>(8);
            int s = poly.size();
            Vec3 a = poly.get(s - 1);
            float fa = planeValue(pl, a);
            for (int i = 0; i < s; i++) {
                Vec3 b = poly.get(i);
                float fb = planeValue(pl, b);
                if (fb >= 0f) {
                    if (fa < 0f) out.add(a.add(b.subtract(a).scale(fa / (fa - fb))));
                    out.add(b);
                } else if (fa >= 0f) {
                    out.add(a.add(b.subtract(a).scale(fa / (fa - fb))));
                }
                a = b;
                fa = fb;
            }
            poly = out;
        }
        return poly;
    }

    private static int[] visibleFootprintPx(CacheEntry entry, List<Vec3> poly, Matrix4f view, Matrix4f proj) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        Direction facing = entry.facing;
        double rax = facing.getClockWise().getStepX();
        double raz = facing.getClockWise().getStepZ();
        Vec3 center = entry.hole.tl().add(entry.hole.tr()).add(entry.hole.br()).add(entry.hole.bl()).scale(0.25);
        double uMin = Double.MAX_VALUE, uMax = -Double.MAX_VALUE;
        double vMin = Double.MAX_VALUE, vMax = -Double.MAX_VALUE;
        for (Vec3 p : poly) {
            Vec3 rel = p.subtract(center);
            double u = rel.x * rax + rel.z * raz;
            uMin = Math.min(uMin, u);
            uMax = Math.max(uMax, u);
            vMin = Math.min(vMin, rel.y);
            vMax = Math.max(vMax, rel.y);
        }
        float[] bb = {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        for (Vec3 p : poly) {
            projectInto(bb, p, view, proj, SCRATCH_V3, SCRATCH_P4);
        }
        // R 四角可能落到 near 后（包围盒松弛）：projectInto 内部会把 near 后的点
        // 沿视线拉到近平面再投影，保证 FBO 不偏小（贴脸斜视时门内边缘不出黑洞）
        double w = uMax - uMin, h = vMax - vMin;
        double uC = (uMin + uMax) * 0.5, vC = (vMin + vMax) * 0.5;
        for (double[] uv : UV_CORNERS) {
            double u = uC + uv[0] * w * 0.5;
            double v = vC + uv[1] * h * 0.5;
            projectInto(bb, center.add(rax * u, v, raz * u), view, proj, SCRATCH_V3, SCRATCH_P4);
        }
        int needW = Math.round((bb[2] - bb[0]) * 0.5f * winW);
        int needH = Math.round((bb[3] - bb[1]) * 0.5f * winH);
        return new int[]{
                Math.max(1, Math.min(winW, needW)),
                Math.max(1, Math.min(winH, needH)),
                needW, needH};
    }

    private static void projectInto(float[] bb, Vec3 p, Matrix4f view, Matrix4f proj, Vector3f v3, Vector4f p4) {
        view.transformPosition(v3.set((float) p.x, (float) p.y, (float) p.z));
        // near 后的点不丢弃，视图空间沿 -Z 缩放到 near 平面再投影——丢弃会丢角、FBO 偏小
        if (-v3.z <= 0.05f) {
            if (-v3.z <= 1.0e-6f) return; // 在相机平面上或之后：方向无效
            v3.mul(0.05f / -v3.z);
        }
        p4.set(v3.x, v3.y, v3.z, 1f);
        proj.transform(p4);
        if (p4.w <= 0f) return;
        float nx = p4.x / p4.w, ny = p4.y / p4.w;
        bb[0] = Math.min(bb[0], nx);
        bb[2] = Math.max(bb[2], nx);
        bb[1] = Math.min(bb[1], ny);
        bb[3] = Math.max(bb[3], ny);
    }

    private static TardisAsset.Bedrock bedrockOf(TardisAppearance app, boolean exteriorSide) {
        if (app == null) return null;
        TardisAsset a = exteriorSide ? app.exterior() : app.interior();
        return a instanceof TardisAsset.Bedrock b ? b : null;
    }

    private boolean dispose(CacheEntry entry) {
        closeQuietly(entry.quadBuffer);
        entry.quadBuffer = null;
        entry.lastQuadUvs = null;
        entry.quadVp = null;
        if (entry.framebuffer != null) {
            entry.framebuffer.destroy();
            entry.framebuffer = null;
        }
        holeRevision++;
        return true;
    }

    private static void closeQuietly(GpuBuffer buffer) {
        if (buffer == null) return;
        try {
            buffer.close();
        } catch (Exception e) {
            // 报错点：GPU 资源释放失败不该静默
            StpConfig.warn("portal quad VBO close failed", e);
        }
    }

    public void requestInvalidate() {
        invalidateRequested = true;
    }

    private boolean doRenderToTarget(CacheEntry entry, CameraRenderState camera, List<Vec3> localPoly, Vec3 eyeEff) {
        PortalCamera portalCam = new PortalCamera(
                entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, eyeEff);
        List<Vec3> remotePoly = new ArrayList<>(localPoly.size());
        for (Vec3 p : localPoly) {
            remotePoly.add(PortalCamera.mapThroughPortal(
                    entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, p));
        }
        PortalCamera.Frustum frustum = new PortalCamera.Frustum(portalCam, remotePoly, entry.remoteHole, camera.depthFar);
        if (!frustum.valid) return false;
        PortalDimRenderContext ctx = PortalDimRenderContext.obtain(entry.sourceLevel);
        if (ctx == null) return false;
        if (!ctx.render(portalCam, frustum, entry.framebuffer.getTarget(),
                entry.framebuffer.width(), entry.framebuffer.height(), camera)) {
            return false;
        }
        entry.quadVp = new Matrix4f(frustum.projectionMatrix).mul(portalCam.viewMatrix);
        return true;
    }

    private static Vec3 effectiveEyePos(CameraRenderState camera) {
        var opts = Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState;
        float tX = 0.0F, tY = 0.0F;
        if (opts.bobView && camera.entityRenderState.isPlayer) {
            float walkDist = camera.entityRenderState.backwardsInterpolatedWalkDistance;
            float bob = camera.entityRenderState.bob;
            tX = Mth.sin(walkDist * (float) Math.PI) * bob * 0.5F;
            tY = -Math.abs(Mth.cos(walkDist * (float) Math.PI)) * bob;
        }
        if (tX == 0.0F && tY == 0.0F) {
            return camera.pos;
        }
        Vector3f worldBob = camera.viewRotationMatrix
                .transpose(SCRATCH_TRANSPOSE)
                .transformPosition(new Vector3f(tX, tY, 0.0F));
        return new Vec3(camera.pos.x - worldBob.x, camera.pos.y - worldBob.y, camera.pos.z - worldBob.z);
    }

    public void renderPortalQuad(RenderPass pass) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        var projection = RenderSystem.getProjectionMatrixBuffer();
        if (projection != null) pass.setUniform("Projection", projection);
        Matrix4f camMat = SCRATCH_CAM_MAT.set(camera.viewRotationMatrix);
        camMat.translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);
        var transform = RenderSystem.getDynamicUniforms().writeTransform(camMat, QUAD_COLOR, ZERO_LIGHT, IDENTITY);
        pass.setUniform("DynamicTransforms", transform);
        var pipeline = RenderSystem.getCompiledPipeline(PORTAL_PLANE);
        pass.setPipeline(pipeline);

        for (CacheEntry entry : cache.values()) {
            if (!entry.activeThisFrame) continue;
            if (entry.framebuffer == null || entry.hole == null || entry.quadVp == null) continue;

            computeQuadUvs(entry, SCRATCH_UV);
            float alpha = quadAlphaOf(entry);
            if (entry.quadBuffer == null || entry.quadHole != entry.hole
                    || alpha != entry.lastQuadAlpha || uvsChanged(SCRATCH_UV, entry.lastQuadUvs)) {
                ByteBufferBuilder bb = new ByteBufferBuilder(256);
                try {
                    BufferBuilder builder = new BufferBuilder(bb, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                    int color = ARGB.color((int) (entry.fadeAlpha * 255.0f), 255, 255, 255);
                    // UV 槽位 ↔ 角点对应关系与 remoteCorners 的 180° 旋转约定一致，勿改顺序
                    putQuadVertex(builder, entry.hole.tl(), SCRATCH_UV[0], SCRATCH_UV[1], color);
                    putQuadVertex(builder, entry.hole.bl(), SCRATCH_UV[6], SCRATCH_UV[7], color);
                    putQuadVertex(builder, entry.hole.br(), SCRATCH_UV[4], SCRATCH_UV[5], color);
                    putQuadVertex(builder, entry.hole.tr(), SCRATCH_UV[2], SCRATCH_UV[3], color);
                    MeshData meshData = builder.build();
                    if (meshData != null) {
                        try {
                            var src = meshData.vertexBuffer();
                            src.position(0);
                            if (entry.quadBuffer == null) {
                                entry.quadBuffer = RenderSystem.getDevice().createBuffer(
                                        () -> "portal_quad_vbo", 32 | 8 | 2, src.remaining());
                            }
                            try (var view = entry.quadBuffer.map(false, true)) {
                                view.data().put(src);
                            }
                        } finally {
                            meshData.close();
                        }
                    }
                } finally {
                    bb.close();
                }
                entry.quadHole = entry.hole;
                entry.lastQuadAlpha = alpha;
                entry.lastQuadUvs = SCRATCH_UV.clone();
            }
            if (entry.quadBuffer == null) continue;
            var target = entry.framebuffer.getTarget();
            var sampler = RenderSystem.getSamplerCache().getClampToEdge(
                    entry.quadSamplerNearest ? FilterMode.NEAREST : FilterMode.LINEAR);
            pass.setUniform("Sampler0", target.getColorTextureView(), sampler);
            pass.setVertexBuffer(0, entry.quadBuffer.slice());
            var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            pass.setIndexBuffer(autoIndices.getBuffer(4), autoIndices.type());
            pass.drawIndexed(6, 1, 0, 0, 0);
        }
    }

    /** 把对侧门洞四角经 quadVp 变换到 UV，写入 8-float scratch（[i*2]=u, [i*2+1]=v） */
    private static void computeQuadUvs(CacheEntry entry, float[] uv) {
        Matrix4f vp = entry.quadVp;
        Vec3[] remoteCorners = {
                entry.remoteHole.tr(), entry.remoteHole.tl(),
                entry.remoteHole.bl(), entry.remoteHole.br() };
        for (int i = 0; i < 4; i++) {
            Vec3 c = remoteCorners[i];
            SCRATCH_V3.set((float) c.x, (float) c.y, (float) c.z);
            vp.transformProject(SCRATCH_V3);
            uv[i * 2] = SCRATCH_V3.x * 0.5f + 0.5f;
            uv[i * 2 + 1] = SCRATCH_V3.y * 0.5f + 0.5f;
        }
    }

    /** epsilon 比较：静止视角下浮点尾部噪声不触发 quad VBO 重建（Vulkan 上 map 可能引发同步） */
    private static boolean uvsChanged(float[] uv, float[] last) {
        if (last == null) return true;
        for (int k = 0; k < 8; k++) {
            if (Math.abs(uv[k] - last[k]) > 1e-5f) return true;
        }
        return false;
    }

    private static float quadAlphaOf(CacheEntry entry) {
        return entry.fadeAlpha;
    }

    private static void putQuadVertex(BufferBuilder builder, Vec3 worldPos, float u, float v, int color) {
        builder.addVertex((float) worldPos.x, (float) worldPos.y, (float) worldPos.z)
                .setUv(u, v)
                .setColor(color);
    }

    public Collection<PortalDoorHole.DoorHole> getActiveHoles() {
        List<PortalDoorHole.DoorHole> holes = new ArrayList<>(cache.size());
        for (CacheEntry entry : cache.values()) {
            if (entry.activeThisFrame && entry.hole != null && entry.fadeAlpha >= 0.999f) {
                holes.add(entry.hole);
            }
        }
        return holes;
    }
}