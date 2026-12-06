package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import doctor_m.client.mixin.CameraAccessor;
import doctor_m.client.mixin.ClientLevelAccessor;
import doctor_m.client.mixin.GameRendererAccessor;
import doctor_m.client.mixin.LevelRendererAccessor;
import doctor_m.client.stp.StpClientState;
import doctor_m.client.stp.StpPortalTarget;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import java.util.HashMap;
import java.util.Map;

/**
 * per-维度 vanilla 渲染上下文：把 26.3 的「提取 → 状态 → 绘制」管线整个再实例化
 * 一份，对着 prepared ClientLevel 跑，输出进门户 FBO。
 *
 * <h2>时序（本 pass 挂在 GameRenderer.extract HEAD）</h2>
 * 本 pass 蹭脏共享 dispatcher / GlobalSettingsUniform / 投影矩阵 / fog 槽 →
 * vanilla extract 紧随其后把一切重置成主世界状态 → render 干净。零恢复逻辑。
 * 读取的主相机 cameraRenderState 是上一帧的（可见性裁剪 1 帧滞后，无感）。
 *
 * <h2>隔离清单</h2>
 * <ul>
 * <li>levelRenderState —— 构造器从 gameRenderer.gameRenderState() 烘进共享 state，
 * accessor 覆写成独立实例；</li>
 * <li>ClientLevel.levelExtractor —— 脏标记路由过户到 extractor2
 * （sendBlockUpdated/setSectionRangeDirty 全走这个字段，dump 实锤）；
 * <b>★ 过户可逆</b>：vanilla 原值存 {@code vanillaExtractor}，close() 归还——
 * prepared level 会被 STP 提升为 mc.level，不还则主视角 section 全空；</li>
 * <li>FogRenderer / CrossFrameResourcePool —— 自建实例；</li>
 * <li>lr2 的 viewArea 生命周期：invalidateCompiledGeometry(level, options, cam2, colors)
 * —— vanilla 换维度也只动 extractor.setLevel，ViewArea 由它管。</li>
 * </ul>
 */
public final class PortalDimRenderContext {

    private static final Map<ResourceKey<Level>, PortalDimRenderContext> CONTEXTS = new HashMap<>();

    /** 池条目没了（过期 / 穿门消耗）→ 上下文跟着走 */
    public static void retainOnlyLive() {
        CONTEXTS.entrySet().removeIf(e -> {
            if (StpClientState.portalLevelFor(e.getKey().identifier()) != null) return false;
            e.getValue().close();
            return true;
        });
    }

    /** ★ 立刻弃掉指定维度的上下文，不等 retainOnlyLive 下一帧、更不等池 30s 过期。
     *  两个调用方：consumePreparedLevel 交接前（正确性：close 内含 extractor 归还，
     *  必须同步跑在交接路径上）；维度切换错峰钩子（内存：三场景峰值窗口放血）。 */
    public static void closeFor(ResourceKey<Level> key) {
        PortalDimRenderContext ctx = CONTEXTS.remove(key);
        if (ctx != null) ctx.close();
    }

    /**
     * 每帧一次，PortalViewManager.renderOffscreenPass 末尾调用：
     * 资源池代际轮转 + fog UBO 环复位。
     * <b>绝不能每门调一次</b>——代际转太快会把仍在飞行中的帧资源提前销毁。
     */
    public static void endFrameAll() {
        for (PortalDimRenderContext ctx : CONTEXTS.values()) {
            ctx.resourcePool.endFrame(); // VERIFY 方法名
            ctx.fog.endFrame();
        }
    }

    public static PortalDimRenderContext obtain(ClientLevel prepared) {
        ResourceKey<Level> key = prepared.dimension();
        PortalDimRenderContext ctx = CONTEXTS.get(key);
        if (ctx == null || ctx.level != prepared) {
            // 池换血（同维度重建）→ 上下文重建
            if (ctx != null) ctx.close();
            ctx = new PortalDimRenderContext(prepared);
            CONTEXTS.put(key, ctx);
        }
        return ctx;
    }

