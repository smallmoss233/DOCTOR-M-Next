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
 *
 * <p><b>摇晃补偿契约（2026-12 三次修订）</b>：
 * <ul>
 * <li>vanilla 26.3 把 bobView（视图空间平移 {@code t_bob}）折进投影矩阵后
 * 上传，地形/门框的最终变换是 {@code P_bob · V_main · T(-pos)}。
 * quad 沿用同一份投影 buffer + viewRotationMatrix，与地形完全同源，
 * 随门框一起 bob。</li>
 * <li>虚拟相机<b>不复刻 bob 公式</b>，t_bob 由 {@link #effectiveEyePos} 按可靠性从
 * 四级源提取，任一源给出 null / 零 / 超幅都<b>贯通到下一源</b>（绝不硬中止）。
 * <b>每个源的输出空间不同，转换各自就近完成</b>：源 0/1（投影快照）与源 3（复刻
 * bobView 公式）产出<b>视图空间</b>位移，由 {@link #viewToWorldDisplacement} 做 Rᵀ
 * 转世界；源 2（MAIN_POSE 平移列）按仿射分解恒等式 {@code pose·v = M₃·v + τ}
 * 直接产出<b>世界空间</b>位移 {@code M₃ᵀ·τ}——无论 vanilla 以何种顺序把 bob
 * 合成进 pose 都成立，<b>绝不能叠加 viewRotationMatrixᵀ</b>。</li>
 * <li><b>一帧自适应预测</b>：离屏驱动点在 GameRenderer.render HEAD（蹭脏的
 * uniform/投影/fog 槽位由 vanilla 后续 setup 自行恢复——驱动点不可后移），
 * 读到的投影/pose 快照滞后一帧。每源保留最近两次采样
 * （{@link #MAIN_PROJ_SNAP}/{@link #MAIN_PROJ_SNAP_PREV}、
 * {@link #POSE_TAU_A}/{@link #POSE_TAU_B}），按
 * {@code t_est = A + (A−B)·g}、{@code g = clamp(|A|/|B|, 0.5, 1.5)} 外推一帧：
 * 急停时 bob 幅度按几何速率衰减，衰减比恰 = |A|/|B| → 预测精确命中本帧值
 * （消除「急停小晃」）；稳态行走 |A|/|B| ≈ 1 退化为线性外推（误差二阶小量）；
 * 增益夹紧防起步/过零过冲；帧戳保证同帧多次采集不参与预测。</li>
 * <li><b>离屏 bob 中和</b>：ctx.render 走原版管线，vanilla 会用同一个玩家的行走
 * 状态把 bobView 再折进离屏投影——与 eyeEff 的补偿叠加成 2×/抵消。
 * {@link #doRenderToTarget} 在离屏渲染期间临时翻转 {@code options.bobView()}
 * （try/finally 恢复），bob 只在 eyeEff 一处生效；
 * {@link #BOB_VIA_OFFSCREEN_NATIVE} 为诊断/适配保留反向模式。</li>
 * <li>视差正确性：虚拟相机位置 = mapThroughPortal(effectiveEyePos)，FBO 内容获得
 * <b>正确的视差 bob</b>——贴门对侧内容 bob 幅度 ≈ 门框幅度、深处按 1/(D+z) 衰减、
 * 相对门框反向滑动——与原版玻璃窗逐像素一致，<b>不含任何阻尼/钳制/稳定化</b>。</li>
 * </ul>
 *
 * <p>历史踩坑（均已修复）：
 * <ul>
 * <li><b>虚拟相机不 bob</b>：门内画面被 quad 以固定 UV 整体拖着平移，
 * 幅度 = 门框 bob 幅度（∝ 1/D）→「离门远正常，离门近晃太大」。</li>
 * <li><b>视图空间 bob 左乘到 portalCam.viewMatrix</b>：同一 t_bob 产生不同
 * 缩放的屏幕位移，「晃得很厉害」。</li>
 * <li><b>复刻 bob 公式读 entityRenderState.bob</b>：非 DEV 下读到 0/脏值，
 * 补偿整段静默消失。</li>
 * <li><b>MAIN_POSE τ≈0 静默终结 + 源失败硬中止</b>：静默判定「无需补偿」/
 * GUI 正交残留帧整帧关补偿。</li>
 * <li><b>源 2 世界位移被二次旋转</b>：M₃ᵀ·τ 已是世界位移，旧代码又叠
 * viewRotationMatrixᵀ → 补偿方向错误且无 warn。</li>
 * <li><b>离屏管线二次折 bob</b>：ctx.render 的原版管线用同一玩家状态再折一次
 * bobView → 补偿被加倍/抵消。修复 = 离屏期间翻转 bobView 选项 + 模式开关兜底。</li>
 * <li><b>急停小晃（快照滞后一帧的边界）</b>：稳态行走时一帧滞后只是微小相位差，
 * 急停时 bob 幅度几何衰减 → 一帧衰减量成为可见小晃。修复 = 一帧自适应预测
 * （几何衰减精确命中）。曾考虑把驱动点后移到 LevelRenderer.render HEAD 求零滞后，
 * 因会污染 vanilla 已设好的投影/fog/默认 uniform 槽位而作废。</li>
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

    /**
     * vanilla 画地形/门框用的视角 pose（R · 受伤倾斜 · T(视角摇晃)），不含相机平移
     * （vanilla 是按对象减相机坐标的）。captureMainPose 在 renderLevel 入口写入，仅渲染线程访问。
     *
     * <p>现在是 {@link #effectiveEyePos} 的 bob <b>源 2</b>：按仿射分解恒等式
     * {@code pose·v = M₃·v + τ}，等效相机世界位移 = {@code M₃ᵀ·τ}（M₃ = 左上 3x3）——
     * 与 vanilla 把 bob 以何种顺序合成进 pose 无关。
     */
    private static final Matrix4f MAIN_POSE = new Matrix4f();

    /** 是否抓到过 pose。false = 注入点没跑，bob 补偿落到下一源（不再静默）。 */
    private static boolean poseCaptured;

    /**
     * renderPortalQuad 每帧抓取的、quad 实际上传的投影矩阵快照（含 vanilla 折入的 bob）。
     * 布局 = {@code {M[0][0], M[1][1], M[0][3], M[1][3], M[3][3]}}，全部按数学意义取值，
     * 与 JOML 字段命名约定无关。是 {@link #effectiveEyePos} 的投影缓存源（源 1）；
     * 源 0 是离屏 pass 开头的实时读（{@link #snapshotLiveProjection}）。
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

    /**
     * bob 归零模式开关（诊断/适配用）。
     * <ul>
     * <li><b>false（默认，目标形态）</b>：虚拟相机用补偿后的 eyeEff，且离屏渲染期间
     *     临时关闭 vanilla 的 bobView 选项——bob 只在 eyeEff 一处生效。</li>
     * <li><b>true（诊断/组合 Y）</b>：虚拟相机不补偿（camera.pos），离屏保持 vanilla
     *     原生 bob，quadVp 折入同一 t_bob 与 FBO 对齐——若此模式完全正确而 false 不正确，
     *     说明离屏 bob 存在但不受选项门控，需要到 PortalDimRenderContext /
     *     GameRendererMixin 里中和（把该文件发我）。诊断模式下 FBO 足迹仍按补偿眼位
     *     计算，贴脸时边缘可能有轻微裁切，属预期。</li>
     * </ul>
     */
    private static final boolean BOB_VIA_OFFSCREEN_NATIVE = false;

    /** bob 补偿 warn 去重（消息为有限常量集，仅渲染线程访问）。 */
    private static final Set<String> WARNED_BOB = new HashSet<>();

    private static void warnOnce(String msg) {
        if (WARNED_BOB.add(msg)) {
            StpConfig.warn(msg);
        }
    }

    // ---- 每帧复用的 scratch（仅渲染线程访问）----
    private static final Vector3f SCRATCH_V3 = new Vector3f();
    private static final Vector4f SCRATCH_P4 = new Vector4f();
    private static final float[] SCRATCH_UV = new float[8];
    private static final Matrix4f SCRATCH_ROT_T = new Matrix4f();
    private static final Matrix3f SCRATCH_ROT3 = new Matrix3f();
    private static final Vector3f SCRATCH_N = new Vector3f();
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

    /**
     * Mixin 调：传入 vanilla 给的 PoseStack 的 last().pose()。
     * 每帧开头写一次；离屏 pass 在 GameRenderer.render HEAD 跑，读到的是上一帧的那份。
     *
     * <p>该 pose 是 {@link #effectiveEyePos} 的 bob <b>源 2</b>：由
     * {@link #mainPoseWorldDisp} 按仿射分解恒等式产出世界空间位移（带一帧预测）。
     * 历史轮转供预测：τ_A → τ_B，新平移列 → τ_A。
     */
    public static void captureMainPose(Matrix4fc pose) {
        if (pose == null) return;
        if (poseHistoryDepth >= 1) {
            POSE_TAU_B.set(POSE_TAU_A);
            poseTauPrevStamp = poseTauStamp;
        }
        MAIN_POSE.set(pose);
        MAIN_POSE.getTranslation(POSE_TAU_A);
        poseTauStamp = frameStamp;
        poseHistoryDepth = Math.min(poseHistoryDepth + 1, 2);
        poseCaptured = true;
    }

    /**
     * renderPortalQuad 调：抓主 pass 实际上传的投影矩阵快照（含 vanilla 折入的 bob）。
     * 供下一帧离屏补偿反解 t_bob——与 quad 用的矩阵严格同源，vanilla 架构调整免疫。
     * 历史轮转供一帧预测：A → B，新值 → A（帧戳判定相邻帧）。
     *
     * <p>快照只取反解所需的五个数学量 {@code {M[0][0], M[1][1], M[0][3], M[1][3], M[3][3]}}，
     * 与 JOML 字段命名约定无关：Matrix4fc 路径用 {@code m00()/m11()}（对角元）+
     * {@code transform((0,0,0,1))}（= 第 4 列）；GpuBuffer 路径按 column-major
     * 下标 {@code col*4 + row} 直读。其它包装类型在此按需加分支。
     */
    public static void captureMainProjection(Object projection) {
        float[] snap = snapshotProjection(projection);
        if (snap == null) return;
        if (snapHistoryDepth >= 1) {
            System.arraycopy(MAIN_PROJ_SNAP, 0, MAIN_PROJ_SNAP_PREV, 0, 5);
            projSnapPrevStamp = projSnapStamp;
        }
        System.arraycopy(snap, 0, MAIN_PROJ_SNAP, 0, 5);
        projSnapStamp = frameStamp;
        snapHistoryDepth = Math.min(snapHistoryDepth + 1, 2);
        projectionCaptured = true;
    }

    /** 投影快照分发：Matrix4fc 直取 / GpuBuffer 直读，其它类型返回 null。 */
    private static float[] snapshotProjection(Object projection) {
        if (projection instanceof Matrix4fc m) return snapshotFromMatrix(m);
        if (projection instanceof GpuBuffer buf) return snapshotFromGpuBuffer(buf);
        return null;
    }

    /**
     * 从 Matrix4fc 取反解快照。{@code transform((0,0,0,1))} = 矩阵第 4 列（数学意义
     * 明确），m00()/m11() 是对角元——两者都与 JOML 字段命名约定无关。
     */
    private static float[] snapshotFromMatrix(Matrix4fc p) {
        if (p == null) return null;
        Vector4f c3 = p.transform(new Vector4f(0f, 0f, 0f, 1f));   // = 第 4 列 (M[0][3], M[1][3], M[2][3], M[3][3])
        return new float[]{p.m00(), p.m11(), c3.x, c3.y, c3.w};
    }

    /**
     * 从 GPU 投影 buffer 直读反解快照（column-major float32，float 下标 = col*4 + row，
     * 纯数学布局、与 JOML 字段命名无关）。仅渲染线程、每帧一次、64 字节只读 map。
     * 参考 quadBuffer.map(false, true)：第二参 = write，故只读为 map(true, false)——
     * 若 renderpearl 的 map 签名不同，按实际调整。任何失败返回 null。
     */
    private static float[] snapshotFromGpuBuffer(GpuBuffer buf) {
        try (var view = buf.map(true, false)) {
            var bb = view.data();
            if (bb == null || bb.remaining() < 64) return null;
            bb.order(java.nio.ByteOrder.nativeOrder());   // direct buffer 默认 BIG_ENDIAN，防读错
            int pos = bb.position();
            float m00 = bb.getFloat(pos);        // [0]  = M[0][0]
            float m11 = bb.getFloat(pos + 20);   // [5]  = M[1][1]
            float c3x = bb.getFloat(pos + 48);   // [12] = M[0][3]（第 4 列 x）
            float c3y = bb.getFloat(pos + 52);   // [13] = M[1][3]（第 4 列 y）
            float c3w = bb.getFloat(pos + 60);   // [15] = M[3][3]
            return new float[]{m00, m11, c3x, c3y, c3w};
        } catch (Throwable t) {
            return null;
        }
    }

    public void trackActiveDoor(TardisDoorBlockEntity door) {
        if (door.getLevel() != null && door.getLevel() == Minecraft.getInstance().level) {
            activeDoors.add(door);
        }
    }

    public void renderOffscreenPass() {
        frameStamp++;   // 帧序号：本帧的 captureMainPose/captureMainProjection 采集共享此戳
        var mc = Minecraft.getInstance();
        if (mc.level == null) {
            // 断线/加载屏期间也要转池代际，否则飞行资源压着旧代不释放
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
                        || !Objects.equals(entry.appearanceId, appearanceId)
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
            // 注意：effectiveEyePos 必须保持在第一个 ctx.render 之前调用——
            // 离屏渲染会覆写 RenderSystem 的投影 buffer，之后就不能再读它了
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
                if (toRender.contains(entry)
                        && (heavyAllowed || entry == nearest)
                        && (!forcedSparse || entry == nearest)) {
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
                { 1, 0, -ta, 0 },
                { -1, 0, -ta, 0 },
                { 0, 1, -t, 0 },
                { 0, -1, -t, 0 },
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
            if (-v3.z <= 1.0e-6f) return;   // 在相机平面上或之后：方向无效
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
            // bob 归零模式（见 BOB_VIA_OFFSCREEN_NATIVE）：
            // false = 虚拟相机用补偿后的 eyeEff；离屏渲染期间临时关闭 vanilla bobView
            //    选项——ctx.render 走原版管线，vanilla 会用同一个玩家的行走状态（同一帧
            //    同相位）把 bob 再折进离屏投影，与 eyeEff 的补偿叠加成 2×/抵消，症状与
            //    「无补偿」完全相同且不触发任何 warn。bob 必须只在 eyeEff 一处生效。
            // true = 虚拟相机不补偿（camera.pos），离屏保持 vanilla 原生 bob，
            //    quadVp 折入同一 t_bob 与 FBO 对齐（组合 Y 完整形态）。
            Vec3 camEye = BOB_VIA_OFFSCREEN_NATIVE ? camera.pos : eyeEff;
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
            if (!BOB_VIA_OFFSCREEN_NATIVE) {
                options.bobView().set(false);
            }
            boolean ok;
            try {
                ok = ctx.render(portalCam, frustum, entry.framebuffer.getTarget(),
                        entry.framebuffer.width(), entry.framebuffer.height(), camera);
            } finally {
                if (!BOB_VIA_OFFSCREEN_NATIVE) {
                    options.bobView().set(oldBobView);
                }
            }
            if (!ok) {
                return false;
            }
            entry.quadVp = new Matrix4f(frustum.projectionMatrix);
            if (BOB_VIA_OFFSCREEN_NATIVE) {
                // 组合 Y：FBO 由 vanilla 原生 bob 渲染，quadVp 折入同一 t_bob 与 FBO 对齐。
                // t_view = R·(camera.pos − eyeEff)——eyeEff 已含一帧预测后的本帧补偿，
                // 与离屏 vanilla 当帧折入的 bob 同源同帧。
                Vector3f dispView = SCRATCH_V3.set(
                        (float) (camera.pos.x - eyeEff.x),
                        (float) (camera.pos.y - eyeEff.y),
                        (float) (camera.pos.z - eyeEff.z));
                camera.viewRotationMatrix.transformDirection(dispView);
                entry.quadVp.translate(dispView.x, dispView.y, dispView.z);
            }
            entry.quadVp.mul(portalCam.viewMatrix);
            return true;
        } catch (Throwable t) {
            StpConfig.warn("portal offscreen render for {} failed", entry.counterpartDim, t);
            forceClosePreparedFrameIfInUse();
            if (entry.framebuffer != null) {
                entry.framebuffer.destroy();
                entry.framebuffer = null;
            }
            return false;
        }
    }

    /**
     * 共享 PreparedFrame 卡在 in-use 时强制 close。仅异常路径调用。
     *
     * <p>用 try-catch NPE 判「是否已 close 过」：PreparedFrame.close() 第一行
     * {@code Objects.requireNonNull(this.context, "Frame not in use")}——context == null
     * 时抛 NPE，说明已经 close 过，无害。不用 accessor 探 context 字段，避免 FeatureFrameContext
     * 包私有类型在 accessor 描述符里对不上。
     */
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
            StpConfig.warn("force-close prepared frame failed", t);
        }
    }

    /**
     * 真实眼位 = {@code camera.pos − 世界位移}，世界位移由四级源按可靠性给出，
     * 任一源给出 null / 零 / 超幅一律贯通到下一源，全链路无静默失效点、无硬中止。
     * 源 0/1/2 均带<b>一帧自适应预测</b>（驱动点在 GameRenderer.render HEAD，快照滞后
     * 一帧；急停时 bob 幅度几何衰减，衰减比恰 = |A|/|B|，预测精确命中本帧值）。
     * <ol>
     * <li><b>源 0/1：投影快照</b>——视图空间 t_bob，经
     *     {@link #viewToWorldDisplacement} 做 Rᵀ 转世界；驱动点时序下实时读 == 缓存 A
     *     （上帧主投影遗留），从 (A, B) 预测本帧值；</li>
     * <li><b>源 2：MAIN_POSE 平移列</b>——按仿射分解恒等式
     *     {@code pose·v = M₃·v + τ} 直接产出<b>世界空间</b>位移 M₃ᵀ·τ，
     *     <b>不得再叠加 Rᵀ</b>；τ 从 (τ_A, τ_B) 预测本帧值；</li>
     * <li><b>源 3：legacy 公式</b>——复刻 bobView 的视图空间平移，经 Rᵀ 转世界。</li>
     * </ol>
     * 门内画面运动 = 逐点重投影几何真值（无任何阻尼/钳制）：贴门内容晃动 ≈ 门框
     * 幅度、深处按 1/(D+z) 视差衰减、相对门框反向滑动——与原版玻璃窗逐像素一致。
     */
    private static Vec3 effectiveEyePos(CameraRenderState camera) {
        Vector3f worldDisp = null;

        // ---- 源 0/1：投影快照（视图空间）+ 一帧预测 ----
        // 驱动点在 GameRenderer.render HEAD：实时读 == 上帧主投影 == 缓存 A，两者等价，
        // 从 (A, B) 外推本帧值；实时读若与缓存不同（未来驱动点改动）则视为更新鲜，直接用。
        float[] baseA = null, baseB = null;
        float[] live = snapshotLiveProjection();
        if (live != null && extractBobFromSnap(live) != null) {
            baseA = live;
            baseB = (snapHistoryDepth >= 2 && projSnapStamp - projSnapPrevStamp == 1
                    && snapEquals(live, MAIN_PROJ_SNAP)) ? MAIN_PROJ_SNAP_PREV : null;
        } else if (projectionCaptured) {
            baseA = MAIN_PROJ_SNAP;
            baseB = (snapHistoryDepth >= 2 && projSnapStamp - projSnapPrevStamp == 1) ? MAIN_PROJ_SNAP_PREV : null;
        }
        if (baseA != null) {
            Vector3f t = usableBob(extractBobFromSnap(predictSnap(baseA, baseB)));
            if (t != null) {
                worldDisp = viewToWorldDisplacement(t, camera);
            } else {
                // 实时读 + 缓存都没给出 bob：buffer 里大概率不是含 bob 的主投影
                // （GUI 正交残留 / 折入结构与假设不符）——落下一源，但不再静默
                warnOnce("portal bob: projection source yielded no bob, falling back to pose/legacy");
            }
        }
        // ---- 源 2：MAIN_POSE 平移列（世界位移）+ 一帧预测 ----
        if (worldDisp == null && poseCaptured) {
            Vector3f tauB = (poseHistoryDepth >= 2 && poseTauStamp - poseTauPrevStamp == 1) ? POSE_TAU_B : null;
            worldDisp = usableBob(mainPoseWorldDisp(predictVector(POSE_TAU_A, tauB)));
        }
        // ---- 源 3：legacy 公式（视图空间）→ Rᵀ 转世界 ----
        if (worldDisp == null) {
            Vector3f t = usableBob(legacyBobVector(camera));
            if (t != null) worldDisp = viewToWorldDisplacement(t, camera);
        }

        if (worldDisp == null) {
            boolean bobExpected = Minecraft.getInstance().options.bobView().get()
                    && camera.entityRenderState != null && camera.entityRenderState.isPlayer;
            if (bobExpected && (projectionCaptured || poseCaptured)) {
                // 开着 bobView 却四级源皆空：不是"无需补偿"，是补偿链路断了——不再静默
                warnOnce("portal bob: bobView is on but no source yielded t_bob, compensation disabled");
            }
            return camera.pos;
        }
        return new Vec3(camera.pos.x - worldDisp.x, camera.pos.y - worldDisp.y, camera.pos.z - worldDisp.z);
    }

    /**
     * 源 0/1 共用：从投影快照 {@code {M[0][0], M[1][1], M[0][3], M[1][3], M[3][3]}} 反解
     * <b>视图空间</b> t_bob（调用方负责 Rᵀ 转世界）。
     *
     * <p>vanilla 把视图空间 bob 平移右乘折进投影：P_bob = P·T(t_bob) ⇒ 第 4 列 =
     * {@code (M[0][0]·t_x, M[1][1]·t_y, M[2][2]·t_z + M[2][3], −t_z)}，故
     * {@code t_x = M[0][3]/M[0][0]、t_y = M[1][3]/M[1][1]、t_z = −M[3][3]}——
     * 无需知道 fov/near/far，对标准与 reversed-z 透视均成立。
     *
     * <p>结构校验（不过则返回 null，由调用方贯通到下一源）：
     * |M[0][0]|、|M[1][1]| 非退化；|t_z| ≤ 1e-2（bobView 只平移 x/y，M[3][3] 上有值
     * 说明折入结构不符——GUI 正交矩阵 M[3][3]=1 会被这一条拦下）。
     */
    private static Vector3f extractBobFromSnap(float[] s) {
        if (s == null) return null;
        float m00 = s[0], m11 = s[1];
        if (Mth.abs(m00) < 1.0e-5f || Mth.abs(m11) < 1.0e-5f) return null;
        float tx = s[2] / m00;
        float ty = s[3] / m11;
        float tz = -s[4];
        if (Mth.abs(tz) > 1.0e-2f) return null;   // z 上有平移 = 非 P·T 折入（GUI 正交等），弃用
        return new Vector3f(tx, ty, 0.0f);
    }

    /** 提取结果有效性：null / 零（该源无 bob）/ 超幅（结构不符）一律返回 null，调用方贯通到下一源。 */
    private static Vector3f usableBob(Vector3f t) {
        if (t == null) return null;
        float len2 = t.lengthSquared();
        if (len2 <= 1.0e-8f || len2 > 1.0f) return null;
        return t;
    }

    /** 视图空间位移 → 世界空间位移：viewRotationMatrix 的 3x3 是 world→view 旋转，转置即其逆。 */
    private static Vector3f viewToWorldDisplacement(Vector3f tView, CameraRenderState camera) {
        SCRATCH_ROT3.set(camera.viewRotationMatrix).transpose().transform(tView);
        return tView;
    }

    /**
     * 源 0：离屏 pass 开头对当前 RenderSystem 投影 buffer 做实时快照。驱动点在
     * GameRenderer.render HEAD，buffer 要么是上帧主投影遗留（→ 与缓存等价，走预测），
     * 要么是 GUI 正交残留（→ 被 t_z 校验拦下落缓存源）。
     */
    private static float[] snapshotLiveProjection() {
        return snapshotProjection(RenderSystem.getProjectionMatrixBuffer());
    }

    /**
     * 源 2 核心：pose 的仿射分解 {@code pose·v = M₃·v + τ}（M₃ = 左上 3x3，τ = 平移列）
     * 是普适的——无论 vanilla 以何种顺序把 bob 合成进 pose，等效相机的世界位移
     * 都恒等于 {@code M₃ᵀ·τ}。本方法直接返回<b>世界空间位移</b>，
     * 调用方<b>不得</b>再叠加 viewRotationMatrixᵀ（旧代码在这里多转了一次 →
     * 补偿方向错误 → 源 2 生效时门内依然乱晃且无 warn）。
     */
    private static Vector3f mainPoseWorldDisp(Vector3f tau) {
        new Matrix3f(MAIN_POSE).transpose().transform(tau);
        return tau;
    }

    /**
     * 源 3（兜底）：复刻 bobView 公式，产出<b>视图空间</b>平移（调用方负责 Rᵀ 转世界）。
     * entityRenderState.bob / backwardsInterpolatedWalkDistance 在非 DEV 环境下
     * 可能读到 0/脏值（补偿静默失效的根源），只作为最后手段。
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

    /** 两份快照是否实质相同（实时读 == 缓存 A 时走历史预测，不同则视为更新鲜直接用）。 */
    private static boolean snapEquals(float[] a, float[] b) {
        for (int k = 0; k < 5; k++) {
            if (Mth.abs(a[k] - b[k]) > 1.0e-3f) return false;
        }
        return true;
    }

    /**
     * 投影快照一帧预测：{@code t_est = A + (A − B)·g}，{@code g = clamp(|A|/|B|, 0.5, 1.5)}。
     * 急停时 vanilla 的 bob 幅度按几何速率衰减（walkAnimation.speed 每 tick 向 0 收敛），
     * 衰减比 ≈ |A|/|B| → 该增益下预测恰好命中下一帧值，消除「急停小晃」；
     * 稳态行走时 bob 向量模长恒在 [0.5b, b] 之间不归零，|A|/|B| ≈ 1±0.1 退化为线性外推
     * （误差二阶小量）。增益夹紧防起步/过零过冲。B 为 null（历史不足/隔帧）时原样返回 A。
     */
    private static float[] predictSnap(float[] a, float[] b) {
        if (b == null) return a;
        float la = Mth.sqrt(a[2] * a[2] + a[3] * a[3]);
        float lb = Mth.sqrt(b[2] * b[2] + b[3] * b[3]);
        if (lb < 1.0e-6f) return a;
        float g = Mth.clamp(la / lb, 0.5f, 1.5f);
        float[] out = new float[5];
        System.arraycopy(a, 0, out, 0, 5);
        out[2] = a[2] + (a[2] - b[2]) * g;
        out[3] = a[3] + (a[3] - b[3]) * g;
        return out;
    }

    /** 同 {@link #predictSnap}，作用于 pose 平移列向量。返回新向量，不改动历史静态量。 */
    private static Vector3f predictVector(Vector3f a, Vector3f b) {
        if (b == null) return new Vector3f(a);
        float la = a.length();
        float lb = b.length();
        if (lb < 1.0e-6f) return new Vector3f(a);
        float g = Mth.clamp(la / lb, 0.5f, 1.5f);
        return new Vector3f(
                a.x + (a.x - b.x) * g,
                a.y + (a.y - b.y) * g,
                a.z + (a.z - b.z) * g);
    }

    public void renderPortalQuad(RenderPass pass) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        var projection = RenderSystem.getProjectionMatrixBuffer();
        if (projection != null) {
            pass.setUniform("Projection", projection);
            captureMainProjection(projection);   // 抓 CPU 副本：下一帧离屏 bob 补偿的缓存源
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
                entry.remoteHole.tr(),
                entry.remoteHole.tl(),
                entry.remoteHole.bl(),
                entry.remoteHole.br()
        };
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