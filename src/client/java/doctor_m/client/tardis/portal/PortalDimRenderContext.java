package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import doctor_m.client.mixin.accessor.*;
import doctor_m.client.tardis.stp.StpClientState;
import doctor_m.tardis.stp.StpConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributeProbe;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * per-维度 vanilla 渲染上下文：对 prepared ClientLevel 再跑一遍「提取 → 状态 → 绘制」，输出进门户 FBO。
 *
 * <ul>
 * <li>时序：GameRenderer.render HEAD；蹭脏共享 dispatcher / GlobalSettingsUniform / 投影 / fog 槽，
 * vanilla 主流程随后全量重写。唯一例外是全局 mc.particleEngine，extract 窗口内临时换成池引擎。</li>
 * <li>隔离：levelRenderState 独立实例；ClientLevel.levelExtractor 过户到本 extractor，可逆（{@link #close} 归还）。
 * 资源池 / 雾 / 投影 UBO 全维度共享，产物都在 render() 内同步消费。</li>
 * <li>天气回填：prepared level 不跑 tick()，雨/雷与天光亮度手动刷；必须在 camera.tick() 之前刷——
 * 探针在 tick 里采样，晚刷会读到上一 tick 的缓存（雨天光照/雾滞后一帧）。</li>
 * <li>光照贴图：本类持独立 Lightmap + 自养 EnvironmentAttributeProbe，按门户位置取群系/环境属性
 * （{@link #bakeLightmap}）；绑定靠 GameRendererMixin 拦 lightmap() / levelLightmap()。</li>
 * <li>雾：门内区块只有预加载半径那么大，拿玩家视距算会先截断后雾化（黑带），池半径当视距。</li>
 * <li>闸门：obtain 新建受闸门约束；真正要拦的是 ensureTargetBuffers 的纹理分配。</li>
 * <li>SkyRenderer：构造时抓 mainRenderTarget() 的 <b>对象引用</b>，颜色/深度视图是 render() 里每帧现取的
 * ——所以同一个对象 resize 不需要重建，只有对象被替换（FBO destroy 后新建）才重置。★ 旧版把
 * sizeChanged 也算进重建条件，移动时每跨一个 256px 档位就全量重建一次（1500 星 + 8 个 GpuBuffer），
 * 表现为门内天空随移动闪烁。</li>
 * <li>云参数：vanilla 云 pass 只读本类这份独立 LevelRenderState 的 cloudColor / cloudHeight，不读 mc.level。
 * LevelExtractor.extract 会按「门户相机探针的 CLOUD_COLOR/CLOUD_HEIGHT」填；prepared level 的环境属性里
 * 没有云（TARDIS/自建维度）才留下 alpha 0，此时按目标维度兜底。</li>
 * <li>★ 云纹理：{@code CloudRenderer extends SimplePreparableReloadListener}，clouds.png 只在 apply() 里解析
 * 并赋给 texture，而 apply() 只由 ResourceManager 的 reload 流程触发。门户的 LevelRenderer 是 new 出来的，
 * 从未注册进 reload 监听器 → texture 恒 null → prepare()/render() 首行就 return，云永远不画。
 * 由 {@link #syncCloudTexture()} 每帧共享主渲染器已加载好的不可变 TextureData。</li>
 * <li>endFrame：vanilla 每帧在 GameRenderer.render 末尾调一次 levelRenderer.endFrame()——CloudRenderer 的 UBO
 * 轮转（UTB 轮转在 prepare 的重建分支里，与此无关）、occlusion graph、world border、weather 各自 endFrame。
 * 门户的 LevelRenderer 从建立起没人调过，由 {@link #endFrameAll()} 每帧补一次。</li>
 * <li>线程：所有状态仅客户端主线程访问；CONTEXTS 用 ConcurrentHashMap 只是给未来异步化留的保险。</li>
 * </ul>
 */
public final class PortalDimRenderContext {

    /** 全维度共享的帧级资源：产物都在 render() 内同步消费，无交叉窗口 */
    private static final CrossFrameResourcePool SHARED_POOL = new CrossFrameResourcePool(2);
    private static final FogRenderer SHARED_FOG = new FogRenderer();
    private static final ProjectionMatrixBuffer SHARED_PROJECTION = new ProjectionMatrixBuffer("Tardis Portal Projection");
    private static final Map<ResourceKey<Level>, PortalDimRenderContext> CONTEXTS = new ConcurrentHashMap<>();

    /** 门内「视距」= 预加载半径（chunk）；有配置项的话改为读配置 */
    private static final int PORTAL_CHUNK_RADIUS = 8;
    private static final float LOADED_RADIUS = PORTAL_CHUNK_RADIUS * 16.0F;
    /** vanilla 远平面正好压在视距×16 上，收 1% 让雾在预载边界前合拢 */
    private static final float FOG_END_FACTOR = 0.99F;
    /** TARDIS 内饰雾起点 */
    private static final float FOG_START_FACTOR = 0.88F;

    /** 池条目没了（过期 / 穿门消耗）→ 上下文跟着走 */
    public static void retainOnlyLive() {
        CONTEXTS.entrySet().removeIf(e -> {
            if (StpClientState.portalLevelFor(e.getKey().identifier()) != null) return false;
            e.getValue().close();
            return true;
        });
    }

    /** 立刻弃掉指定维度的上下文，不等池过期（close 内含 extractor 归还，必须同步跑在交接路径上）。 */
    public static void closeFor(ResourceKey<Level> key) {
        PortalDimRenderContext ctx = CONTEXTS.remove(key);
        if (ctx != null) ctx.close();
    }

    /** 每帧一次（renderOffscreenPass 末尾）：共享池代际轮转 + fog UBO 环复位 + ★ 各上下文 endFrame 补课。 */
    public static void endFrameAll() {
        SHARED_POOL.endFrame();
        SHARED_FOG.endFrame();
        for (PortalDimRenderContext ctx : CONTEXTS.values()) {
            if (ctx.renderedThisFrame) {
                ctx.renderedThisFrame = false;
                try {
                    ctx.levelRenderer.endFrame(); // ★ vanilla 每帧一次，门户一直欠着
                } catch (Throwable t) {
                    StpConfig.warn("portal ctx endFrame failed", t);
                }
            }
        }
    }

    /** 复用零分配；新建过闸门。@return null = 干旱期拒绝新建 */
    public static PortalDimRenderContext obtain(ClientLevel prepared) {
        ResourceKey<Level> key = prepared.dimension();
        PortalDimRenderContext ctx = CONTEXTS.get(key);
        if (ctx != null && ctx.level != prepared) { // 池换血（同维度重建）→ 旧上下文钉着已换掉的 ClientLevel，先关掉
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
    final LevelRenderer levelRenderer; // lr2
    final LevelExtractor extractor; // extractor2
    final LevelRenderState renderState; // state2
    final Camera camera; // cam2
    /** 门户自己的 16×16 光照贴图（独立 GpuTexture，在 obtain 的闸门之下分配） */
    final Lightmap lightmap;
    /** 按 prepared level 提取的光照因子 */
    final LightmapRenderState lightmapState;
    /** 复用 vanilla 的提取逻辑；独立实例——内部缓存若两套 level 共用会互相打架 */
    final LightmapRenderStateExtractor lightmapExtractor;
    /** ★ 门户自养的环境属性探针：提取器经 CameraMixin 读它，主相机不必被劫持 */
    private final EnvironmentAttributeProbe attributeProbe = new EnvironmentAttributeProbe();

    private int lastWidth = -1, lastHeight = -1;
    /** 上次用的 RenderTarget 对象引用：SkyRenderer 构造时抓的就是它，对象被替换后必须重置 */
    private RenderTarget lastRenderTarget;
    /** vanilla 原始 extractor，close() 归还 */
    private final LevelExtractor vanillaExtractor;
    /** getViewRotationMatrix 的复用槽：Frustum 构造即消费，读方返回前同步跑完 */
    private final Matrix4f scratchViewRot = new Matrix4f();
    /** ★ 本帧是否渲染过，供 endFrameAll() 决定要不要补 endFrame */
    private boolean renderedThisFrame;
    /** ★ 上次同步进来的云纹理对象：同一个实例就不重复写，避免每帧 markForRebuild */
    private CloudRenderer.TextureData lastCloudTexture;

    private PortalDimRenderContext(ClientLevel prepared) {
        Minecraft mc = Minecraft.getInstance();
        this.level = prepared;
        this.renderState = new LevelRenderState();
        // ★ 门户渲染器自己管 SkyRenderer 生命周期，别让 vanilla 的窗口 resize 标志触发每帧重建
        this.renderState.shouldResetSkyRenderer = false;
        this.levelRenderer = new LevelRenderer(
                mc.getEntityRenderDispatcher(),
                mc.getBlockEntityRenderDispatcher(),
                mc.getModelManager(),
                mc.getTextureManager(),
                mc.getAtlasManager(),
                mc.getShaderManager(),
                mc.gameRenderer,
                320, 240);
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
        // 光照贴图三件套：纹理 / 因子 / 提取器
        this.lightmap = new Lightmap();
        this.lightmapState = new LightmapRenderState();
        this.lightmapExtractor = new LightmapRenderStateExtractor(mc.gameRenderer, mc);
    }

    /**
     * 单帧渲染进门户 FBO。调用方必须先调 {@link CommitGate#beginFrame()}（每帧一次）。
     *
     * @return false = 目标缓冲不可用或视锥无效，调用方保持冻结显示（quadVp 不更新，与上帧 FBO 自洽）。
     * frustum.valid=false 时投影矩阵是单位阵占位，喂给 vanilla Frustum 会让 offsetToFullyIncludeCameraCube
     * 迭代永不收敛（渲染线程活锁，无异常无日志）；矩阵有三个消费点（剔除锥 / cs.projectionMatrix / 投影 UBO），
     * 入口拦一次全覆盖。
     */
    public boolean render(PortalCamera portalCam, PortalCamera.Frustum frustum, RenderTarget target, int width, int height, CameraRenderState mainCamera) {
        if (frustum == null || !frustum.valid) return false;
        if (!isProjectionReasonable(frustum.projectionMatrix)) return false;
        if (!isVecFinite(portalCam.position)) return false;
        if (!ensureTargetBuffers(target, width, height)) return false;

        boolean targetChanged = (this.lastRenderTarget != target); // ★ 唯一需要重建 SkyRenderer 的情形
        this.lastRenderTarget = target;

        Minecraft mc = Minecraft.getInstance();
        var deltaTracker = mc.getDeltaTracker();
        float partialTick = deltaTracker.getGameTimeDeltaPartialTick(true);

        boolean sizeChanged = (width != lastWidth || height != lastHeight);
        if (sizeChanged) {
            lastWidth = width;
            lastHeight = height;
            this.levelRenderer.resize(width, height); // 只重设 entityOutlineTarget / occlusion graph
        }
        // ★ 尺寸变化不再重置：SkyRenderer 只抓 RenderTarget 对象，颜色/深度视图 render() 里现取，
        //   同对象 resize 后仍指向同一个对象，重建纯属浪费（1500 星 + 8 个 GpuBuffer + close 在飞的旧 buffer）
        if (targetChanged) {
            ((LevelRendererAccessor) this.levelRenderer).doctor_m$setSkyRenderer(null);
        }

        // ---- 1. ★ 天气回填：必须在 camera.tick() 之前 ----
        // 探针在 tick() 里采样；刷在 tick 之后的话，探针读到的是上一 tick 的缓存，
        // 雨派生的 SKY_LIGHT_FACTOR 会滞后一帧（门内雨雾/光照晚一拍）。
        Identifier dimId = this.level.dimension().identifier();
        this.level.setRainLevel(StpClientState.rainStrengthFor(dimId));
        this.level.setThunderLevel(StpClientState.thunderStrengthFor(dimId));
        this.level.updateSkyBrightness();
        this.level.environmentAttributes().invalidateTickCache();

        // ---- 1.2 相机位姿 ----
        Vec3 fwd = portalCam.forward;
        float xRot = (float) -Math.toDegrees(Math.asin(Mth.clamp((float) fwd.y, -1f, 1f)));
        float yRot = (float) Math.toDegrees(Math.atan2(-fwd.x, fwd.z));
        CameraAccessor camAcc = (CameraAccessor) this.camera;
        camAcc.doctor_m$setPosition(portalCam.position.x, portalCam.position.y, portalCam.position.z);
        camAcc.doctor_m$setRotation(yRot, xRot);
        camAcc.doctor_m$setDepthFar(mainCamera.depthFar);
        this.camera.tick(); // ★ 探针现在采的是刚失效过的缓存 → 用本 tick 的天气
        camAcc.doctor_m$getProjection().setupPerspective(
                0.05F, mainCamera.depthFar, mc.options.fov().get().floatValue(), width, height);

        // ---- 1.5 剔除锥：extract 前 ----
        Matrix4f viewRot = this.camera.getViewRotationMatrix(this.scratchViewRot);
        Frustum cull = new Frustum(viewRot, frustum.projectionMatrix);
        cull.prepare(portalCam.position.x, portalCam.position.y, portalCam.position.z);
        camAcc.doctor_m$setCullFrustum(cull);

        // PortalTarget 作用域从 extract 开到绘制结束：FrustumMixin 的 offset no-op、
        // mainRenderTarget() 重定向、lightmap() 重定向共用这段窗口
        try (PortalTarget.Scope ignored = PortalTarget.open(target, this.lightmap.getTextureView())) {

            // ---- 2. 提取 ----
            this.camera.extractRenderState(this.renderState.cameraRenderState, deltaTracker);
            // extractor 粒子段写死读全局 mc.particleEngine：窗口内换成池引擎，同帧主粒子提取才不空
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

            // ---- 2.5 ★ 云参数 ----
            // LevelExtractor.extract 已按「门户相机探针的 CLOUD_COLOR/CLOUD_HEIGHT」填过了；
            // 只有 prepared level 的环境属性里没有云（TARDIS/自建维度）才留下 alpha 0，此时按目标维度兜底。
            this.renderState.blockOutlineRenderState = null; // 主世界射线别画进门内
            int cloudColor = this.renderState.cloudColor;
            float cloudHeight = this.renderState.cloudHeight;
            if (ARGB.alpha(cloudColor) == 0) {
                boolean crossDim = (mc.level == null || mc.level.dimension() != this.level.dimension());
                boolean tardisInterior = this.level.dimension().identifier().getPath().contains("tardis");
                if (!crossDim) {
                    // 同维度：主状态就是本维度的，值最准
                    LevelRenderState mainState = mc.gameRenderer.gameRenderState().levelRenderState;
                    cloudColor = mainState.cloudColor;
                    cloudHeight = mainState.cloudHeight;
                } else if (!tardisInterior) {
                    // 跨维度且目标不是 TARDIS 内部 → 主世界兜底
                    cloudColor = ARGB.color(255, 255, 255, 255);
                    cloudHeight = 192.0F;
                }
                // 目标是 TARDIS 内部 → 保持 alpha 0，室内无云
            }
            this.renderState.cloudColor = cloudColor;
            this.renderState.cloudHeight = cloudHeight;
            this.renderState.shouldResetSkyRenderer = false; // 防御（extractor 每帧会覆写）

            // ---- 3. extract 后只覆写投影（近平面已由 Frustum 钉在门平面上）----
            CameraRenderState cs = this.renderState.cameraRenderState;
            cs.projectionMatrix.set(frustum.projectionMatrix);

            // ---- 4. 雾：池半径当视距，其余全按 vanilla ----
            cs.fogType = this.camera.getFluidInCamera();
            cs.fogData = SHARED_FOG.setupFog(this.camera, PORTAL_CHUNK_RADIUS, deltaTracker, 0.0F, this.level);
            if (cs.fogType == FogType.NONE) {
                // 雾尾不能越过预载边界，否则边界外的虚空先露出来。等比缩 start 保雾形不变。
                float cap = LOADED_RADIUS * FOG_END_FACTOR;
                if (cs.fogData.environmentalEnd > cap) {
                    float k = cap / cs.fogData.environmentalEnd;
                    cs.fogData.environmentalStart *= k;
                    cs.fogData.environmentalEnd = cap;
                }
            }
            // TARDIS 维度兜底：室内暗色 + 远距淡出（藏房间边界，不是天气）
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

            // ---- 5.5 光照贴图：必须在 levelRenderer.render 之前 ----
            this.bakeLightmap(portalCam.position);

            // ---- 6. 绘制：窗口内读到的投影就是门户矩阵 ----
            SHARED_FOG.updateBuffer(cs.fogData);
            GpuBufferSlice terrainFog = SHARED_FOG.getBuffer(FogRenderer.FogMode.WORLD);
            RenderSystem.setShaderFog(terrainFog);
            RenderSystem.setProjectionMatrix(
                    SHARED_PROJECTION.getBuffer(frustum.projectionMatrix), ProjectionType.PERSPECTIVE);

            this.syncCloudTexture(); // ★ 门户的 CloudRenderer 从没被 reload 过，texture 恒 null 就没云

            this.levelRenderer.render(
                    SHARED_POOL, false, cs, terrainFog, cs.fogData.color, true, false);
        }
        this.renderedThisFrame = true; // ★ 供 endFrameAll() 补 endFrame
        return true;
    }

    /**
     * ★ 云纹理同步（门内没云的唯一原因）。
     *
     * <p>{@code CloudRenderer extends SimplePreparableReloadListener}：clouds.png 只在 {@code apply()} 里解析
     * 并赋给 {@code texture}，而 {@code apply()} 只由 ResourceManager 的 reload 流程触发。门户的 LevelRenderer
     * 是 {@code new} 出来的，从未注册进 reload 监听器 → texture 恒 null → {@code prepare()} 首行就 return、
     * {@code quadCount} 恒 0、{@code render()} 也 return，云永远不画。
     *
     * <p>主 LevelRenderer 那份已经加载好；{@code TextureData} 是不可变 record（cells 数组只读），
     * 直接共享实例即可。每帧比对一次，F3+T / 换资源包后主纹理换成新对象，这里会自动跟上。
     */
    private void syncCloudTexture() {
        Minecraft mc = Minecraft.getInstance();
        CloudRenderer portalClouds =
                ((LevelRendererAccessor) this.levelRenderer).doctor_m$getCloudRenderer();
        CloudRenderer mainClouds =
                ((LevelRendererAccessor) mc.levelRenderer).doctor_m$getCloudRenderer();
        CloudRenderer.TextureData mainTex =
                ((CloudRendererAccessor) mainClouds).doctor_m$getTexture();
        if (mainTex == null || mainTex == this.lastCloudTexture) return; // 没加载 / 已同步过
        ((CloudRendererAccessor) portalClouds).doctor_m$setTexture(mainTex);
        portalClouds.markForRebuild(); // public，直接调
        this.lastCloudTexture = mainTex;
    }

    /**
     * 按 prepared level 烘光照贴图。
     *
     * <p>★ 不碰主相机：提取器写死读 {@code mainCamera().attributeProbe()}，这里由 CameraMixin 换成门户自养探针。
     * 探针喂 (prepared level, 门户位置)——不换位置，TARDIS 的暗天光色会被未加载区块回落出的 PLAINS
     * 默认白替代，门内泛白。夜视/黑暗/gamma 仍读 mc.player/options：人看门，效果跟人走。
     *
     * <p>★ {@code needsUpdate} 必须显式置 true：私有 extractor 实例从没被 vanilla 的
     * {@code GameRenderer.tick()} 调过，{@code extract()} 头一行就把它拷给 renderState 并整块跳过计算。
     *
     * <p>探针 tick 里的 GaussianSampler 群系采样是每帧每门一次（vanilla 每 tick 一次）。
     * profile 有压力时改成「每 game tick 一次 + 位置变化超 0.5 格才重采」。
     */
    private void bakeLightmap(Vec3 portalPos) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel savedLevel = mc.level;
        try {
            mc.level = this.level; // 提取器还要读 endFlashState / gui
            this.attributeProbe.tick(this.level, portalPos); // ★ 群系采样
            ((LightmapRenderStateExtractorAccessor) this.lightmapExtractor)
                    .doctor_m$setNeedsUpdate(true); // ★ 让 extract 真算
            PortalTarget.pushProbe(this.attributeProbe); // ★ CameraMixin 接管 mainCamera().attributeProbe()
            try {
                this.lightmapExtractor.extract(this.lightmapState, 1.0F);
            } finally {
                PortalTarget.popProbe();
            }
        } finally {
            mc.level = savedLevel;
        }
        this.lightmap.render(this.lightmapState);
    }

    /** m00/m11 上限 1e7：m00 = 2·near/spanW，远距离时 near 可达 1000+，正常视锥也会超 1000。1e7 对应视锥角 2e-7 rad。 */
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
            StpConfig.warn("portal ctx close: failed to restore vanilla extractor on {}", this.level.dimension().identifier(), t);
        }
        try {
            this.levelRenderer.close();
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: levelRenderer.close failed", t);
        }
        try {
            this.lightmap.close();
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: lightmap.close failed", t);
        }
        try {
            ((LevelRendererAccessor) this.levelRenderer).doctor_m$setSkyRenderer(null);
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: failed to drop sky renderer", t);
        }
        this.attributeProbe.reset(); // ★
        this.lastCloudTexture = null;
        this.lastRenderTarget = null;
    }

    /** 上次目标无效告警时刻——每秒最多一条 */
    private static volatile long lastBadTargetWarnMs;

    /** 目标保险带：颜色/深度纹理 view 为 null 就别喂 LevelRenderer。先按当前尺寸重建一次，还不行就本帧不渲。 */
    private static boolean ensureTargetBuffers(RenderTarget target, int width, int height) {
        if (target == null || width <= 0 || height <= 0) return false;
        if (hasViews(target)) return true;
        if (!CommitGate.allowHeavyWork()) return false;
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
        return target.getColorTextureView() != null
                && (!target.hasDepth() || target.getDepthTextureView() != null);
    }
}