    // ===== 实例 =====
    final ClientLevel level;
    final LevelRenderer levelRenderer;        // lr2
    final LevelExtractor extractor;           // extractor2
    final LevelRenderState renderState;       // state2
    final Camera camera;                      // cam2
    final FogRenderer fog;                    // fog2
    private final CrossFrameResourcePool resourcePool;
    private ProjectionMatrixBuffer projectionBuffer;
    private int lastWidth = -1, lastHeight = -1;
    private RenderTarget lastTarget;
    private final LevelExtractor vanillaExtractor;   // ★ 坑 6：过户前的 vanilla 原值，close() 归还

    private PortalDimRenderContext(ClientLevel prepared) {
        Minecraft mc = Minecraft.getInstance();
        this.level = prepared;
        this.renderState = new LevelRenderState();
        // ---- lr2：9 参，顺序照 Minecraft 构造点 ----
        this.levelRenderer = new LevelRenderer(
                mc.getEntityRenderDispatcher(),
                mc.getBlockEntityRenderDispatcher(),
                mc.getModelManager(),
                mc.getTextureManager(),
                mc.getAtlasManager(),
                mc.getShaderManager(),
                mc.gameRenderer, 320, 240); // 占位，首次 render 按 FBO 尺寸 resize
        // 探针 H 的 catch：构造器烤进来的是共享 state，立刻换成独立的
        ((LevelRendererAccessor) this.levelRenderer).doctor_m$setLevelRenderState(this.renderState);
        // ---- cam2：先建——invalidateCompiledGeometry 需要相机做初始 reposition ----
        this.camera = new Camera();
        this.camera.setLevel(prepared);
        this.camera.setEntity(mc.player); // entity 不能 null（tickRateManager NPE）
        ((CameraAccessor) this.camera).doctor_m$setInitialized(true);
        // ---- ViewArea / SectionRenderDispatcher 的生命周期入口（26.3 无 setLevel/allChanged）----
        this.levelRenderer.invalidateCompiledGeometry(prepared, mc.options, this.camera, mc.getBlockColors());
        // ---- extractor2 ----
        this.extractor = new LevelExtractor(mc, this.renderState, this.levelRenderer);
        this.extractor.setLevel(prepared);
        this.extractor.allChanged();
        this.fog = new FogRenderer();
        this.resourcePool = new CrossFrameResourcePool(2); // VERIFY 构造器
        // ---- 坑 6：脏标记路由过户（★ 可逆化）----
        // prepared level 会被 STP 提升为 mc.level；提升后若 vanilla 主渲染的脏标记
        // 路由仍打在我们 extractor2 上 → section 全灌 state2 → state1 零 section
        // → 主视角只剩天空（本次实锤症状）。先存原值，close() 归还。
        this.vanillaExtractor = ((ClientLevelAccessor) prepared).doctor_m$getLevelExtractor();
        ((ClientLevelAccessor) prepared).doctor_m$setLevelExtractor(this.extractor);
    }

