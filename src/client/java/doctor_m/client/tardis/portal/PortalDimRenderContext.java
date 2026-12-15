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
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * per-维度 vanilla 渲染上下文：把 26.3 的「提取 → 状态 → 绘制」管线整个再实例化
 * 一份，对着 prepared ClientLevel 跑，输出进门户 FBO。
 *
 * <h2>时序（本 pass 挂在 GameRenderer.extract HEAD）</h2>
 * 本 pass 蹭脏共享 dispatcher / GlobalSettingsUniform / 投影矩阵 / fog 槽——
 * vanilla 主流程随后全量重写这些槽，无需恢复逻辑。唯一例外：全局
 * {@code mc.particleEngine}——LevelExtractor 的粒子段写死读它（无视 this.level），
 * 不能靠「重写」治愈：主引擎的状态一旦被门户提取消耗，同帧随后的主粒子提取
 * 产出空 → 主维度粒子全灭（门出视野即自愈，症状严格随门渲染联动）。
 * 因此 extract 窗口内临时把该槽换成池引擎，见 {@link #render}。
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
 * <li>资源池 / 雾 / 投影 UBO —— <b>全维度共享一份</b>（static 单例）：三者的产物
 * （section 渲染资源、fog slice、投影 slice）都在 render() 调用内被同步消费
 * （frame graph 在 LevelRenderer.render 内部 build + execute），上下文间顺序复用
 * 无交叉窗口；帧间生命周期由 endFrameAll 每帧一次的 endFrame() 轮转管理——
 * 与 vanilla「一个池喂整帧全部 section」同构。per-context 各建一份只是重复的
 * 显存与轮转开销，close() 不碰它们（进程级存活）。</li>
 * <li>lr2 的 viewArea 生命周期：invalidateCompiledGeometry(level, options, cam2, colors)
 * —— vanilla 换维度也只动 extractor.setLevel，ViewArea 由它管。</li>
 * </ul>
 *
 * <h2>雾距离不变量（★ 黑带修复）</h2>
 * vanilla 靠「fog end ≤ 渲染距离 + 地形半径 ≥ ~50 格」把天空 pass 画的暗盘
 * （void disc）埋住；门户 pass 的区块只有 STP 预加载半径那么大，setupFog 却按
 * 客户端 renderDistance 设置算 → 地形在雾化前截断 → 暗盘露出 → 门内黑带。
 * 本类在 setupFog 之后把雾 end 夹到 {@link #PORTAL_CHUNK_RADIUS} 的实际格数以内
 * （{@link #maxFogDistance()}），保证地形边缘永远先淡成雾色再截断。
 *
 * <h2>拓扑假设（性能边界，非正确性依赖）</h2>
 * 当前 TARDIS 拓扑：一台 TARDIS 一对外门，一个内饰维度只被一扇外门引用，
 * 因此每帧每个对侧维度至多被一扇门请求。若未来出现「多扇门引用同一维度」
 * （共用内饰、调试场景等），{@link #render} 会被顺序调用多次——每次完整
 * extract + render，输出到各自门的 FBO，<b>正确性不受影响</b>（每次 portalCam
 * 位置不同，extract 会重算），但成本按门数线性增长，相当于把
 * {@code MAX_ACTIVE_PER_FRAME} 的名义预算偷偷翻倍。届时应在 PortalViewManager
 * 侧按维度去重到「每维度每帧一扇代表门」，否则帧预算会失控。
 * <b>本类不对此做去重</b>——它不知道有多少门指向同一维度，去重是调度层的职责。
 *
 * <h2>内存闸门契约（{@link CommitGate}）</h2>
 * 本类两个重活入口都受闸门约束，与 PortalViewManager 侧的闸门分层设防：
 * <ul>
 * <li>{@link #obtain}——<b>复用</b>既有上下文零分配、不受限；<b>新建</b>（整套
 * LevelRenderer + LevelExtractor + ViewArea，主机侧大额分配）干旱期返回 null，
 * 调用方按「本帧无门景」走冻结显示；</li>
 * <li>{@link #render}——内部 framegraph 的 {@code CrossFrameResourcePool.acquire}
 * （→ TextureTarget → vkCreateImage）<b>正是历史崩溃现场</b>，方法入口再设
 * 一道保险带：拒绘返回 false，调用方保持 quadVp 与上帧 FBO 自洽。</li>
 * </ul>
 * 正常路径下 PortalViewManager 已在闸内调用（heavyAllowed 标志），
 * 这两道保险带只兜未来的新调用方——闸门必须离崩溃现场越近越好。
 *
 * <h2>线程契约</h2>
 * 本类所有静态与实例状态<b>仅在客户端主线程访问</b>（Minecraft 客户端 tick
 * 与 render 同线程，故 obtain/render/closeFor/retainOnlyLive/endFrameAll 实际
 * 无并发）。{@link #CONTEXTS} 仍用 {@link ConcurrentHashMap}：`closeFor` 的
 * 注释提到「维度切换错峰钩子」，若未来该钩子被挪到异步线程，非并发 map 会
 * 立刻出事故——升级为并发结构是零成本的保险，语义不变。
 */
public final class PortalDimRenderContext {

    // ---- 全维度共享的帧级资源：安全性论证见类头隔离清单 ----
    private static final CrossFrameResourcePool SHARED_POOL = new CrossFrameResourcePool(2);
    private static final FogRenderer SHARED_FOG = new FogRenderer();
    private static final ProjectionMatrixBuffer SHARED_PROJECTION = new ProjectionMatrixBuffer("Tardis Portal Projection");
    private static final Map<ResourceKey<Level>, PortalDimRenderContext> CONTEXTS = new ConcurrentHashMap<>();

    /**
     * STP 预加载半径（chunk）。雾 end 必须夹到这个半径以内——它就是门内
     * 世界的「渲染距离」。若预加载半径有配置项，改为读配置，别让两边漂移。
     */
    private static final int PORTAL_CHUNK_RADIUS = 8;

    /** 池条目没了（过期 / 穿门消耗）→ 上下文跟着走 */
    public static void retainOnlyLive() {
        CONTEXTS.entrySet().removeIf(e -> {
            if (StpClientState.portalLevelFor(e.getKey().identifier()) != null) return false;
            e.getValue().close();
            return true;
        });
    }

    /**
     * ★ 立刻弃掉指定维度的上下文，不等 retainOnlyLive 下一帧、更不等池 30s 过期。
     * 两个调用方：consumePreparedLevel 交接前（正确性：close 内含 extractor 归还，
     * 必须同步跑在交接路径上）；维度切换错峰钩子（内存：三场景峰值窗口放血）。
     * 不受闸门约束——释放永远允许，干旱期释放更是雪中送炭。
     */
    public static void closeFor(ResourceKey<Level> key) {
        PortalDimRenderContext ctx = CONTEXTS.remove(key);
        if (ctx != null) ctx.close();
    }

    /**
     * 每帧一次，PortalViewManager.renderOffscreenPass 末尾调用：共享池代际轮转 + fog UBO 环复位。
     * <b>绝不能每门调一次</b>——代际转太快会把仍在飞行中的帧资源提前销毁。
     * 干旱帧（闸门拦下、本帧零渲染）也照常调用：保持每帧一次的节奏，
     * 且代际推进让干旱前获取的帧资源按正常节奏释放——干旱期这正是放血。
     */
    public static void endFrameAll() {
        SHARED_POOL.endFrame();
        SHARED_FOG.endFrame();
    }

    /**
     * 取该维度的渲染上下文。复用既有实例零分配、不受闸门约束；
     * 需要新建（首见 / 池换血）时过 {@link CommitGate}：干旱期返回 null，
     * 调用方按「本帧无门景」处理（冻结显示兜底）。
     *
     * @return 上下文；null = 内存干旱期拒绝新建
     */
    public static PortalDimRenderContext obtain(ClientLevel prepared) {
        ResourceKey<Level> key = prepared.dimension();
        PortalDimRenderContext ctx = CONTEXTS.get(key);
        if (ctx != null && ctx.level != prepared) {
            // 池换血（同维度重建）→ 旧上下文作废。先关掉：它钉着已换掉的
            // ClientLevel，干旱期这正是该放的血。
            ctx.close();
            CONTEXTS.remove(key);
            ctx = null;
        }
        if (ctx != null) return ctx; // 既有上下文：零分配复用，不受闸门约束

        // 新建 = 整套 LevelRenderer + LevelExtractor + ViewArea（主机侧大额分配）。
        // 干旱期拒绝：返回 null，调用方走冻结显示。
        if (!CommitGate.allowHeavyWork()) return null;

        ctx = new PortalDimRenderContext(prepared);
        CONTEXTS.put(key, ctx);
        return ctx;
    }

    // ===== 实例 =====

    final ClientLevel level;
    final LevelRenderer levelRenderer;      // lr2
    final LevelExtractor extractor;        // extractor2
    final LevelRenderState renderState;     // state2
    final Camera camera;                    // cam2
    private int lastWidth = -1, lastHeight = -1;
    private RenderTarget lastTarget;
    private final LevelExtractor vanillaExtractor;

    /** getViewRotationMatrix 的复用槽：Frustum 构造即消费该矩阵，camera.cullFrustum
     * 的全部读方（extractor.extract）在本方法返回前同步跑完，跨门复用安全。 */
    private final Matrix4f scratchViewRot = new Matrix4f();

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
                mc.gameRenderer,
                320, 240);
        // 构造器烤进来的 levelRenderState 是共享实例，立即换成独立 state2
        ((LevelRendererAccessor) this.levelRenderer).doctor_m$setLevelRenderState(this.renderState);
        // ---- cam2：先建——invalidateCompiledGeometry 需要相机做初始 reposition ----
        this.camera = new Camera();
        this.camera.setLevel(prepared);
        this.camera.setEntity(mc.player);
        ((CameraAccessor) this.camera).doctor_m$setInitialized(true);
        // ---- ViewArea / SectionRenderDispatcher 的生命周期入口（26.3 无 setLevel/allChanged）----
        this.levelRenderer.invalidateCompiledGeometry(prepared, mc.options, this.camera, mc.getBlockColors());
        // ---- extractor2 ----
        this.extractor = new LevelExtractor(mc, this.renderState, this.levelRenderer);
        this.extractor.setLevel(prepared);
        this.extractor.allChanged();
        // ---- 坑 6：脏标记路由过户（★ 可逆化）----
        this.vanillaExtractor = ((ClientLevelAccessor) prepared).doctor_m$getLevelExtractor();
        ((ClientLevelAccessor) prepared).doctor_m$setLevelExtractor(this.extractor);
    }

    /** 雾 end 上限（格）：预加载半径 × 16 × 0.85。0.85 留余量——地形边缘
     * 必须在加载截断之前完全淡成雾色，截断线才不可见。 */
    private static float maxFogDistance() {
        return PORTAL_CHUNK_RADIUS * 16.0F * 0.85F;
    }

    /**
     * 单帧渲染进门户 FBO。
     *
     * <p><b>调用契约</b>：调用方必须先调 {@link CommitGate#beginFrame()}（每帧
     * 一次），本方法入口的保险带读的是 beginFrame 推进后的状态。未调
     * beginFrame 直接调用会读到陈旧的「放行」状态，保险带失效。
     *
     * <p>入口设闸门保险带：本方法内部的 framegraph acquire
     * （CrossFrameResourcePool → TextureTarget → vkCreateImage）就是历史崩溃
     * 现场（VK_ERROR_OUT_OF_DEVICE_MEMORY 那一行）。正常路径下调用方已在闸内
     * （PortalViewManager 的 heavyAllowed），这道保险带兜未来的新调用方。
     *
     * <p><b>★ 视锥有效性保险带</b>：{@code frustum.valid=false} 时其 projectionMatrix
     * 是单位矩阵占位，喂给 vanilla 的 {@code Frustum} 会让
     * {@code offsetToFullyIncludeCameraCube} 的迭代永不收敛 → 渲染线程活锁
     * （RUNNABLE 空转、无异常、无日志）。此处一律拒绘——本方法里
     * {@code frustum.projectionMatrix} 有三个消费点（剔除锥 / cs.projectionMatrix /
     * 全局投影 UBO），在入口拦一次全覆盖。
     *
     * @return 是否实际渲染；false = 闸门拒绘<b>或视锥无效</b>，调用方须保持冻结显示
     * （quadVp 不更新，与上帧 FBO 自洽）
     */
    public boolean render(PortalCamera portalCam, PortalCamera.Frustum frustum, RenderTarget target,
                          int width, int height, CameraRenderState mainCamera) {
        if (!CommitGate.allowHeavyWork()) return false;
        // ★ 视锥有效性（活锁修复第一道消费端保险带）
        if (frustum == null || !frustum.valid) return false;
        // 矩阵数值合理性再查一遍（不只 NaN/Inf，还查量级）
        if (!isProjectionReasonable(frustum.projectionMatrix)) return false;
        // 相机坐标有限性（防御异常 DoorHole 逃过 Frustum 检查的极端路径）
        if (!isVecFinite(portalCam.position)) return false;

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
        this.camera.tick();
        Projection projection = camAcc.doctor_m$getProjection();
        projection.setupPerspective(0.05F, mainCamera.depthFar, mc.options.fov().get().floatValue(), width, height);

        // ---- 1.5 剔除锥：extract 【前】。源码实锤链路： ----
        Matrix4f viewRot = this.camera.getViewRotationMatrix(this.scratchViewRot);
        Frustum cull = new Frustum(viewRot, frustum.projectionMatrix);
        cull.prepare(portalCam.position.x, portalCam.position.y, portalCam.position.z);
        camAcc.doctor_m$setCullFrustum(cull);

        PortalPassContext.push();
        try {
            // ---- 2. 提取（先相机后 level；粒子走 vanilla 段，见下）----
            this.camera.extractRenderState(this.renderState.cameraRenderState, deltaTracker);
            // 主粒子消失修复（Test D 实锤）：LevelExtractor 粒子段写死读全局
            // mc.particleEngine（无视 this.level），而本 pass 先于主 extract 跑——
            // 放任它拿主引擎按门户相机提取，主引擎的组状态被门户提取消耗，
            // 同帧随后的主粒子提取产出空 → 主维度粒子全灭（门出视野即自愈）。
            // 窗口内把全局槽换成池引擎：vanilla 段直接提池粒子进 state2
            // （含原生视锥剔除），主引擎全程不被门户 pass 触碰；finally 还原。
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
            // ★ 雾带钉在加载半径末端：只雾化地形边缘，中近景通透。
            // 绝不再按 start/end 比例缩——那是给 512 格渲染距离设计的。
            // （流体雾例外：水下/岩浆雾是 vanilla 短距雾，别覆盖）
            if (cs.fogType == FogType.NONE) {
                float loadedRadius = PORTAL_CHUNK_RADIUS * 16.0F;
                cs.fogData.environmentalStart = loadedRadius * 0.88F;
                cs.fogData.environmentalEnd = loadedRadius * 0.99F;
            }
            // TARDIS 维度兜底：无天空维度给室内暗色 + 远距淡出
            if (this.level.dimension().identifier().getPath().contains("tardis")) {
                cs.fogData.color.set(0.1f, 0.1f, 0.15f, 1.0f);
                if (cs.fogType == FogType.NONE) {
                    cs.fogData.environmentalStart = PORTAL_CHUNK_RADIUS * 16.0F * 0.88F;
                    cs.fogData.environmentalEnd = PORTAL_CHUNK_RADIUS * 16.0F;
                }
            }

            // ---- 5. 全局槽写门户值（主流程随后全量重写）----
            long dayTime = StpClientState.dayTimeFor(this.level.dimension().identifier());
            if (dayTime < 0) dayTime = this.level.getGameTime();
            ((GameRendererAccessor) mc.gameRenderer).doctor_m$getGlobalSettingsUniform().update(
                    width, height, 0.75D, dayTime, partialTick, 0, portalCam.position, false);

            // ★ setProjectionMatrix 在 PortalTarget.push 窗口内设置：
            // 窗口外读投影语义明确（仍是主世界），窗口内读到的就是门户矩阵。
            // ---- 6. 绘制：重定向窗口内，vanilla frame graph 整帧进 FBO ----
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

    /** m00/m11 上限放宽到 1e7。原实现是 1000——m00 = 2 × near / spanW，
     * 远距离时 near 可达 1000+，正常视锥的 m00 也会超 1000（1000 格时 m00 ≈ 2000），
     * 被误判为退化 → 门内画面消失。1e7 对应视锥角 2e-7 弧度，仍是「针尖」量级，
     * 正常场景不会触发。 */
    private static boolean isProjectionReasonable(Matrix4f m) {
        if (m == null) return false;
        float[] a = new float[16];
        m.get(a);
        for (float value : a) {
            if (!Float.isFinite(value)) return false;
        }
        return Math.abs(m.m00()) < 1.0e7f && Math.abs(m.m11()) < 1.0e7f;
    }

    private static boolean isVecFinite(Vec3 v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    private void close() {
        // 共享池 / 雾 / 投影 UBO 不在这里关——进程级存活，同 vanilla 自己的那套。
        try {
            if (((ClientLevelAccessor) this.level).doctor_m$getLevelExtractor() == this.extractor) {
                ((ClientLevelAccessor) this.level).doctor_m$setLevelExtractor(this.vanillaExtractor);
            }
        } catch (Throwable t) {
            StpConfig.warn("portal ctx close: failed to restore vanilla extractor on {}: {}",
                    this.level.dimension().identifier(), t.toString());
        }
        try {
            ((LevelRendererAccessor) this.levelRenderer).doctor_m$setSkyRenderer(null);
        } catch (Throwable ignored) {
        }
        try {
            this.levelRenderer.close();
        } catch (Throwable ignored) {
        }
    }
}