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
import mosslib.core.render.BedrockRenderPipeline;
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
 * <li><b>多门</b>：每扇门按自己的对侧维度从预加载池取数（{@code portalLevelFor(dim)}），查不到本轮不渲染，<b>绝不回退</b>。</li>
 * <li><b>渲染表</b>：可见门<b>全部上屏</b>；{@link #MAX_ACTIVE_PER_FRAME} 只是 FBO 刷新槽位数（最近门钉扎一槽，
 * 其余按饥饿度分配）。没轮到刷新的门沿用上帧 FBO，quadVp 与 FBO 内容自洽。回收信号只有时间。</li>
 * <li><b>关门宽限</b>：门关上后门户保留到关门动画播完才撤（时长按外观 closeAnimation 探测，见
 * {@link #closeLingerMs}），mask 与 quad 同步保留——门板合拢是渐变过程，动画播完前洞里必须还是对侧画面。</li>
 * <li><b>闸门</b>：干旱期/交接宽限期最近门照样渲（半分辨率降级，必须 LINEAR 采样），其余门走冻结显示。</li>
 * <li><b>一致性</b>：mask（{@link #getActiveHoles}）与 quad 必须严格同源于 {@code activeThisFrame}——
 * 两边各自剔除会出现「洞打了但没画 quad」的黑洞门。</li>
 * <li><b>摇晃补偿</b>：vanilla 把 bobView（视图空间平移 t_bob）折进投影矩阵后上传，quad 沿用同一份投影，
 * 与地形同源、随门框一起 bob。虚拟相机<b>不复刻 bob 公式</b>，眼位 = {@code camera.pos − 世界位移}，
 * 位移由 {@link #effectiveEyePos} 从 CPU 侧投影快照反解；<b>零位移是合法状态</b>，不得当作源失效。
 * 快照滞后一帧，由一帧预测消去；拐点帧的呈现残差由主 pass 眼位差重投影（{@link #reprojectionSampleVp}）兜。</li>
 * <li><b>日志</b>：无错误时零输出。所有 warn 按固定键去重、只报第一次，换世界时重置。</li>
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
        /** 本帧是否上屏——mask 与 quad 的唯一事实来源。 */
        boolean activeThisFrame;
        /** 本帧 FBO 是否实际刷新。上屏但未刷新 = 冻结显示。 */
        boolean renderedThisFrame;
        /** 最近一次 FBO 刷新时刻——渲染表的饥饿时钟；0 = 从未渲染（首见最饿）。 */
        long lastRenderMs;
        /** 本门对侧维度。 */
        Identifier counterpartDim;
        /** 最近一次实际上屏时刻——空闲 FBO 销毁 + 闲置回收依据。 */
        long lastActiveMs;
        /** 关门动画起点（ms）；0 = 未在关门。关门期间门户保留到动画播完才撤。 */
        long closeStartMs;
    }

    /** FBO 空闲销毁阈值：连续这么久未上屏就释放显存。 */
    private static final long FBO_IDLE_MS = 2_000L;
    /** 每帧实际刷新几个门的 FBO。帧率吃紧第一步降这个数。 */
    private static final int MAX_ACTIVE_PER_FRAME = 4;
    private static final long RENDER_CACHE_IDLE_MS = 60_000L;
    /** 关门动画时长探测失败时的兜底（ms）：与外观 closeAnimation 时长对齐。 */
    private static final long DEFAULT_CLOSE_LINGER_MS = 500L;
    /** 关门动画时长缓存（key = animation|closeAnimation，值 = 秒）。仅渲染线程访问。 */
    private static final Map<String, Float> CLOSE_ANIM_LEN_SEC = new HashMap<>();

    private final LinkedHashMap<DoorKey, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
    /** 上屏洞集合指纹——冻结门进出集合不经过门洞刷新，mask 靠它感知变化。 */
    private int lastDisplayedSig;
    private final Set<TardisDoorBlockEntity> activeDoors = new HashSet<>();
    private volatile boolean invalidateRequested;
    private long holeRevision;

    // ---- bob 补偿的投影快照（唯一数据源）----
    /** vanilla 实际上传的 CPU 侧投影矩阵快照（bobHurt + bobView 已合成）。
     * 布局 = {M[0][0], M[1][1], M[0][3], M[1][3], M[3][3]}，按数学意义取值。 */
    private static final float[] MAIN_PROJ_SNAP = new float[5];
    private static boolean projectionCaptured;
    /** 上一帧快照，与 MAIN_PROJ_SNAP 构成一帧预测窗口。 */
    private static final float[] MAIN_PROJ_SNAP_PREV = new float[5];
    /** 历史有效深度：0 = 无采集，1 = 仅 A，2 = A+B（配合帧戳判定相邻帧）。 */
    private static int snapHistoryDepth;
    private static long projSnapStamp = -1L, projSnapPrevStamp = -1L;
    /** 帧序号：renderOffscreenPass 每帧自增；采集按此戳判定样本是否相邻帧。 */
    private static long frameStamp;
    /** warn 去重键集合（每条 warn 只报第一次；键含维度名，换世界时清空）。仅渲染线程访问。 */
    private static final Set<String> WARNED = new HashSet<>();

    private static void warnOnce(String key) {
        if (WARNED.add(key)) {
            StpConfig.warn(key);
        }
    }

    // ---- 主 pass 眼位差重投影 ----
    /** Δ ≤ START 全额修正，START~END 线性渐出，> END 不修。渐出而非硬阈值——开关跳变本身就是抖动源。 */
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

    /**
     * 门面管线：顶点用 vanilla 的 core/position_tex_color，片元换成 doctor_m:portal_quad。
     *
     * <p>为什么必须自定义片元：LevelRenderer.render 的 clear pass 把目标清成 (fogColor.rgb, 0)，
     * 透明几何又把材质自己的 alpha 写进 FBO；vanilla 的 position_tex_color 是 tex * vColor 四分量全乘，
     * FBO alpha 会串进门面 alpha（透明材质后面发黑、Skybox.NONE 的维度整扇门全黑）。
     *
     * <p>注册时机契约：静态块在类加载时跑，必须早于客户端<b>首次</b>资源重载——ShaderManager.reload
     * 只编译那一刻已登记的 pipeline，之后登记的永远不会补编。
     */
    public static final RenderPipeline PORTAL_PLANE = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("doctor_m", "pipeline/portal_plane"))
            .withVertexShader("core/position_tex_color")
            .withFragmentShader(Identifier.fromNamespaceAndPath("doctor_m", "portal_quad"))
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
     * GameRendererMixin 调：在 GameRenderer.renderLevel() 的 setProjectionMatrix 之前抓走 CPU 侧投影矩阵
     * （P_base · bobHurt · bobView 已合成完毕，尚未被屏幕空间特效修改），与 quad 实际上传的是同一份。
     *
     * <p>帧戳规则：只有帧戳前进时才把 A 轮转到 B，同帧重复采集不得把 A/B 变成同一帧的两份快照。
     * <b>离屏渲染期间直接丢弃</b>：门户 FBO 的投影是视锥投影，不是主投影，抓到会反解出垃圾。
     */
    public static void captureMainProjection(Matrix4fc projection) {
        if (projection == null) return;
        if (PortalTarget.active()) {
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

    /** {@code transform((0,0,0,1))} = 矩阵第 4 列（数学意义明确），m00()/m11() 是对角元。 */
    private static float[] snapshotFromMatrix(Matrix4fc p) {
        if (p == null) return null;
        Vector4f c3 = p.transform(new Vector4f(0f, 0f, 0f, 1f));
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
            // 断线/加载屏期间也要转池代际，否则飞行资源压着旧代不释放；
            // 同时清空门引用、快照与去重键，免得重连首帧拿上一个世界的投影算补偿。
            activeDoors.clear();
            WARNED.clear();
            projectionCaptured = false;
            snapHistoryDepth = 0;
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
            // 最近门在干旱期与交接宽限窗都照样渲，但降半分辨率——给 vanilla 让出的 CPU/GPU 时间才是重点
            boolean degradeNearest = !heavyAllowed;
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
                if (!(be instanceof TardisDoorBlockEntity door) || door.isRemoved()) {
                    return dispose(ce);
                }
                if (door.isOpen()) {
                    ce.closeStartMs = 0L; // 门开着：清掉关门计时
                } else {
                    // ★ 关门动画期间保留门户：门体合拢是渐变过程，动画播完前洞里必须还是对侧画面
                    if (ce.closeStartMs == 0L) ce.closeStartMs = sweepNow;
                    if (sweepNow - ce.closeStartMs >= closeLingerMs(ce)) {
                        return dispose(ce); // 动画播完、门体已完全遮住门洞 → 这才撤
                    }
                    ce.fadeAlpha = Mth.clamp(door.getFadeAlpha(), 0.0f, 1.0f);
                }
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
                // 对侧门转向 / 本地 exterior 翻转都必须触发重建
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
                boolean inputChanged = entry.sourceLevel != prepared
                        || !counterpart.equals(entry.anchor)
                        || entry.facing != facing
                        || entry.remoteFacing != remoteFacing
                        || entry.exterior != exterior
                        || !Objects.equals(entry.appearanceId, appearanceId)
                        || !counterpartDim.equals(entry.counterpartDim);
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
            // ★ 关门动画中的门继续上屏：quad 与 mask 同源于 activeThisFrame，不能只留一边。
            // trackActiveDoor 只在开门时被 BE 渲染器调，关门帧它不在 activeDoors 里，从 cache 直接补进候选。
            for (CacheEntry ce : cache.values()) {
                if (ce.closeStartMs > 0L && ce.hole != null && ce.remoteHole != null) {
                    candidates.add(ce);
                }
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
                    0.05f, 1000f);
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
                    // 降级帧：半分辨率（UV 映射与 FBO 尺寸无关，自洽）
                    if (degradeNearest && entry == nearest) {
                        fbo[0] = Math.max(1, fbo[0] / 2);
                        fbo[1] = Math.max(1, fbo[1] / 2);
                    }
                    entry.framebuffer.resize(fbo[0], fbo[1]);
                    float ratioW = fbo[2] > 0 ? (float) entry.framebuffer.width() / fbo[2] : 1f;
                    float ratioH = fbo[3] > 0 ? (float) entry.framebuffer.height() / fbo[3] : 1f;
                    // 「接近 1:1」必须双向成立：降级/夹窗口后 ratio < 1 是放大采样，必须 LINEAR
                    entry.quadSamplerNearest = ratioW >= 0.75f && ratioW <= 1.35f && ratioH >= 0.75f && ratioH <= 1.35f;
                    if (doRenderToTarget(entry, camera, poly, eyeEff)) {
                        entry.renderedThisFrame = true;
                        entry.lastRenderMs = System.currentTimeMillis();
                    }
                }
                // 只有「现在可画」才算上屏：FBO 被 2s 空闲回收后仍标 active = 门里一个黑洞
                boolean drawable = entry.framebuffer != null && entry.framebuffer.getTarget() != null && entry.quadVp != null;
                if (entry.renderedThisFrame || (entry.lastRenderMs > 0 && drawable)) {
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
        // R 四角可能落到 near 后（包围盒松弛）：projectInto 内部会把 near 后的点沿视线拉到近平面再投影，
        // 保证 FBO 不偏小（贴脸斜视时门内边缘不出黑洞）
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
                needW, needH
        };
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

    /**
     * 关门动画时长（ms）：按外观探测一次并缓存。
     * 非循环动画超时长采样时 sample().time() 会钳制在动画末尾——借 1e4s 采样读出长度；
     * 读不出来（未钳制/异常/循环动画）退回 {@link #DEFAULT_CLOSE_LINGER_MS}。
     */
    private static long closeLingerMs(CacheEntry ce) {
        TardisAppearance app = TardisAppearanceRegistry.get(ce.appearanceId);
        TardisAsset.Bedrock b = bedrockOf(app, ce.exterior);
        if (b == null) return DEFAULT_CLOSE_LINGER_MS;
        String cacheKey = b.animation() + "|" + b.closeAnimation();
        Float cached = CLOSE_ANIM_LEN_SEC.get(cacheKey);
        if (cached != null) return (long) (cached * 1000.0f);
        float lenSec = -1.0f;
        try {
            BedrockRenderPipeline.SampledAnim sa =
                    BedrockRenderPipeline.sample(b.animation(), b.closeAnimation(), 1.0e4f);
            if (sa != null) {
                float probe = sa.time();
                if (probe > 0.05f && probe < 5.0f) lenSec = probe;
            }
        } catch (Throwable ignored) {
            // 探测失败走默认
        }
        if (lenSec < 0.0f) lenSec = DEFAULT_CLOSE_LINGER_MS / 1000.0f;
        CLOSE_ANIM_LEN_SEC.put(cacheKey, lenSec);
        return (long) (lenSec * 1000.0f);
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
        CLOSE_ANIM_LEN_SEC.clear(); // 资源包可能换了关门动画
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
            // 虚拟相机用补偿后的 eyeEff；FBO 不含 bob、quadVp 不折 t_bob——两者都是「无 bob」基准，恒等对齐。
            // ★ 不动 options.bobView：它被 GameRenderer.extract 快照进 optionsState，离屏期间改了对两边都无效。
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
            boolean ok = ctx.render(portalCam, frustum, entry.framebuffer.getTarget(),
                    entry.framebuffer.width(), entry.framebuffer.height(), camera);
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

    /** 共享 PreparedFrame 卡在 in-use 时强制 close。仅异常路径调用。 */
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
     * 真实眼位 = {@code camera.pos − 世界位移}，位移从 CPU 侧投影快照反解（视图空间 t_bob），
     * 经 {@link #viewToWorldDisplacement} 做 Rᵀ 转世界。
     *
     * <p>快照滞后一帧，由一帧预测消去；<b>零位移是合法状态</b>，源给出零 = 本帧无需补偿。
     * legacy 公式读的是采样值而非插值值，站立时会给出冻结的非零残值，所以<b>只在投影源从未建立时兜底</b>——
     * 投影建立后若还允许回落，急停衰减末段两源会逐帧交替。
     */
    private static Vec3 effectiveEyePos(CameraRenderState camera) {
        Vector3f worldDisp = null;
        if (projectionCaptured) {
            float[] baseB = (snapHistoryDepth >= 2 && projSnapStamp - projSnapPrevStamp == 1) ? MAIN_PROJ_SNAP_PREV : null;
            Vector3f t = usableBob(extractBobFromSnap(predictSnap(MAIN_PROJ_SNAP, baseB)));
            if (t != null) {
                worldDisp = viewToWorldDisplacement(t, camera);
            }
        }
        // legacy 兜底：只在投影源从未建立时启用
        if (worldDisp == null && !projectionCaptured) {
            Vector3f t = usableBob(legacyBobVector(camera));
            if (t != null) {
                worldDisp = viewToWorldDisplacement(t, camera);
            }
        }
        if (worldDisp == null) {
            boolean bobExpected = Minecraft.getInstance().options.bobView().get()
                    && camera.entityRenderState != null && camera.entityRenderState.isPlayer;
            if (bobExpected && projectionCaptured) {
                warnOnce("portal bob: bobView on but no source yielded t_bob, compensation disabled");
            }
            return camera.pos;
        }
        return new Vec3(camera.pos.x - worldDisp.x, camera.pos.y - worldDisp.y, camera.pos.z - worldDisp.z);
    }

    /** 主 pass 版眼位 bob：captureMainProjection 在 renderLevel 内写入、早于 renderPortalQuad，零滞后。 */
    private static Vector3f currentWorldDisp(CameraRenderState camera) {
        if (!projectionCaptured || projSnapStamp != frameStamp) return null; // 首帧/快照未同步：不修
        Vector3f t = extractBobFromSnap(MAIN_PROJ_SNAP);
        if (t == null) return null;
        return viewToWorldDisplacement(t, camera);
    }

    /**
     * 主 pass 眼位差重投影（照片重取景）：FBO 从拍照帧眼位 {@code vpEye} 拍，上屏等效眼位却是本帧的，
     * 差量 Δ 使照片取景与上屏眼位错位。
     *
     * <p>拐点帧 A、B 快照都还是衰减前的值，<b>任何外推都预知不了衰减第一步</b>，只能在这修呈现。
     * 修法 = 全额平移重取景 {@code quadVp.translate(n)}，语义是「假装照片从 E_p − n 拍」，
     * 逐深度自动按各自视差移动，<b>无需也不能做深度锚定缩放</b>。
     *
     * <p>Δ 大时按 FALLOFF 区间渐出：遮挡关系变化、照片边缘以外没有内容，冻结多帧的大滞后保持原行为。
     * 若实测跳动不减反增（约加倍）= 符号反了，把 translate 三分量取反。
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
        // 渐出权重：硬阈值本身是抖动源
        double fade = deltaLen <= REPROJ_FALLOFF_START ? 1.0
                : 1.0 - (deltaLen - REPROJ_FALLOFF_START) / (REPROJ_FALLOFF_END - REPROJ_FALLOFF_START);
        // 刚体差分：portal 点映射对差分 = 纯旋转（数值差分，复用现成点映射）
        Vec3 p0 = PortalCamera.mapThroughPortal(entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, Vec3.ZERO);
        Vec3 p1 = PortalCamera.mapThroughPortal(entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, new Vec3(dx, dy, dz));
        double rx = p1.x - p0.x, ry = p1.y - p0.y, rz = p1.z - p0.z;
        // 全额 −Δ_r（不缩放）：重取景逐深度自动正确
        return SCRATCH_SAMPLE_VP.set(entry.quadVp)
                .translate((float) (-rx * fade), (float) (-ry * fade), (float) (-rz * fade));
    }

    /**
     * 从 CPU 侧投影矩阵反解<b>视图空间</b> t_bob（调用方负责 Rᵀ 转世界）。
     *
     * <p>vanilla 把视图空间 bob 平移右乘折进投影：{@code P_bob = P·T(t_bob)} ⇒
     * {@code t_x = M[0][3]/M[0][0]}、{@code t_y = M[1][3]/M[1][1]}、{@code t_z = −M[3][3]}——
     * 无需知道 fov/near/far，对标准与 reversed-z 透视均成立。
     * bobView 里的小角度旋转只让 M[0][0]/M[1][1] 偏差约 1.4e-5，可忽略。
     *
     * <p>结构校验（不过则返回 null）：|M[0][0]|、|M[1][1]| 非退化；|t_z| ≤ 1e-2
     * （z 上有平移 = 非 P·T 折入，GUI 正交矩阵会被这一条拦下）。
     */
    private static Vector3f extractBobFromSnap(float[] s) {
        if (s == null) return null;
        float m00 = s[0], m11 = s[1];
        if (Mth.abs(m00) < 1.0e-5f || Mth.abs(m11) < 1.0e-5f) return null;
        float tx = s[2] / m00;
        float ty = s[3] / m11;
        float tz = -s[4];
        if (Mth.abs(tz) > 1.0e-2f) return null;
        return new Vector3f(tx, ty, 0.0f);
    }

    /** 只拒绝超幅（|d| > 1 = 折入结构不符）。<b>零位移是合法状态</b>，不能当源失效。 */
    private static Vector3f usableBob(Vector3f t) {
        if (t == null) return null;
        return t.lengthSquared() > 1.0f ? null : t;
    }

    /** 视图空间位移 → 世界空间位移：viewRotationMatrix 的 3x3 是 world→view 旋转，转置即其逆。 */
    private static Vector3f viewToWorldDisplacement(Vector3f tView, CameraRenderState camera) {
        SCRATCH_ROT3.set(camera.viewRotationMatrix).transpose().transform(tView);
        return tView;
    }

    /** legacy 兜底（仅 {@code !projectionCaptured}）：复刻 bobView 公式，产出视图空间平移。 */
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
     * <p>bob 向量沿椭圆旋转，模长本身在 {@code [0.5b, b]} 之间波动——<b>|A|/|B| 不是衰减比，是噪声</b>。
     * 真正的幅度衰减只发生在相位冻结时，此时 A、B 方向相同，外推精确命中本帧值。
     * 两档之间平滑过渡：减速过程中 Δφ 会扫过任何固定阈值，硬阈值本身就是抖动源。
     */
    private static float predictionGain(float cosTheta, float ratio) {
        float w = Mth.clamp((cosTheta - 0.995f) / 0.004f, 0f, 1f); // 0.995 → 0.999
        return Mth.lerp(1.0f, Mth.clamp(ratio, 0.5f, 1.5f), w);
    }

    /**
     * 投影快照一帧预测：{@code t_est = A + (A − B)·g}。
     * <b>外推结果不得反向/爆幅</b>：|out| > 1.5·|A| 视为噪声放大，退回 A。B 为 null 时原样返回 A。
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

    public void renderPortalQuad(RenderPass pass) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        // 注册时机保险带：pipeline 没赶上首次资源重载 → 永远不会补编，这里是唯一的爆点
        var pipeline = RenderSystem.getCompiledPipeline(PORTAL_PLANE);
        if (pipeline == null) {
            warnOnce("portal: PORTAL_PLANE pipeline not compiled (registration missed initial resource reload)");
            return;
        }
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
        pass.setPipeline(pipeline);
        for (CacheEntry entry : cache.values()) {
            if (!entry.activeThisFrame) continue;
            if (entry.framebuffer == null || entry.hole == null || entry.quadVp == null) continue;
            Matrix4f sampleVp = reprojectionSampleVp(entry, camera); // 眼位差重投影
            computeQuadUvs(entry, sampleVp, SCRATCH_UV);
            float alpha = entry.fadeAlpha;
            if (entry.quadBuffer == null || entry.quadHole != entry.hole || alpha != entry.lastQuadAlpha
                    || uvsChanged(SCRATCH_UV, entry.lastQuadUvs)) {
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
                                        () -> "portal_quad_vbo", VBO_USAGE, src.remaining());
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
            // 最后一环空检：target 视图失效就跳过本门（宁可不画也不 NPE）
            var target = entry.framebuffer.getTarget();
            if (target == null || target.getColorTextureView() == null) continue;
            var sampler = RenderSystem.getSamplerCache().getClampToEdge(
                    entry.quadSamplerNearest ? FilterMode.NEAREST : FilterMode.LINEAR);
            pass.setUniform("Sampler0", target.getColorTextureView(), sampler);
            pass.setVertexBuffer(0, entry.quadBuffer.slice());
            var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            pass.setIndexBuffer(autoIndices.getBuffer(4), autoIndices.type());
            pass.drawIndexed(6, 1, 0, 0, 0);
        }
    }

    /** VBO usage 位：vanilla 建 VBO 用的同一组（VERTEX | INDEX | UNIFORM）。 */
    private static final int VBO_USAGE = 32 | 8 | 2;

    /** 把对侧门洞四角经 sampleVp 变换到 UV，写入 8-float scratch（[i*2]=u, [i*2+1]=v）。 */
    private static void computeQuadUvs(CacheEntry entry, Matrix4f sampleVp, float[] uv) {
        Vec3[] remoteCorners = {
                entry.remoteHole.tr(), entry.remoteHole.tl(),
                entry.remoteHole.bl(), entry.remoteHole.br()
        };
        for (int i = 0; i < 4; i++) {
            Vec3 c = remoteCorners[i];
            SCRATCH_V3.set((float) c.x, (float) c.y, (float) c.z);
            sampleVp.transformProject(SCRATCH_V3);
            uv[i * 2] = SCRATCH_V3.x * 0.5f + 0.5f;
            uv[i * 2 + 1] = SCRATCH_V3.y * 0.5f + 0.5f;
        }
    }

    /** epsilon 比较：静止视角下浮点尾部噪声不触发 quad VBO 重建（Vulkan 上 map 可能引发同步）。 */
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