    public void render(PortalCamera portalCam, PortalCamera.Frustum frustum,
                       RenderTarget target, int width, int height,
                       CameraRenderState mainCamera) {
        Minecraft mc = Minecraft.getInstance();
        var deltaTracker = mc.getDeltaTracker();
        float partialTick = deltaTracker.getGameTimeDeltaPartialTick(true);

        // ---- 0. 尺寸或【目标本体】变化 → lr2 跟随 + SkyRenderer 重建 ----
        if (width != lastWidth || height != lastHeight || target != lastTarget) {
            lastWidth = width;
            lastHeight = height;
            lastTarget = target;
            this.levelRenderer.resize(width, height);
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
        this.camera.tick(); // 源码实锤 public：attributeProbe.tick(level, position) + fov 平滑
        Projection projection = camAcc.doctor_m$getProjection();
        projection.setupPerspective(0.05F, mainCamera.depthFar,
                mc.options.fov().get().floatValue(), width, height);

        // ---- 1.5 剔除锥：extract 【前】。源码实锤链路：
        //      extractRenderState 首行 cameraState.cullFrustum.set(this.cullFrustum)；
        //      cam2 构造器里它是 Frustum(identity, identity)，没人算 → 全剔 → 只剩天空。
        //      viewRot 走 public 的 getViewRotationMatrix：rotation().conjugate() 的缓存，
        //      dirty 位刚被 setRotation 置上，这里正好重算——vanilla 喂给自己剔除的同一块矩阵。
        //      投影直接用 oblique 的 frustumProj：cs.projectionMatrix 稍后就是它，
        //      剔除体积 ≡ 渲染体积，零漏剔零过剔（vanilla 自己也是剔除投影≠渲染投影的先例）。----
        Matrix4f viewRot = this.camera.getViewRotationMatrix(new Matrix4f());
        Frustum cull = new Frustum(viewRot, frustum.projectionMatrix);
        cull.prepare(portalCam.position.x, portalCam.position.y, portalCam.position.z);
        camAcc.doctor_m$setCullFrustum(cull);

        // ---- 2. 提取（先相机后 level，镜像 vanilla extract 顺序）----
        this.camera.extractRenderState(this.renderState.cameraRenderState, deltaTracker);
        this.extractor.extract(deltaTracker, this.camera, partialTick);

        // ---- 3. extract 后只覆写投影（oblique 近平面钉在门洞上）----
        CameraRenderState cs = this.renderState.cameraRenderState;
        cs.projectionMatrix.set(frustum.projectionMatrix);

        // ---- 4. 雾 ----
        // getFluidInCamera 内部用 projection.width/height/zNear 算近裁面角点——步骤 1 已喂
        cs.fogType = this.camera.getFluidInCamera();
        cs.fogData = this.fog.setupFog(this.camera,
                mc.options.getEffectiveRenderDistance(), deltaTracker, 0.0F, this.level);

        // ---- 5. 全局槽写门户值（vanilla extract/render 稍后全部自愈）----
        long dayTime = StpClientState.dayTimeFor(this.level.dimension().identifier());
        if (dayTime < 0) dayTime = this.level.getGameTime();
        ((GameRendererAccessor) mc.gameRenderer).doctor_m$getGlobalSettingsUniform().update(
                width, height,
                0.75D,   // glint 强度：TODO 照抄 GameRenderer.render 实参，纯装饰
                dayTime, partialTick,
                0, portalCam.position, false);
        if (this.projectionBuffer == null) {
            this.projectionBuffer = new ProjectionMatrixBuffer("Tardis Portal Projection");
        }
        RenderSystem.setProjectionMatrix(
                this.projectionBuffer.getBuffer(frustum.projectionMatrix), ProjectionType.PERSPECTIVE);

        // ---- 6. 绘制：重定向窗口内，vanilla frame graph 整帧进 FBO ----
        this.fog.updateBuffer(cs.fogData);
        GpuBufferSlice terrainFog = this.fog.getBuffer(FogRenderer.FogMode.WORLD);
        StpPortalTarget.push(target);
        try {
            this.levelRenderer.render(
                    this.resourcePool,
                    false,   // renderOutline：绕开 shouldRenderBlockOutline 的 mc.player 读
                    cs,
                    terrainFog,
                    cs.fogData.color,
                    true,    // shouldRenderSky
                    false);  // consistentDepthRequired：FBO 上没有 post 链
        } finally {
            StpPortalTarget.pop();
            // endFrame 不在这——每帧一次，由 endFrameAll 统一轮转
        }
    }

    private void close() {
        try {
            if (((ClientLevelAccessor) this.level).doctor_m$getLevelExtractor() == this.extractor) {
                ((ClientLevelAccessor) this.level).doctor_m$setLevelExtractor(this.vanillaExtractor);
            }
        } catch (Throwable ignored) {}
        try {
            ((LevelRendererAccessor) this.levelRenderer).doctor_m$setSkyRenderer(null);
        } catch (Throwable ignored) {}
        try {
            this.levelRenderer.close();
        } catch (Throwable ignored) {}
        try {
            this.resourcePool.close();
        } catch (Throwable ignored) {}
        try {
            this.fog.close();
        } catch (Throwable ignored) {}
    }
}