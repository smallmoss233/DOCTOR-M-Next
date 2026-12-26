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
import doctor_m.client.mixin.accessor.FeatureRenderDispatcherAccessor;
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
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.util.*;

/**
 * TARDIS 门户渲染管理器：vanilla 渲染栈复用版。
 *
 * <p>离屏阶段不自绘网格：每个对侧维度一套 {@link PortalDimRenderContext}，对 prepared ClientLevel
 * 跑原版「提取 → 状态 → 绘制」，输出进门户 FBO；主 pass（{@link #renderPortalQuad}）把 FBO 画面
 * 按门洞角点真实投影出的 UV 贴回门洞 quad。
 *
 * <p>契约：
 * <ul>
 * <li><b>多门</b>：每扇门按自己的对侧维度从预加载池取数（{@code portalLevelFor(dim)}），
 * 查不到本轮不渲染，<b>绝不回退</b>到别的门的数据。</li>
 * <li><b>渲染表</b>：可见门<b>全部上屏</b>；{@link #MAX_ACTIVE_PER_FRAME} 只是 FBO 刷新槽位数
 * （最近门钉扎一槽，其余按饥饿度分配，首见门最饿 → 落地即渲）。没轮到刷新的门沿用上帧 FBO
 * （冻结显示），quadVp 与 FBO 内容自洽。缓存无容量上限，回收信号只有时间
 * （FBO 空闲销毁 / 条目闲置整条释放）。</li>
 * <li><b>闸门</b>：干旱期已渲染过的门走冻结显示，未渲染过的门不出图；簿记照常运行；
 * 超时强推帧只刷最近一扇门。</li>
 * <li><b>一致性</b>：mask（{@link #getActiveHoles}）与 quad 必须严格同源于
 * {@code activeThisFrame}——两边各自剔除会出现「洞打了但没画 quad」的黑洞门。</li>
 * <li><b>摇晃补偿</b>：vanilla 把 bobView（视图空间平移 {@code t_bob}）折进投影矩阵后上传，
 * quad 沿用同一份投影 + viewRotationMatrix，与地形同源、随门框一起 bob。虚拟相机<b>不复刻 bob 公式</b>，
 * 眼位 = {@code camera.pos − 世界位移}，位移由 {@link #effectiveEyePos} 按可靠性分级提取，
 * 任一源给出 null / 超幅都<b>贯通到下一源</b>；<b>零位移是合法状态</b>，不得当作源失效。
 * 快照滞后一帧，由一帧预测消去；拐点帧的呈现残差由主 pass 眼位差重投影
 * （{@link #reprojectionSampleVp}）兜——预测修照片，重投影修看照片的方式。
 * 门内画面运动 = 逐点重投影几何真值，不含任何阻尼/钳制/稳定化。</li>
 * <li><b>日志</b>：无错误时零输出。所有 warn 都按固定键去重、只报第一次，换世界时重置。</li>
 * </ul>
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
        /** 本地门是否为外观侧——门洞 bedrock 依赖它，翻转必须触发重建。 */
        boolean exterior;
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
        /** 拍照帧的本地等效眼位（doRenderToTarget 时的 camEye）——主 pass 眼位差重投影的基准。 */
        Vector3f vpEye;
        /** 本帧淡入透明度快照（quad 与 mask 共用）。 */
        float fadeAlpha = 1.0f;
        /** 本帧是否上屏——mask 与 quad 的唯一事实来源，两边不得各自剔除。 */
        boolean activeThisFrame;
        /** 本帧 FBO 是否实际刷新。上屏但未刷新 = 冻结显示。 */
        boolean renderedThisFrame;
        /** 最近一次 FBO 刷新时刻——渲染表的饥饿时钟；0 = 从未渲染（首见最饿）。 */
        long lastRenderMs;
        /** 本门对侧维度。 */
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

    /**
     * vanilla 画地形/门框用的视角 pose（R · 受伤倾斜 · T(视角摇晃)），不含相机平移
     * （vanilla 是按对象减相机坐标的）。bob 源 2，见 {@link #mainPoseWorldDisp}。仅渲染线程访问。
     */
    private static final Matrix4f MAIN_POSE = new Matrix4f();
    /** 是否抓到过 pose。false = 注入点没跑，bob 补偿落到下一源。 */
    private static boolean poseCaptured;

    /**
     * GameRendererMixin 每帧截获的、vanilla 实际上传的 CPU 侧投影矩阵快照
     * （bobHurt + bobView 已合成完毕）。布局 = {@code {M[0][0], M[1][1], M[0][3], M[1][3], M[3][3]}}，
     * 全部按数学意义取值，与 JOML 字段命名约定无关。bob 投影源（源 0/1）。
     */
    private static final float[] MAIN_PROJ_SNAP = new float[5];
    private static boolean projectionCaptured;
    /** 投影快照历史 B（上一次采集）——与 {@link #MAIN_PROJ_SNAP}（A）构成一帧预测窗口。 */
    private static final float[] MAIN_PROJ_SNAP_PREV = new float[5];
    /** 历史有效深度：0 = 无采集，1 = 仅 A，2 = A+B（配合帧戳判定相邻帧）。 */
    private static int snapHistoryDepth;
    private static long projSnapStamp = -1L, projSnapPrevStamp = -1L;

    /** MAIN_POSE 平移列历史：A = 最近一次采集，B = 上一次（源 2 的一帧预测用）。 */
    private static final Vector3f POSE_TAU_A = new Vector3f();
    private static final Vector3f POSE_TAU_B = new Vector3f();
    private static int poseHistoryDepth;
    private static long poseTauStamp = -1L, poseTauPrevStamp = -1L;

    /** 帧序号：renderOffscreenPass 每帧自增；采集按此戳判定样本是否相邻帧，同帧多次采集不参与预测。 */
    private static long frameStamp;
    /** 离屏渲染进行中——屏蔽 captureMainPose / captureMainProjection，避免门户相机 pose/投影污染历史。 */
    private static boolean renderingOffscreen;

    /** warn 去重键集合（每条 warn 只报第一次；键含维度名，换世界时清空）。仅渲染线程访问。 */
    private static final Set<String> WARNED = new HashSet<>();

    private static void warnOnce(String key) {
        if (WARNED.add(key)) {
            StpConfig.warn(key);
        }
    }

    // ---- 主 pass 眼位差重投影 ----
    /**
     * 眼位差修正的渐出区间：Δ ≤ START 全额修正，START~END 线性渐出，> END 不修。
     * 渐出而不是硬阈值——Δ 在阈值附近徘徊时修正的开关跳变本身是新抖动源。
     * 大 Δ（冻结帧 camPos 滞后 0.4+ 格）时平移只是把错位从中深搬到贴门，不如保持冻结既有行为。
     */
    private static final double REPROJ_FALLOFF_START = 0.2;
    private static final double REPROJ_FALLOFF_END = 0.4;

    // ---- 每帧复用的 scratch（仅渲染线程访问）----
    private static final Vector3f SCRATCH_V3 = new Vector3f();
    private static final Vector4f SCRATCH_P4 = new Vector4f();
    private static final float[] SCRATCH_UV = new float[8];
    private static final Matrix4f SCRATCH_ROT_T = new Matrix4f();
    private static final Matrix3f SCRATCH_ROT3 = new Matrix3f();
    private static final Vector3f SCRATCH_N = new Vector3f();
    private static final Matrix4f SCRATCH_CAM_MAT = new Matrix4f();
    private static final Vector3f SCRATCH_EYE = new Vector3f();
    private static final Matrix4f SCRATCH_SAMPLE_VP = new Matrix4f();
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

    /**
     * Mixin 调：传入 vanilla 给的 PoseStack 的 last().pose()，每帧开头写一次
     * （离屏 pass 在 GameRenderer.render HEAD 跑，读到的是上一帧那份）。
     *
     * <p>历史轮转供预测：τ_A → τ_B，新平移列 → τ_A。<b>只有帧戳前进时才轮转</b>——
     * 同帧重复采集不得把 A/B 变成同一帧的两份快照（A−B≈0，预测失效），也不得覆盖成错位样本。
     *
     * <p><b>离屏渲染期间直接丢弃</b>：门户相机 pose 的 τ 模长达千级，会把历史污染到每次都被 usableBob 拒绝。
     */
    public static void captureMainPose(Matrix4fc pose) {
        if (pose == null) return;
        if (renderingOffscreen) {
            warnOnce("portal bob: pose capture skipped during offscreen render");
            return;
        }
        boolean newFrame = poseTauStamp != frameStamp;
        if (poseHistoryDepth >= 1 && newFrame) {
            POSE_TAU_B.set(POSE_TAU_A);
            poseTauPrevStamp = poseTauStamp;
        }
        MAIN_POSE.set(pose);
        MAIN_POSE.getTranslation(POSE_TAU_A);
        if (newFrame) poseTauStamp = frameStamp;
        poseHistoryDepth = Math.min(poseHistoryDepth + 1, 2);
        poseCaptured = true;
    }

    /**
     * GameRendererMixin 调：在 {@code GameRenderer.renderLevel()} 的 {@code setProjectionMatrix} 之前
     * 抓走 CPU 侧投影矩阵（P_base · bobHurt · bobView 已合成完毕，尚未被屏幕空间特效修改），
     * 与 quad 实际上传的是同一份。帧戳规则同 {@link #captureMainPose}。
     *
     * <p><b>离屏渲染期间直接丢弃</b>：门户 FBO 的投影是视锥投影，不是主投影，抓到会反解出垃圾。
     */
    public static void captureMainProjection(Matrix4fc projection) {
        if (projection == null) return;
        if (renderingOffscreen) {
            warnOnce("portal bob: projection capture skipped during offscreen render");
            return;
        }
        float[] snap = snapshotFromMatrix(projection);
        if (snap == null) return;
        boolean newFrame = projSnapStamp != frameStamp;
        if (snapHistoryDepth >= 1 && newFrame) {
            System.arraycopy(MAIN_PROJ_SNAP, 0, MAIN_PROJ_SNAP_PREV, 0, 5);
            projSnapPrevStamp = projSnapStamp;
        }
        System.arraycopy(snap, 0, MAIN_PROJ_SNAP, 0, 5);
        if (newFrame) projSnapStamp = frameStamp;
        snapHistoryDepth = Math.min(snapHistoryDepth + 1, 2);
        projectionCaptured = true;
    }

    /** {@code transform((0,0,0,1))} = 矩阵第 4 列（数学意义明确），m00()/m11() 是对角元——都与 JOML 字段命名约定无关。 */
    private static float[] snapshotFromMatrix(Matrix4fc p) {
        if (p == null) return null;
        Vector4f c3 = p.transform(new Vector4f(0f, 0f, 0f, 1f)); // = 第 4 列 (M[0][3], M[1][3], M[2][3], M[3][3])
        return new float[]{p.m00(), p.m11(), c3.x, c3.y, c3.w};
    }

    public void trackActiveDoor(TardisDoorBlockEntity door) {
        if (door.getLevel() != null && door.getLevel() == Minecraft.getInstance().level) {
            activeDoors.add(door);
        }
    }

    public void renderOffscreenPass() {
        frameStamp++;
        var mc = Minecraft.getInstance();
        if (mc.level == null) {
            // 断线/加载屏期间也要转池代际，否则飞行资源压着旧代不释放。
            // 同时清空门引用、快照与去重键：否则重连首帧会拿上一个世界的 pose/投影去算补偿，
            // 且新世界的同类问题不再上报。
            activeDoors.clear();
            WARNED.clear();
            poseCaptured = false;
            projectionCaptured = false;
            poseHistoryDepth = 0;
            snapHistoryDepth = 0;
            poseTauStamp = -1L;
            poseTauPrevStamp = -1L;
            projSnapStamp = -1L;
            projSnapPrevStamp = -1L;
            PortalDimRenderContext.endFrameAll();
            return;
        }
        try {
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
                CacheEntry ce = entry.getValue();
                if (!mc.level.dimension().equals(key.dimension())) {
                    return dispose(ce);
                }
                BlockEntity be = mc.level.getBlockEntity(key.pos());
                boolean gone = !(be instanceof TardisDoorBlockEntity door) || door.isRemoved() || !door.isOpen();
                if (gone) return dispose(ce);
                if (ce.sourceLevel != null && !StpClientState.isPoolLevel(ce.sourceLevel)) {
                    return dispose(ce);
                }
                return sweepNow - ce.lastActiveMs > RENDER_CACHE_IDLE_MS && dispose(ce);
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
                // 对侧门转向 / 本地 exterior 翻转都必须触发重建：
                // 前者决定视锥朝向与 remoteCorners 的 UV 映射，后者决定两侧门洞的 bedrock。
                Direction remoteFacing = door.getCounterpartFacing();
                boolean exterior = door.isExterior();
                Level doorLevel = door.getLevel();
                if (doorLevel == null) continue;
                DoorKey key = new DoorKey(doorLevel.dimension(), door.getBlockPos());
                CacheEntry entry = cache.get(key);
                if (entry == null) {
                    entry = new CacheEntry();
                    entry.lastActiveMs = System.currentTimeMillis();
                    cache.put(key, entry);
                }
                boolean inputChanged = entry.sourceLevel != prepared || !counterpart.equals(entry.anchor) || entry.facing != facing || entry.remoteFacing != remoteFacing || entry.exterior != exterior || !Objects.equals(entry.appearanceId, appearanceId) || !counterpartDim.equals(entry.counterpartDim);
                if (inputChanged || entry.hole == null || entry.remoteHole == null) {
                    entry.sourceLevel = prepared;
                    entry.anchor = counterpart;
                    entry.facing = facing;
                    entry.remoteFacing = remoteFacing;
                    entry.exterior = exterior;
                    entry.appearanceId = appearanceId;
                    entry.counterpartDim = counterpartDim;
                    TardisAppearance app = TardisAppearanceRegistry.get(appearanceId);
                    entry.hole = PortalDoorHole.extract(door.getBlockPos(), facing, bedrockOf(app, exterior));
                    entry.remoteHole = PortalDoorHole.extract(counterpart, remoteFacing, bedrockOf(app, !exterior));
                    holeRevision++;
                }
                if (entry.hole == null || entry.remoteHole == null) continue;
                entry.fadeAlpha = Mth.clamp(door.getFadeAlpha(), 0.0f, 1.0f);
                candidates.add(entry);
            }
            StpClientState.setPriorityAnchors(priorityByDim);
            activeDoors.clear();
            // 补偿必须先于任何离屏 ctx.render 确定
            Vec3 eyeEff = effectiveEyePos(camera);
            float[][] planes = screenPlanes(camera, eyeEff);
            int winW = Math.max(1, mc.getWindow().getWidth());
            int winH = Math.max(1, mc.getWindow().getHeight());
            Matrix4f screenProj = new Matrix4f().perspective(
                    (float) Math.toRadians(mc.options.fov().get().floatValue()),
                    (float) winW / winH,
                    0.05f,
                    1000f);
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
                if (toRender.contains(entry) && (heavyAllowed || entry == nearest) && (!forcedSparse || entry == nearest)) {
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
        } finally {
            // 无论正常返回还是中途抛异常，代际必须翻页，否则 ctx 跨帧状态泄漏
            PortalDimRenderContext.endFrameAll();
        }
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
                { 0, 0, -1, -0.05f }
        };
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
        return new int[]{ Math.max(1, Math.min(winW, needW)), Math.max(1, Math.min(winH, needH)), needW, needH };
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
        entry.vpEye = null;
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
            warnOnce("portal: quad VBO close failed");
        }
    }

    public void requestInvalidate() {
        invalidateRequested = true;
    }

    private boolean doRenderToTarget(CacheEntry entry, CameraRenderState camera, List<Vec3> localPoly, Vec3 eyeEff) {
        if (entry.sourceLevel == null || !StpClientState.isPoolLevel(entry.sourceLevel)) {
            if (entry.framebuffer != null) {
                entry.framebuffer.destroy();
                entry.framebuffer = null;
            }
            return false;
        }
        if (entry.framebuffer == null || entry.framebuffer.width() <= 0 || entry.framebuffer.height() <= 0) {
            return false;
        }
        try {
            // 虚拟相机用补偿后的 eyeEff，离屏期间临时关闭 bobView：
            // FBO 不含 bob、quadVp 不折 t_bob——两者都是「无 bob」基准，恒等对齐。
            Vec3 camEye = eyeEff;
            PortalCamera portalCam = new PortalCamera(
                    entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, camEye);
            List<Vec3> remotePoly = new ArrayList<>(localPoly.size());
            for (Vec3 p : localPoly) {
                remotePoly.add(PortalCamera.mapThroughPortal(
                        entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, p));
            }
            PortalCamera.Frustum frustum = new PortalCamera.Frustum(portalCam, remotePoly, entry.remoteHole, camera.depthFar);
            if (!frustum.valid) return false;
            PortalDimRenderContext ctx = PortalDimRenderContext.obtain(entry.sourceLevel);
            if (ctx == null) return false;
            var options = Minecraft.getInstance().options;
            boolean oldBobView = options.bobView().get();
            options.bobView().set(false);
            renderingOffscreen = true;
            boolean ok;
            try {
                ok = ctx.render(portalCam, frustum, entry.framebuffer.getTarget(),
                        entry.framebuffer.width(), entry.framebuffer.height(), camera);
            } finally {
                renderingOffscreen = false;
                options.bobView().set(oldBobView);
            }
            if (!ok) {
                return false;
            }
            entry.quadVp = new Matrix4f(frustum.projectionMatrix);
            // 拍照帧眼位——主 pass 眼位差重投影的基准（必须与 quadVp 同帧同源）
            entry.vpEye = new Vector3f((float) camEye.x, (float) camEye.y, (float) camEye.z);
            entry.quadVp.mul(portalCam.viewMatrix);
            return true;
        } catch (Throwable t) {
            // 每个对侧维度只报一次，堆栈只附在第一次
            if (WARNED.add("portal: offscreen failed " + entry.counterpartDim)) {
                StpConfig.warn("portal offscreen render failed for " + entry.counterpartDim, t);
            }
            forceClosePreparedFrameIfInUse();
            if (entry.framebuffer != null) {
                entry.framebuffer.destroy();
                entry.framebuffer = null;
            }
            return false;
        }
    }

    /** 共享 PreparedFrame 卡在 in-use 时强制 close。仅异常路径调用。
     *  PreparedFrame.close() 对已关闭的帧抛 NPE（context == null），据此判断是否已 close 过，无害。 */
    private static void forceClosePreparedFrameIfInUse() {
        try {
            var dispatcher = Minecraft.getInstance().gameRenderer.featureRenderDispatcher();
            var frame = ((FeatureRenderDispatcherAccessor) dispatcher).doctor_m$getPreparedFrame();
            if (frame == null) return;
            try {
                frame.close();
            } catch (NullPointerException alreadyClosed) {
            }
        } catch (Throwable t) {
            warnOnce("portal: force-close prepared frame failed");
        }
    }

    /**
     * 真实眼位 = {@code camera.pos − 世界位移}。位移由分级源按可靠性给出，任一源给出 null / 超幅
     * 一律贯通到下一源；<b>零位移是合法状态</b>，源给出零 = 本帧无需补偿。
     * 源 0/1/2 均带一帧自适应预测（驱动点在 GameRenderer.render HEAD，快照滞后一帧）。
     * <ol>
     * <li><b>源 0/1：CPU 侧投影快照</b>——视图空间 t_bob，经 {@link #viewToWorldDisplacement} 做 Rᵀ 转世界。
     * 由 GameRendererMixin 在 {@code renderLevel} 的 {@code setProjectionMatrix} 之前截获，
     * 与 quad 实际上传的矩阵同源。</li>
     * <li><b>源 2：MAIN_POSE 平移列</b>——按仿射分解直接产出<b>世界空间</b>位移，<b>不得再叠加 Rᵀ</b>。</li>
     * <li><b>源 3：legacy 公式</b>——复刻 bobView 的视图空间平移。它读的是采样值而非 vanilla 用的插值值，
     * 站立时会给出冻结的非零残值，所以<b>只在投影源从未建立时兜底</b>（{@code !projectionCaptured}）：
     * 投影建立后若还允许回落 legacy，急停衰减末段两源会逐帧交替。</li>
     * </ol>
     * 投影源与 pose 源同时有效时做交叉校验：两者本应给出同一个 t_bob，差异过大 = 有一路被污染，
     * 报警（只报第一次），不静默。
     */
    private static Vec3 effectiveEyePos(CameraRenderState camera) {
        // ---- 源 0/1：CPU 侧投影快照（视图空间）+ 一帧预测 ----
        Vector3f projDisp = null;
        if (projectionCaptured) {
            float[] baseB = (snapHistoryDepth >= 2 && projSnapStamp - projSnapPrevStamp == 1) ? MAIN_PROJ_SNAP_PREV : null;
            Vector3f t = usableBob(extractBobFromSnap(predictSnap(MAIN_PROJ_SNAP, baseB)));
            if (t != null) {
                projDisp = viewToWorldDisplacement(t, camera);
            }
        }
        // ---- 源 2：MAIN_POSE 平移列（世界位移）+ 一帧预测 ----
        Vector3f poseDisp = poseSourceDisp();
        // ---- 交叉校验：两路同时有效必须给出同一个 t_bob ----
        if (projDisp != null && poseDisp != null) {
            float dx = projDisp.x - poseDisp.x;
            float dy = projDisp.y - poseDisp.y;
            float dz = projDisp.z - poseDisp.z;
            float diff2 = dx * dx + dy * dy + dz * dz;
            float mag2 = Math.max(projDisp.lengthSquared(), poseDisp.lengthSquared());
            if (diff2 > 0.04f * mag2 + 1.0e-8f && WARNED.add("portal bob: sources disagree")) {
                StpConfig.warn(String.format(
                        "portal bob: projection/pose disagree proj=(%.3f,%.3f,%.3f) pose=(%.3f,%.3f,%.3f)",
                        projDisp.x, projDisp.y, projDisp.z, poseDisp.x, poseDisp.y, poseDisp.z));
            }
        }
        Vector3f worldDisp = projDisp != null ? projDisp : poseDisp;
        // ---- 源 3：legacy——只在投影源从未建立时兜底 ----
        if (worldDisp == null && !projectionCaptured) {
            Vector3f t = usableBob(legacyBobVector(camera));
            if (t != null) {
                worldDisp = viewToWorldDisplacement(t, camera);
            }
        }
        if (worldDisp == null) {
            boolean bobExpected = Minecraft.getInstance().options.bobView().get() && camera.entityRenderState != null && camera.entityRenderState.isPlayer;
            if (bobExpected && (projectionCaptured || poseCaptured)) {
                // 开着 bobView 却源皆空：不是「无需补偿」，是补偿链路断了
                warnOnce("portal bob: bobView on but no source yielded t_bob, compensation disabled");
            }
            return camera.pos;
        }
        return new Vec3(camera.pos.x - worldDisp.x, camera.pos.y - worldDisp.y, camera.pos.z - worldDisp.z);
    }

    /** 主 pass 版眼位 bob：captureMainProjection 在 renderLevel 内写入、早于 renderPortalQuad，MAIN_PROJ_SNAP 就是本帧帧戳——零滞后，不预测不插值，与门框用的是同一份矩阵。 */
    private static Vector3f currentWorldDisp(CameraRenderState camera) {
        if (!projectionCaptured || projSnapStamp != frameStamp) return null; // 首帧/快照未同步：不修
        Vector3f t = extractBobFromSnap(MAIN_PROJ_SNAP);
        if (t == null) return null;
        return viewToWorldDisplacement(t, camera);
    }

    /**
     * 主 pass 眼位差重投影（照片重取景）：FBO 从拍照帧眼位 {@code vpEye} 拍，上屏等效眼位却是本帧的，
     * 差量 Δ 使照片取景与上屏眼位错位——贴门内容靠 UV/FBO 自洽恒对齐，深处内容呈现为视差错位。
     * 拐点帧 A、B 快照都还是衰减前的值，<b>任何外推都预知不了衰减第一步</b>，只能在这修呈现。
     *
     * <p>修法 = 全额平移重取景 {@code quadVp.translate(n)}：语义是「假装照片从 E_p − n 拍」，
     * 重取景给每像素的位移是 {@code f·(−n)/w_pixel}，与真实眼位差形式完全相同、逐深度自动按各自视差移动，
     * 故 {@code n = −Δ_r} 全额即全深度对齐，<b>无需也不能做深度锚定缩放</b>。
     *
     * <p>Δ 大时按 FALLOFF 区间渐出：遮挡关系变化、照片边缘以外没有内容（全额重取景会拉丝），
     * 冻结多帧的大滞后保持原行为。
     *
     * <p>若实测跳动不减反增（约加倍）= 符号反了，把 translate 三分量取反。
     */
    private static Matrix4f reprojectionSampleVp(CacheEntry entry, CameraRenderState camera) {
        if (entry.vpEye == null) return entry.quadVp;
        Vector3f bobNow = currentWorldDisp(camera);
        if (bobNow == null) return entry.quadVp;
        SCRATCH_EYE.set(
                (float) camera.pos.x - bobNow.x,
                (float) camera.pos.y - bobNow.y,
                (float) camera.pos.z - bobNow.z);
        float dx = SCRATCH_EYE.x - entry.vpEye.x;
        float dy = SCRATCH_EYE.y - entry.vpEye.y;
        float dz = SCRATCH_EYE.z - entry.vpEye.z;
        double deltaLen = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (deltaLen < 1.0e-5 || deltaLen > REPROJ_FALLOFF_END) return entry.quadVp;
        // 渐出权重：硬阈值本身是抖动源（Δ 在阈值附近徘徊时修正开关会跳变）
        double fade = deltaLen <= REPROJ_FALLOFF_START ? 1.0 : 1.0 - (deltaLen - REPROJ_FALLOFF_START) / (REPROJ_FALLOFF_END - REPROJ_FALLOFF_START);
        // 刚体差分：portal 点映射对差分 = 纯旋转（数值差分，复用现成点映射）
        Vec3 p0 = PortalCamera.mapThroughPortal(entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, Vec3.ZERO);
        Vec3 p1 = PortalCamera.mapThroughPortal(entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, new Vec3(dx, dy, dz));
        double rx = p1.x - p0.x, ry = p1.y - p0.y, rz = p1.z - p0.z;
        // 全额 −Δ_r（不缩放）：重取景逐深度自动正确
        return SCRATCH_SAMPLE_VP.set(entry.quadVp)
                .translate((float) (-rx * fade), (float) (-ry * fade), (float) (-rz * fade));
    }

    /** 源 2 独立求值（交叉校验用；不改变源选择顺序）。 */
    private static Vector3f poseSourceDisp() {
        if (!poseCaptured) return null;
        Vector3f tauB = (poseHistoryDepth >= 2 && poseTauStamp - poseTauPrevStamp == 1) ? POSE_TAU_B : null;
        return usableBob(mainPoseWorldDisp(predictVector(POSE_TAU_A, tauB)));
    }

    /**
     * 从 CPU 侧投影矩阵反解<b>视图空间</b> t_bob（调用方负责 Rᵀ 转世界）。
     *
     * <p>vanilla 把视图空间 bob 平移右乘折进投影：{@code P_bob = P·T(t_bob)} ⇒
     * {@code t_x = M[0][3]/M[0][0]}、{@code t_y = M[1][3]/M[1][1]}、{@code t_z = −M[3][3]}——
     * 无需知道 fov/near/far，对标准与 reversed-z 透视均成立。
     * bobView 里的小角度旋转只让 M[0][0]/M[1][1] 偏差约 1.4e-5，可忽略；bobView 只平移 x/y，所以 M[3][3] ≈ 0。
     *
     * <p>结构校验（不过则返回 null，由调用方贯通到下一源）：|M[0][0]|、|M[1][1]| 非退化；
     * |t_z| ≤ 1e-2（z 上有平移 = 非 P·T 折入，GUI 正交矩阵会被这一条拦下）。
     */
    private static Vector3f extractBobFromSnap(float[] s) {
        if (s == null) return null;
        float m00 = s[0], m11 = s[1];
        if (Mth.abs(m00) < 1.0e-5f || Mth.abs(m11) < 1.0e-5f) return null;
        float tx = s[2] / m00;
        float ty = s[3] / m11;
        float tz = -s[4];
        if (Mth.abs(tz) > 1.0e-2f) return null; // z 上有平移 = 非 P·T 折入（GUI 正交等），弃用
        return new Vector3f(tx, ty, 0.0f);
    }

    /**
     * 提取结果有效性：只拒绝超幅（|d| > 1 = 折入结构不符，GUI 正交等）。
     * <b>零位移是合法状态</b>（站立时 bob = 0），不能当作源失效——否则急停衰减到 0 附近时
     * 投影源被拒、legacy 顶上来，两源交替就是「急停颤抖」。
     */
    private static Vector3f usableBob(Vector3f t) {
        if (t == null) return null;
        return t.lengthSquared() > 1.0f ? null : t;
    }

    /** 视图空间位移 → 世界空间位移：viewRotationMatrix 的 3x3 是 world→view 旋转，转置即其逆。 */
    private static Vector3f viewToWorldDisplacement(Vector3f tView, CameraRenderState camera) {
        SCRATCH_ROT3.set(camera.viewRotationMatrix).transpose().transform(tView);
        return tView;
    }

    /**
     * 源 2 核心：pose 的仿射分解 {@code pose·v = M₃·v + τ} 是普适的——无论 vanilla 以何种顺序
     * 把 bob 合成进 pose，等效相机的世界位移都恒等于 {@code M₃ᵀ·τ}。本方法直接返回<b>世界空间</b>位移，
     * 调用方<b>不得</b>再叠加 viewRotationMatrixᵀ。
     */
    private static Vector3f mainPoseWorldDisp(Vector3f tau) {
        new Matrix3f(MAIN_POSE).transpose().transform(tau);
        return tau;
    }

    /**
     * 源 3（兜底，仅 {@code !projectionCaptured} 时启用）：复刻 bobView 公式，
     * 产出<b>视图空间</b>平移（调用方负责 Rᵀ 转世界）。
     * entityRenderState.bob / backwardsInterpolatedWalkDistance 在非 DEV 环境下可能读到 0/脏值，只作为最后手段。
     * 返回 null = bobView 关 / 相机实体不是玩家 / 无走路 bob。
     */
    private static Vector3f legacyBobVector(CameraRenderState camera) {
        if (!Minecraft.getInstance().options.bobView().get()) return null;
        if (camera.entityRenderState == null || !camera.entityRenderState.isPlayer) return null;
        float bob = camera.entityRenderState.bob;
        if (bob <= 1.0e-4f) return null;
        float phase = camera.entityRenderState.backwardsInterpolatedWalkDistance * Mth.PI;
        float tx = Mth.sin(phase) * bob * 0.5F;
        float ty = -Math.abs(Mth.cos(phase)) * bob;
        return new Vector3f(tx, ty, 0.0f);
    }

    // ---- 一帧自适应预测 ----

    /**
     * 预测增益：相位冻结（急停）→ 真实衰减比；相位在转（行走）→ 线性外推。
     *
     * <p>bob 向量是 {@code (0.5·sinφ, -|cosφ|)·b}，行走时 φ 匀速增加、向量沿椭圆旋转，
     * 模长本身在 {@code [0.5b, b]} 之间波动——<b>|A|/|B| 不是衰减比，是噪声</b>。
     * 真正的幅度衰减只发生在相位冻结时（walkDist 停增、bob 按 walkAnimation.speed 几何收敛），
     * 此时 A、B 方向相同，|A|/|B| 才是真实衰减比，外推精确命中本帧值。
     *
     * <p>两档之间<b>平滑过渡</b>：减速过程中 Δφ 会扫过任何固定阈值，硬阈值会让 g 逐帧在
     * 1 与衰减比之间切换，本身就是抖动源。
     *
     * @param cosTheta A、B 的余弦夹角
     * @param ratio |A|/|B|
     */
    private static float predictionGain(float cosTheta, float ratio) {
        float w = Mth.clamp((cosTheta - 0.995f) / 0.004f, 0f, 1f); // 0.995 → 0.999
        return Mth.lerp(1.0f, Mth.clamp(ratio, 0.5f, 1.5f), w);
    }

    /**
     * 投影快照一帧预测：{@code t_est = A + (A − B)·g}，增益见 {@link #predictionGain}。
     * <b>外推结果不得反向/爆幅</b>：|out| > 1.5·|A| 视为噪声放大，退回 A。
     * B 为 null（历史不足/隔帧）时原样返回 A。
     */
    private static float[] predictSnap(float[] a, float[] b) {
        if (b == null) return a;
        float ax = a[2], ay = a[3];
        float bx = b[2], by = b[3];
        float la = Mth.sqrt(ax * ax + ay * ay);
        float lb = Mth.sqrt(bx * bx + by * by);
        if (la < 1.0e-6f || lb < 1.0e-6f) return a;
        float cosTheta = (ax * bx + ay * by) / (la * lb);
        float g = predictionGain(cosTheta, la / lb);
        float ox = ax + (ax - bx) * g;
        float oy = ay + (ay - by) * g;
        if (ox * ox + oy * oy > 2.25f * la * la + 1.0e-8f) return a; // 反向/爆幅保护
        float[] out = new float[5];
        System.arraycopy(a, 0, out, 0, 5);
        out[2] = ox;
        out[3] = oy;
        return out;
    }

    /** 同 {@link #predictSnap}，作用于 pose 平移列向量。返回新向量，不改动历史静态量。 */
    private static Vector3f predictVector(Vector3f a, Vector3f b) {
        if (b == null) return new Vector3f(a);
        float la = a.length();
        float lb = b.length();
        if (la < 1.0e-6f || lb < 1.0e-6f) return new Vector3f(a);
        float cosTheta = a.dot(b) / (la * lb);
        float g = predictionGain(cosTheta, la / lb);
        float ox = a.x + (a.x - b.x) * g;
        float oy = a.y + (a.y - b.y) * g;
        float oz = a.z + (a.z - b.z) * g;
        if (ox * ox + oy * oy + oz * oz > 2.25f * la * la + 1.0e-8f) return new Vector3f(a);
        return new Vector3f(ox, oy, oz);
    }

    public void renderPortalQuad(RenderPass pass) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        var projection = RenderSystem.getProjectionMatrixBuffer();
        if (projection != null) {
            pass.setUniform("Projection", projection);
        }
        // 与地形/门框同一个矩阵：LevelRenderer 地形就是 viewRotationMatrix + 相机相对坐标
        Matrix4f camMat = SCRATCH_CAM_MAT.set(camera.viewRotationMatrix);
        camMat.translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);
        var transform = RenderSystem.getDynamicUniforms().writeTransform(camMat, QUAD_COLOR, ZERO_LIGHT, IDENTITY);
        pass.setUniform("DynamicTransforms", transform);
        var pipeline = RenderSystem.getCompiledPipeline(PORTAL_PLANE);
        pass.setPipeline(pipeline);
        for (CacheEntry entry : cache.values()) {
            if (!entry.activeThisFrame) continue;
            if (entry.framebuffer == null || entry.hole == null || entry.quadVp == null) continue;
            Matrix4f sampleVp = reprojectionSampleVp(entry, camera); // 眼位差重投影
            computeQuadUvs(entry, sampleVp, SCRATCH_UV);
            float alpha = entry.fadeAlpha;
            if (entry.quadBuffer == null || entry.quadHole != entry.hole || alpha != entry.lastQuadAlpha || uvsChanged(SCRATCH_UV, entry.lastQuadUvs)) {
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
                                        () -> "portal_quad_vbo",
                                        32 | 8 | 2, src.remaining());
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

    /** 把对侧门洞四角经 sampleVp 变换到 UV，写入 8-float scratch（[i*2]=u, [i*2+1]=v） */
    private static void computeQuadUvs(CacheEntry entry, Matrix4f sampleVp, float[] uv) {
        Vec3[] remoteCorners = { entry.remoteHole.tr(), entry.remoteHole.tl(), entry.remoteHole.bl(), entry.remoteHole.br() };
        for (int i = 0; i < 4; i++) {
            Vec3 c = remoteCorners[i];
            SCRATCH_V3.set((float) c.x, (float) c.y, (float) c.z);
            sampleVp.transformProject(SCRATCH_V3);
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