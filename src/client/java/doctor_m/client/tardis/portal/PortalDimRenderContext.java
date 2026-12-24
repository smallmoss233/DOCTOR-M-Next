package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import doctor_m.client.mixin.accessor.CameraAccessor;
import doctor_m.client.mixin.accessor.ClientLevelAccessor;
import doctor_m.client.mixin.accessor.GameRendererAccessor;
import doctor_m.client.mixin.accessor.LevelRendererAccessor;
import doctor_m.client.mixin.accessor.MinecraftAccessor;
import doctor_m.client.tardis.stp.StpClientState;
import doctor_m.tardis.stp.StpConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * per-维度 vanilla 渲染上下文：把「提取 → 状态 → 绘制」管线整个再实例化一份，
 * 对着 prepared ClientLevel 跑，输出进门户 FBO。
 *
 * <p><b>时序契约</b>：本 pass 挂在 GameRenderer.extract HEAD，蹭脏共享
 * dispatcher / GlobalSettingsUniform / 投影 / fog 槽——vanilla 主流程随后全量重写，
 * 无需恢复。唯一例外是全局 {@code mc.particleEngine}（extractor 粒子段写死读它），
 * extract 窗口内临时换成池引擎，见 {@link #render}。
 * 读取的主相机 state 是上一帧的（裁剪滞后 1 帧，无感）。
 *
 * <p><b>隔离契约</b>：
 * <ul>
 * <li>levelRenderState —— 构造器烘进的是共享 state，accessor 覆写成独立实例；</li>
 * <li>ClientLevel.levelExtractor —— 脏标记路由过户到 extractor2，
 * <b>可逆</b>：vanilla 原值存 {@code vanillaExtractor}，{@link #close} 归还。
 * prepared level 会被 STP 提升为 mc.level，不还则主视角 section 全空；</li>
 * <li>资源池 / 雾 / 投影 UBO —— 全维度共享一份：产物都在 render() 内同步消费，
 * 无交叉窗口；帧间轮转由 {@link #endFrameAll} 每帧一次管理，close() 不碰；</li>
 * <li>lr2 的 viewArea —— invalidateCompiledGeometry 入口，随 extractor.setLevel 管。</li>
 * </ul>
 *
 * <p><b>雾不变量</b>：vanilla 靠「fog end ≤ 渲染距离」埋住天空暗盘；门内区块只有
 * 预加载半径那么大，雾按客户端渲染距离算会先截断后雾化 → 门内黑带。
 * 本类把雾 end 夹到预加载半径以内，地形边缘永远先淡成雾色再截断。
 *
 * <p><b>拓扑假设（性能边界）</b>：每帧每个对侧维度至多一扇门请求。若未来多门
 * 引用同一维度，成本按门数线性增长（正确性不受影响），届时应在
 * PortalViewManager 侧按维度去重——那是调度层的职责，本类不做。
 *
 * <p><b>内存闸门契约</b>：{@link #obtain} 新建（整套 LevelRenderer + Extractor，
 * 主机侧大额分配）受闸门约束，干旱期返回 null 走冻结显示；复用不受限。
 * {@link #render} 入口再设一道——framegraph acquire（→ vkCreateImage）是历史
 * 崩溃现场，闸门必须离现场越近越好。
 *
 * <p><b>SkyRenderer target 契约</b>：SkyRenderer 构造时抓 {@code gameRenderer.mainRenderTarget()}
 * 对象引用，每次 render 动态调 {@code getColorTextureView()}。FBO 空闲销毁后重建 = 新
 * RenderTarget 对象，旧对象视图为 null → NPE。本类 {@link #lastRenderTarget} 追踪 target
 * 对象身份，换对象就无条件重置 SkyRenderer（{@link LevelRendererAccessor#doctor_m$setSkyRenderer}）。
 *
 * <p><b>线程契约</b>：所有状态仅客户端主线程访问。CONTEXTS 用
 * ConcurrentHashMap 只是给「维度切换错峰钩子」未来可能异步化留的零成本保险。
 */
public final class PortalDimRenderContext {

    // 全维度共享的帧级资源：安全性论证见类头隔离契约
    private static final CrossFrameResourcePool SHARED_POOL = new CrossFrameResourcePool(2);
    private static final FogRenderer SHARED_FOG = new FogRenderer();
    private static final ProjectionMatrixBuffer SHARED_PROJECTION = new ProjectionMatrixBuffer("Tardis Portal Projection");
    private static final Map<ResourceKey<Level>, PortalDimRenderContext> CONTEXTS = new ConcurrentHashMap<>();

    /** STP 预加载半径（chunk）。门内世界的「渲染距离」；若预加载半径有配置项，改为读配置 */
    private static final int PORTAL_CHUNK_RADIUS = 8;
    private static final float LOADED_RADIUS = PORTAL_CHUNK_RADIUS * 16.0F;
    /** 雾带钉在加载半径末端：中近景通透，地形边缘先雾化再截断 */
    private static final float FOG_START_FACTOR = 0.88F;
    private static final float FOG_END_FACTOR = 0.99F;

    /** 池条目没了（过期 / 穿门消耗）→ 上下文跟着走 */
    public static void retainOnlyLive() {
        CONTEXTS.entrySet().removeIf(e -> {
            if (StpClientState.portalLevelFor(e.getKey().identifier()) != null) return false;
            e.getValue().close();
            return true;
        });
    }

    /**
     * 立刻弃掉指定维度的上下文，不等 retainOnlyLive 或池过期。
     * 调用方：consumePreparedLevel 交接前（close 内含 extractor 归还，必须同步跑在
     * 交接路径上）；维度切换错峰钩子（峰值窗口放血）。释放永远允许，不受闸门约束。
     */
    public static void closeFor(ResourceKey<Level> key) {
        PortalDimRenderContext ctx = CONTEXTS.remove(key);
        if (ctx != null) ctx.close();
    }

    /**
     * 每帧一次（renderOffscreenPass 末尾）：共享池代际轮转 + fog UBO 环复位。
     * 绝不能每门调一次——代际转太快会销毁仍在飞行中的帧资源。
     * 干旱帧照常调用：干旱前获取的帧资源按正常节奏释放，这正是放血。
     */
    public static void endFrameAll() {
        SHARED_POOL.endFrame();
        SHARED_FOG.endFrame();
    }

    /** 复用既有实例零分配；新建过闸门。@return null = 干旱期拒绝新建 */
    public static PortalDimRenderContext obtain(ClientLevel prepared) {
        ResourceKey<Level> key = prepared.dimension();
        PortalDimRenderContext ctx = CONTEXTS.get(key);
        if (ctx != null && ctx.level != prepared) {
            // 池换血（同维度重建）→ 旧上下文钉着已换掉的 ClientLevel，先关掉放血
            ctx.close();
            CONTEXTS.remove(key);
            ctx = null;
        }
        if (ctx != null) return ctx;
        if (!CommitGate.allowHeavyWork()) return null;
        ctx = new PortalDimRenderContext(prepared);
        CONTEXTS.put(key, ctx);
        return ctx;
    }

    // ---- 实例 ----
    final ClientLevel level;
    final LevelRenderer levelRenderer;      // lr2
    final LevelExtractor extractor;         // extractor2
    final LevelRenderState renderState;     // state2
    final Camera camera;                    // cam2
    private int lastWidth = -1, lastHeight = -1;
    /**
     * 上次用的 RenderTarget 对象引用。SkyRenderer 构造时抓的就是它，
     * FBO 空闲销毁后重建会换对象 → SkyRenderer 攥着旧对象 → getColorTextureView() 返回 null。
     * 换对象就必须重置 SkyRenderer。
     */
    private RenderTarget lastRenderTarget;
    private final LevelExtractor vanillaExtractor;

    /** getViewRotationMatrix 的复用槽：Frustum 构造即消费，读方（extract）返回前同步跑完，跨门复用安全 */
    private final Matrix4f scratchViewRot = new Matrix4f();

    private PortalDimRenderContext(ClientLevel prepared) {
        Minecraft mc = Minecraft.getInstance();
        this.level = prepared;
        this.renderState = new LevelRenderState();

        this.levelRenderer = new LevelRenderer(
                mc.getEntityRenderDispatcher(), mc.getBlockEntityRenderDispatcher(),
                mc.getModelManager(), mc.getTextureManager(), mc.getAtlasManager(),
                mc.getShaderManager(), mc.gameRenderer, 320, 240);
        ((LevelRendererAccessor) this.levelRenderer).doctor_m$setLevelRenderState(this.renderState);

        // 先建相机——invalidateCompiledGeometry 需要它做初始 reposition
        this.camera = new Camera();
        this.camera.setLevel(prepared);
        this.camera.setEntity(mc.player);
        ((CameraAccessor) this.camera).doctor_m$setInitialized(true);

        this.levelRenderer.invalidateCompiledGeometry(prepared, mc.options, this.camera, mc.getBlockColors());

        this.extractor = new LevelExtractor(mc, this.renderState, this.levelRenderer);
        this.extractor.setLevel(prepared);
        this.extractor.allChanged();

        // 脏标记路由过户（可逆：close() 归还 vanillaExtractor）
        this.vanillaExtractor = ((ClientLevelAccessor) prepared).doctor_m$getLevelExtractor();
        ((ClientLevelAccessor) prepared).doctor_m$setLevelExtractor(this.extractor);
    }

    /**
     * 单帧渲染进门户 FBO。
     *
     * <p>调用契约：调用方必须先调 {@link CommitGate#beginFrame()}（每帧一次），
     * 入口保险带读的是推进后的状态。
     *
     * <p>视锥有效性保险带：{@code frustum.valid=false} 时投影矩阵是单位阵占位，
     * 喂给 vanilla Frustum 会让 offsetToFullyIncludeCameraCube 迭代永不收敛 →
     * 渲染线程活锁（RUNNABLE 空转、无异常无日志）。矩阵有三个消费点
     * （剔除锥 / cs.projectionMatrix / 投影 UBO），入口拦一次全覆盖。
     *
     * @return false = 闸门拒绘或视锥无效；调用方保持冻结显示（quadVp 不更新，
     *         与上帧 FBO 自洽）。所有保险带都在状态改写之前早退。
     */
    public boolean render(PortalCamera portalCam, PortalCamera.Frustum frustum, RenderTarget target, int width, int height, CameraRenderState mainCamera) {
        if (!CommitGate.allowHeavyWork()) return false;
        if (frustum == null || !frustum.valid) return false;
        if (!isProjectionReasonable(frustum.projectionMatrix)) return false;
        if (!isVecFinite(portalCam.position)) return false;

        boolean hadViewsBefore = target != null && hasViews(target);
        if (!ensureTargetBuffers(target, width, height)) return false;
        boolean targetRebuilt = !hadViewsBefore;

        boolean targetChanged = (this.lastRenderTarget != target);
        this.lastRenderTarget = target;

        Minecraft mc = Minecraft.getInstance();
        var deltaTracker = mc.getDeltaTracker();
        float partialTick = deltaTracker.getGameTimeDeltaPartialTick(true);

        boolean sizeChanged = (width != lastWidth || height != lastHeight);
        if (sizeChanged) {
            lastWidth = width;
            lastHeight = height;
            this.levelRenderer.resize(width, height);
        }
        if (sizeChanged || targetRebuilt || targetChanged) {
            ((LevelRendererAccessor) this.levelRenderer).doctor_m$setSkyRenderer(null);
        }

        // ---- 1. 相机位姿 ----
        Vec3 fwd = portalCam.forward;
        float xRot = (float) -Math.toDegrees(Math.asin(Mth.clamp((float) fwd.y, -1f, 1f)));
        float yRot = (float) Math.toDegrees(Math.atan2(-fwd.x, fwd.z));
        CameraAccessor camAcc = (CameraAccessor) this.camera;
        camAcc.doctor_m$setPosition(portalCam.position.x, portalCam.position.y, portalCam.position.z);
        camAcc.doctor_m$setRotation(yRot, xRot);
        camAcc.doctor_m$setDepthFar(mainCamera.depthFar);
        this.camera.tick();
        camAcc.doctor_m$getProjection().setupPerspective(
                0.05F, mainCamera.depthFar, mc.options.fov().get().floatValue(), width, height);

        // ---- 1.5 剔除锥：extract 前 ----
        Matrix4f viewRot = this.camera.getViewRotationMatrix(this.scratchViewRot);
        Frustum cull = new Frustum(viewRot, frustum.projectionMatrix);
        cull.prepare(portalCam.position.x, portalCam.position.y, portalCam.position.z);
        camAcc.doctor_m$setCullFrustum(cull);

        PortalPassContext.push();
        try {
            // ---- 2. 提取 ----
            this.camera.extractRenderState(this.renderState.cameraRenderState, deltaTracker);

            // extractor 粒子段写死读全局 mc.particleEngine：窗口内换成池引擎，
            // 主引擎全程不被门户 pass 触碰，同帧主粒子提取才不空
            ParticleEngine poolEngine = StpClientState.poolParticleEngineFor(this.level);
            ParticleEngine savedEngine = mc.particleEngine;
            if (poolEngine != null) {
                ((MinecraftAccessor) mc).doctor_m$setParticleEngine(poolEngine);
            }
            try {
                this.extractor.extract(deltaTracker, this.camera, partialTick);
            } finally {
                if (poolEngine != null) {
                    ((MinecraftAccessor) mc).doctor_m$setParticleEngine(savedEngine);
                }
            }

            // ---- 3. extract 后只覆写投影（oblique 近平面钉在门洞上）----
            CameraRenderState cs = this.renderState.cameraRenderState;
            cs.projectionMatrix.set(frustum.projectionMatrix);

            // ---- 4. 雾 ----
            cs.fogType = this.camera.getFluidInCamera();
            cs.fogData = SHARED_FOG.setupFog(this.camera, mc.options.getEffectiveRenderDistance(), deltaTracker, 0.0F, this.level);
            // 流体雾例外：水下/岩浆雾是 vanilla 短距雾，别覆盖
            if (cs.fogType == FogType.NONE) {
                cs.fogData.environmentalStart = LOADED_RADIUS * FOG_START_FACTOR;
                cs.fogData.environmentalEnd = LOADED_RADIUS * FOG_END_FACTOR;
            }
            // TARDIS 维度兜底：室内暗色 + 远距淡出
            if (this.level.dimension().identifier().getPath().contains("tardis")) {
                cs.fogData.color.set(0.1f, 0.1f, 0.15f, 1.0f);
                if (cs.fogType == FogType.NONE) {
                    cs.fogData.environmentalStart = LOADED_RADIUS * FOG_START_FACTOR;
                    cs.fogData.environmentalEnd = LOADED_RADIUS;
                }
            }

            // ---- 5. 全局槽写门户值（主流程随后全量重写）----
            long dayTime = StpClientState.dayTimeFor(this.level.dimension().identifier());
            if (dayTime < 0) dayTime = this.level.getGameTime();
            ((GameRendererAccessor) mc.gameRenderer).doctor_m$getGlobalSettingsUniform().update(
                    width, height, 0.75D, dayTime, partialTick, 0, portalCam.position, false);

            // ---- 6. 绘制：窗口内读到的投影就是门户矩阵 ----
            SHARED_FOG.updateBuffer(cs.fogData);
            GpuBufferSlice terrainFog = SHARED_FOG.getBuffer(FogRenderer.FogMode.WORLD);
            RenderSystem.setShaderFog(terrainFog);
            PortalTarget.push(target);
            try {
                RenderSystem.setProjectionMatrix(
                        SHARED_PROJECTION.getBuffer(frustum.projectionMatrix), ProjectionType.PERSPECTIVE);
                this.levelRenderer.render(
                        SHARED_POOL, false, cs, terrainFog, cs.fogData.color, true, false);
            } finally {
                PortalTarget.pop();
            }
        } finally {
            PortalPassContext.pop();
        }
        return true;
    }

    /** m00/m11 上限 1e7：m00 = 2·near/spanW，远距离时 near 可达 1000+，
     * 正常视锥也会超 1000（原阈值会把远处门景误判为退化）。1e7 对应视锥角
     * 2e-7 rad，仍是针尖量级，正常场景不触发 */
    private static boolean isProjectionReasonable(Matrix4f m) {
        if (m == null || !isFinite(m)) return false;
        return Math.abs(m.m00()) < 1.0e7f && Math.abs(m.m11()) < 1.0e7f;
    }

    private static boolean isFinite(Matrix4f m) {
        return Float.isFinite(m.m00()) && Float.isFinite(m.m01()) && Float.isFinite(m.m02()) && Float.isFinite(m.m03())
                && Float.isFinite(m.m10()) && Float.isFinite(m.m11()) && Float.isFinite(m.m12()) && Float.isFinite(m.m13())
                && Float.isFinite(m.m20()) && Float.isFinite(m.m21()) && Float.isFinite(m.m22()) && Float.isFinite(m.m23())
                && Float.isFinite(m.m30()) && Float.isFinite(m.m31()) && Float.isFinite(m.m32()) && Float.isFinite(m.m33());
    }

    private static boolean isVecFinite(Vec3 v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    private void close() {
        // 共享池 / 雾 / 投影 UBO 不在这里关——进程级存活，同 vanilla 那套
        try {
            if (((ClientLevelAccessor) this.level).doctor_m$getLevelExtractor() == this.extractor) {
                ((ClientLevelAccessor) this.level).doctor_m$setLevelExtractor(this.vanillaExtractor);
            }
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: failed to restore vanilla extractor on {}",
                    this.level.dimension().identifier(), t);
        }

        try {
            this.levelRenderer.close();
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: levelRenderer.close failed", t);
        }
        try {
            ((LevelRendererAccessor) this.levelRenderer).doctor_m$setSkyRenderer(null);
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: failed to drop sky renderer", t);
        }
        this.lastRenderTarget = null;
    }

    /** 上次目标无效告警时刻——每秒最多一条，避免每帧刷屏 */
    private static volatile long lastBadTargetWarnMs;

    /**
     * 目标保险带：颜色/深度纹理 view 为 null 就别喂 LevelRenderer——帧图 importExternal 把 null 原样导进去，
     * SkyRenderer 第一个 createRenderPass 就 NPE（"colorTexture is null"，天空只是第一个摸它的）。
     * 没纹理 = 0 尺寸 / 销毁后没重建 / 分配失败：先按当前尺寸重建一次，还不行就本帧不渲（调用方保持冻结显示）。
     */
    private static boolean ensureTargetBuffers(RenderTarget target, int width, int height) {
        if (target == null || width <= 0 || height <= 0) return false;
        if (hasViews(target)) return true;
        long now = System.currentTimeMillis();
        if (now - lastBadTargetWarnMs > 1000L) {
            lastBadTargetWarnMs = now;
            StpConfig.warn("portal target has no texture views ({}x{}), rebuilding", width, height);
        }
        try {
            target.resize(width, height);
        } catch (RuntimeException t) {
            return false;
        }
        return hasViews(target);
    }

    private static boolean hasViews(RenderTarget target) {
        return target.getColorTextureView() != null && (!target.hasDepth() || target.getDepthTextureView() != null);
    }
}