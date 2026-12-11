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
 * <p>离屏阶段（{@link #renderOffscreenPass}）不再自绘网格。每个对侧维度持有
 * 一套 {@link PortalDimRenderContext}——第二份 LevelRenderer / LevelExtractor /
 * Camera 实例（雾 / 投影 UBO / 帧资源池为全维度共享单例）——对 prepared
 * ClientLevel 跑原版「提取 → 状态 → 绘制」管线，整帧 frame graph 输出进门户
 * FBO（GameRendererMixin 把 {@code mainRenderTarget()} 重定向到 {@link PortalTarget}
 * 窗口内的目标，LevelRenderer 里全部 8 个调用点一并覆盖）。天空、雾、光照图、
 * BER、实体、半透明排序、天气全部是 vanilla 原装输出。
 *
 * <p>主 pass（{@link #renderPortalQuad}）职责不变：FBO 画面按门洞角点的真实
 * 投影 UV 贴回当前维度的门洞 quad；深度遮罩仍由 {@link PortalMaskRenderer}
 * 负责（lr2 渲染窗口内被 {@link PortalTarget#active()} 闸门静默）。
 *
 * <h2>多门池化</h2>
 * 每扇门经 {@code door.getCounterpartDim()} 拿到<b>自己的</b>对侧维度，按维度
 * 从 {@link StpClientState} 的预加载池取数据：{@code portalLevelFor(dim)}
 * 查不到 → 该门本轮不渲染，<b>绝不回退</b>到别的门的数据。
 *
 * <h2>每帧渲染表与冻结纹理</h2>
 * 可见门<b>全部上屏</b>；{@link #MAX_ACTIVE_PER_FRAME} 只是「FBO 刷新槽位数」：
 * 最近门钉扎一槽（贴脸门冻结最刺眼），其余槽位按饥饿度（久未刷新优先）分配。
 * 没轮到刷新的门沿用上帧 FBO 上屏（冻结显示）——存的 quadVp 与 FBO 内容
 * 自洽，UV 映射依旧正确，只有有界的视差滞后。首见门
 * {@code lastRenderMs = 0} 天然最饿 → 落地即渲（snapshot-on-sight）。
 * 缓存池<b>无容量上限</b>：唯一回收信号 = 时间（FBO 按 {@link #FBO_IDLE_MS}
 * 空闲销毁、条目本体 {@link #RENDER_CACHE_IDLE_MS} 未上屏整条释放）。
 *
 * <h2>内存闸门</h2>
 * 离屏重活（FBO 分配 + per-dim 渲染上下文 + framegraph）开跑前过
 * {@link CommitGate}：系统可用 commit 低于地板时本帧不刷新任何 FBO。
 * <b>已渲染过的门走上面的冻结显示路径</b>（沿用上帧画面，mask 照常打洞），
 * 未渲染过的门本帧不出图（无 FBO 可冻结）——干旱期的合理分诊。
 * 簿记（淘汰清扫、优先级表、冻结标记、池代际轮转）干旱期照常运行：
 * 清扫本身就是在放血，冻结标记保住正上屏的 FBO 不被空闲回收。
 * 超时强推帧只刷最近一扇门（{@link CommitGate#forcedOpen}）——
 * 强推帧堆满 4 槽等于在干池子里一次塞 4 个 framegraph，救助帧自己
 * 就成了压垮池子的最后一根稻草。
 *
 * <p>约束：mask（{@link #getActiveHoles}）与 quad 必须严格同源于
 * {@code activeThisFrame}，两边各自剔除会导致"洞打了但没画 quad"的黑洞门。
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
        /** 对面门的门洞（预构建维度，FBO 视锥用）——视锥必须钉在对侧坐标上，用本地门洞会完全错位。 */
        PortalDoorHole.DoorHole remoteHole;
        Direction remoteFacing;
        GpuBuffer quadBuffer;
        PortalDoorHole.DoorHole quadHole;
        float lastQuadAlpha = -1f;
        /** quad 采样 FBO 接近 1:1 时用 NEAREST（消除亚像素重采样软化），否则 LINEAR。 */
        boolean quadSamplerNearest;
        /** 上一帧 quad UV（[u0,v0,...]），用于跳过不变的数据覆写 + FBO 尺寸的 UV span 反推。 */
        float[] lastQuadUvs;
        /** 本帧 FBO 视锥投影 × 虚拟相机视图的组合矩阵（offscreen 刷新时写入，quad 贴回 UV 用）。
         * 冻结门沿用上帧值——与上帧 FBO 内容自洽。 */
        Matrix4f quadVp;
        /** 本帧淡入透明度快照（quad 与 mask 共用）。 */
        float fadeAlpha = 1.0f;
        /**
         * 本帧是否上屏——mask 与 quad 的唯一事实来源，两边不得各自剔除。
         * 含「冻结显示」：没轮到刷新 FBO、沿用上帧画面的门也算上屏。
         * 从未渲染过的门（framebuffer == null）不得置位。
         */
        boolean activeThisFrame;
        /** 本帧 FBO 是否实际刷新（渲染表选中）。上屏但未刷新 = 冻结显示。 */
        boolean renderedThisFrame;
        /** 最近一次 FBO 实际刷新时刻——渲染表的饥饿时钟；0 = 从未渲染（首见最饿）。 */
        long lastRenderMs;
        // ===== 池化 =====
        /** 本门对侧维度（预加载数据源查询键）。null = 服务端未同步，本轮不渲染。 */
        Identifier counterpartDim;
        /** 最近一次实际上屏时刻——空闲 FBO 显存回收 + 闲置整条回收（去上限配套）依据。 */
        long lastActiveMs;
    }

    /** FBO 空闲销毁阈值：连续这么久未上屏就释放显存，再用时重建（一次纹理分配）。
     *  闸门干旱期同样生效：冻结门的 lastActiveMs 被标记循环刷新，不受影响；
     *  屏外/未上屏门的 FBO 照常 2s 回收——干旱期这正是想要的放血。 */
    private static final long FBO_IDLE_MS = 2_000L;

    /**
     * 每帧实际刷新几个门的 FBO：1 槽钉扎最近门，其余按饥饿度分配。
     * 停滞上界 = ceil(可见门数 / 4) 帧，与门数线性、与帧预算无关。
     * <b>vanilla 复用后每槽 = 一次完整 frame graph（提取+绘制），比旧自绘贵得多</b>——
     * 先保正确性跑；帧率吃紧第一步降这个数，别动调度结构。
     * 内存闸门的超时强推帧不受此值约束：强推帧恒为 1 槽（最近门）。
     */
    private static final int MAX_ACTIVE_PER_FRAME = 4;

    // ===== 渲染缓存去上限（MAX_CACHED_PORTALS = 8 已删）=====
    private static final long RENDER_CACHE_IDLE_MS = 60_000L;

    private final LinkedHashMap<DoorKey, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
    /** 上屏洞集合指纹——冻结门进出集合不经过门洞刷新，mask 靠它感知变化。 */
    private int lastDisplayedSig;
    /** 本帧可见门集合。仅渲染线程访问（{@link #trackActiveDoor} 只在
     *  {@code extractRenderState} 调用），与 {@link #cache} 同线程，无需并发结构。 */
    private final Set<TardisDoorBlockEntity> activeDoors = new HashSet<>();
    private volatile boolean invalidateRequested;
    private long holeRevision;
    /** 显存仪表节流钟。 */
    private long lastFboStatMs;
    /** 渲染线程独占的小 scratch（本类所有调用点都在 render thread 上）。 */
    private static final Vector3f SCRATCH_V3 = new Vector3f();
    private static final Vector4f SCRATCH_P4 = new Vector4f();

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
     * 登记本帧可见门。仅渲染线程调用（{@code extractRenderState}）。
     */
    public void trackActiveDoor(TardisDoorBlockEntity door) {
        // 只收当前渲染维度的门：烘焙对侧 BE 时会连带触发对侧门 renderer 的
        // trackActiveDoor 副作用，不筛则每帧造一个伪 CacheEntry 再销毁，
        // holeRevision 每帧空转自增。
        if (door.getLevel() != null && door.getLevel() == Minecraft.getInstance().level) {
            activeDoors.add(door);
        }
    }

    /**
     * 离屏阶段：对每个激活的门，用<b>它自己</b>的对侧维度预构建 level，
     * 经 {@link PortalDimRenderContext} 跑 vanilla 管线整帧渲染进 FBO。
     * 对侧维度缺失（未同步/旧存档）→ 该门跳过，绝不回退别门数据。
     */
    public void renderOffscreenPass() {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;

        // ===== 资源重载后作废门洞缓存 =====
        // 重载只换外观几何，不改维度 / 锚点 / 外观 ID——inputChanged 不会触发，
        // 不在这里显式清空的话，hole / remoteHole 会保持旧 geometry 的形状，
        // 门框和画面错位。FBO 不动（重载不丢显存，下一帧按需重建门洞）。
        if (invalidateRequested) {
            invalidateRequested = false;
            for (CacheEntry e : cache.values()) {
                e.hole = null;
                e.remoteHole = null;
                e.lastQuadUvs = null;
            }
            holeRevision++;
        }

        // ===== 内存闸门（CommitGate）=====
        CommitGate.beginFrame();
        boolean heavyAllowed = CommitGate.allowHeavyWork() && !StpClientState.inHandoverGrace();
        boolean forcedSparse = CommitGate.forcedOpen();

        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        long sweepNow = System.currentTimeMillis();

        for (CacheEntry e : cache.values()) {
            e.activeThisFrame = false;
            e.renderedThisFrame = false;
            // ===== 空闲显存回收 =====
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

        // ===== 锚点优先级登记表（对侧维度 → 锚点列表） =====
        Map<Identifier, List<BlockPos>> priorityByDim = new HashMap<>();

        for (TardisDoorBlockEntity door : activeDoors) {
            if (door.isRemoved() || !door.isOpen()) continue;
            BlockPos counterpart = door.getCounterpartPos();
            Identifier counterpartDim = door.getCounterpartDim();

            // 对侧维度未同步（旧存档 / 协议未到）→ 本轮不渲染该门。
            // 绝不回退到别的门的预载数据 —— 两门同画面 bug 的正主。
            if (counterpart == null || counterpartDim == null) continue;

            // 登记必须放在 portalLevelFor 判空【之前】：池里还没有这个维度的
            // 时候（穿门后转头，对侧数据刚开始流），恰恰是最需要优先级的时候。
            priorityByDim.computeIfAbsent(counterpartDim, k -> new ArrayList<>()).add(counterpart);

            ClientLevel prepared = StpClientState.portalLevelFor(counterpartDim);
            if (prepared == null) continue;
            // 干旱期同样续命：冻结显示要靠这份 prepared level 撑到回血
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

            // ===== 门洞刷新（旧「重烘」块的继任者）=====
            // 内容更新不再是这里的事：区块/光照脏标记由 vanilla 的
            // SectionUpdateTracker 经 ClientLevel.levelExtractor（上下文挂载时
            // 已过户到 per-dim extractor2）驱动 section 重编译。
            // 这里只处理门面几何本身的变化：换维度 / 换外观 / 换锚点 / 首见
            // / 资源重载作废。
            // （chunkRevision / skyFactor / MESH_REBUILD_INTERVAL_MS 全部退役）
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

                // 本地门洞用本侧 asset，远端门洞用对侧 asset（门洞几何按外观缩放）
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

        // ===== 锚点优先级整表替换，没开门指向的维度自动失去优先级 =====
        StpClientState.setPriorityAnchors(priorityByDim);
        activeDoors.clear();

        // ===== 可见性裁剪：屏外/身后的门直接出局，不占 MAX_ACTIVE_PER_FRAME 名额 =====
        // 裁剪含 near 平面：贴脸时伸到相机身后的门洞部分被精确切掉——
        // "角点落到眼平面后"的整个场景不复存在。
        Vec3 eyeEff = effectiveEyePos(camera);
        float[][] planes = screenPlanes(camera, eyeEff);

        // 帧级投影/视图矩阵：全部门共用（visibleFootprintPx 曾每门重算一遍）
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
                it.remove(); // 整门在屏外或身后：本帧连 offscreen 都不用渲
                continue;
            }
            polys.put(entry, poly);
        }

        // ===== 每帧渲染表 + 冻结纹理 =====
        // 可见门全部上屏；槽位只决定谁刷新 FBO。1 槽钉扎最近门
        // （贴脸门冻结最刺眼），其余按饥饿度（lastRenderMs 最旧优先）。
        CacheEntry nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (CacheEntry e : candidates) {
            // 对角中点即矩形中心；裸算距离平方，避免每门 3 个 Vec3 分配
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
        starving.sort(Comparator.comparingLong(e -> e.lastRenderMs)); // 0 = 首见最饿 → 落地即渲
        for (CacheEntry e : starving) {
            if (toRender.size() >= MAX_ACTIVE_PER_FRAME) break;
            toRender.add(e);
        }

        for (CacheEntry entry : candidates) {
            List<Vec3> poly = polys.get(entry);
            if (poly == null) continue;

            // 闸门关着 → 本帧不刷新任何 FBO。已渲染过的门由下面的冻结显示
            // 标记天然接管（沿用上帧画面，quadVp 与 FBO 自洽）；从未渲染过的门
            // 本帧不出图（无 FBO 可冻结）——干旱期的合理分诊。
            // 强推帧（forcedSparse）只放行最近门，其余照旧冻结。
            if (toRender.contains(entry) && heavyAllowed && (!forcedSparse || entry == nearest)) {
                // FBO 延后到裁剪之后创建：屏外的门不占显存
                if (entry.framebuffer == null) {
                    entry.framebuffer = new PortalCamera.Framebuffer();
                }
                // 需求 = σ(可见多边形 ∪ 钉扎矩形 R) 的屏幕包围盒，天然 ≤ 窗口。
                // 量化/下限/2048 上限全在 Framebuffer.grow 里，这里只夹不超窗口
                int[] fbo = visibleFootprintPx(entry, poly, screenView, screenProj);
                entry.framebuffer.resize(fbo[0], fbo[1]); // 只有真刷新允许 resize

                // ratio 用【实际】FBO 尺寸算（含 ×1.3 预占），采样器判断才准
                float ratioW = fbo[2] > 0 ? (float) entry.framebuffer.width() / fbo[2] : 1f;
                float ratioH = fbo[3] > 0 ? (float) entry.framebuffer.height() / fbo[3] : 1f;
                // 密度恒≈1：NEAREST 全程（消亚像素重采样软化）；仅明显过采样（远处小门）才 LINEAR
                entry.quadSamplerNearest = ratioW <= 1.35f && ratioH <= 1.35f;

                if (doRenderToTarget(entry, camera, poly, eyeEff)) {
                    entry.renderedThisFrame = true;
                    entry.lastRenderMs = System.currentTimeMillis();
                }
            }

            // 上屏 = 本帧刷新成功，或冻结显示（有上帧画面可沿用）。
            // 冻结门绝不 resize FBO——TextureTarget.resize 销毁重建，画面蒸发变黑洞。
            // 闸门干旱期本标记照常跑：它是冻结门的命脉——activeThisFrame 让
            // mask 打洞、quad 贴上帧画面；lastActiveMs 刷新让 FBO 清扫
            // 不把「正在被看」的门当闲置收走（花屏陷阱在此天然免疫）。
            if (entry.renderedThisFrame || (entry.framebuffer != null && entry.lastRenderMs > 0)) {
                entry.activeThisFrame = true;
                entry.lastActiveMs = sweepNow; // 冻结显示也算在用：FBO 清扫不许收走正上屏的门
            }
        }

        // ===== 冻结显示配套：上屏洞集合变化必须 bump holeRevision =====
        int displayedSig = 0;
        for (CacheEntry e : cache.values()) {
            if (e.activeThisFrame && e.hole != null && e.fadeAlpha >= 0.999f) {
                displayedSig += e.hole.hashCode();
            }
        }
        if (displayedSig != lastDisplayedSig) {
            lastDisplayedSig = displayedSig;
            holeRevision++;
        }

        // ===== 显存仪表：每秒一条，portal FBO 总量（debug 关闭时静默） =====
        if (sweepNow - lastFboStatMs >= 1000L) {
            lastFboStatMs = sweepNow;
            long bytes = 0L;
            int n = 0;
            for (CacheEntry e : cache.values()) {
                if (e.framebuffer != null && e.framebuffer.getTarget() != null) {
                    bytes += (long) e.framebuffer.width() * e.framebuffer.height() * 8L;
                    n++;
                }
            }
            StpConfig.debug("portal FBO: {} MB across {} targets", bytes >> 20, n);
        }

        PortalDimRenderContext.endFrameAll();
    }

    /**
     * 主相机屏幕棱锥的 5 个半空间（世界坐标，inside ≥ 0）：四侧各带 10% 边距
     * （盖疾跑 FOV 的视角增宽）+ near=0.05（与投影一致）。每帧一次，全部门共用。
     * 平面从视空间旋转到世界空间：value = n_v·(R·p − R·eye) + c = (Rᵀn_v)·p + (c − n_w·eye)。
     */
    private static float[][] screenPlanes(CameraRenderState camera, Vec3 eyeEff) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());
        float t = (float) Math.tan(Math.toRadians(mc.options.fov().get().floatValue()) * 0.5f) * 1.1f;
        float ta = t * winW / winH;
        float[][] viewPlanes = {
                { 1, 0, -ta, 0 },   // 左缘：x ≥ z·ta
                { -1, 0, -ta, 0 },  // 右缘
                { 0, 1, -t, 0 },    // 下缘
                { 0, -1, -t, 0 },   // 上缘
                { 0, 0, -1, -0.05f } // near
        };
        Matrix4f rotT = new Matrix4f(camera.viewRotationMatrix).transpose();
        Vector3f n = new Vector3f();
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

    /**
     * 门洞四角裁进屏幕棱锥（Sutherland–Hodgman，凸多边形 × 半空间，≤9 顶点）。
     * 返回空 = 整扇门在屏外或身后——本帧连 offscreen 都不用渲。
     */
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

    /**
     * FBO 需求尺寸 = σ(poly) ∪ σ(R) 的屏幕包围盒，夹在 [1, 窗口]。
     * R = poly 在门坐标（右/上轴）的包围矩形 = 视锥实际钉扎范围；按 σ(R) 定尺寸，
     * 屏上密度恒≈1。量化/下限/显存上限全在 {@link PortalCamera.Framebuffer} 的
     * grow 里，这里不做重分配策略——上限天然 ≤ 窗口。
     */
    private static int[] visibleFootprintPx(CacheEntry entry, List<Vec3> poly, Matrix4f view, Matrix4f proj) {
        var mc = Minecraft.getInstance();
        int winW = Math.max(1, mc.getWindow().getWidth());
        int winH = Math.max(1, mc.getWindow().getHeight());

        // R：poly 在门坐标的包围矩形（hole 是 rA/up 上的矩形，poly ⊆ hole → R ⊆ hole）
        Direction facing = entry.facing;
        Vec3 rA = new Vec3(facing.getClockWise().getStepX(), 0, facing.getClockWise().getStepZ());
        Vec3 center = entry.hole.tl().add(entry.hole.tr()).add(entry.hole.br()).add(entry.hole.bl()).scale(0.25);
        double uMin = Double.MAX_VALUE, uMax = -Double.MAX_VALUE;
        double vMin = Double.MAX_VALUE, vMax = -Double.MAX_VALUE;
        for (Vec3 p : poly) {
            Vec3 rel = p.subtract(center);
            uMin = Math.min(uMin, rel.dot(rA));
            uMax = Math.max(uMax, rel.dot(rA));
            vMin = Math.min(vMin, rel.y);
            vMax = Math.max(vMax, rel.y);
        }
        float[] bb = {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        for (Vec3 p : poly) { // 裁剪保证在屏内 + near 前，直接投影
            projectInto(bb, p, view, proj, SCRATCH_V3, SCRATCH_P4);
        }
        for (double[] uv : new double[][]{{uMin, vMin}, {uMax, vMin}, {uMax, vMax}, {uMin, vMax}}) {
            // R 四角可能落到 near 后（包围盒松弛），projectInto 内部过滤
            projectInto(bb, center.add(rA.scale(uv[0])).add(0, uv[1], 0), view, proj, SCRATCH_V3, SCRATCH_P4);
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
        if (-v3.z <= 0.05f) return;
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
        if (buffer != null) {
            try {
                buffer.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 请求作废门洞缓存（资源重载时调）。下一帧 {@link #renderOffscreenPass} 消费并重建。 */
    public void requestInvalidate() {
        invalidateRequested = true;
    }

    /**
     * 单门整帧渲染：vanilla 提取+绘制，输出进该门的 FBO。
     *
     * <p>视角端三件套（PortalCamera / 钉洞 Frustum / 穿门多边形映射）原样保留——
     * computeQuadUvs 依赖 quadVp 入缓存。内容端全部交给
     * {@link PortalDimRenderContext#render}（per-dim 复用的 lr2/extractor2/cam2；
     * fog / 投影 UBO / 帧资源池为全维度共享）。
     *
     * <p>闸门联动：{@link PortalDimRenderContext#obtain} 干旱期对「需要新建」
     * 的维度返回 null、{@link PortalDimRenderContext#render} 入口有保险带——
     * 两条失败路径都返回 false，quadVp 保持上帧值，冻结显示的 UV 与
     * 上帧 FBO 内容继续自洽（先写 quadVp 再拒绘会让新 UV 采旧画面，贴回错位）。
     */
    private boolean doRenderToTarget(CacheEntry entry, CameraRenderState camera, List<Vec3> localPoly, Vec3 eyeEff) {
        ClientLevel prepared = entry.sourceLevel;
        PortalDimRenderContext ctx = PortalDimRenderContext.obtain(prepared);
        if (ctx == null) return false; // 干旱期不新建上下文：本帧该门无门景，冻结显示兜底

        PortalCamera portalCam = new PortalCamera(
                entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, eyeEff);

        // 可见多边形穿门映射到对侧门平面——视锥只钉这片，而不是整个门洞
        List<Vec3> remotePoly = new ArrayList<>(localPoly.size());
        for (Vec3 p : localPoly) {
            remotePoly.add(PortalCamera.mapThroughPortal(
                    entry.hole, entry.facing, entry.remoteHole, entry.remoteFacing, p));
        }

        PortalCamera.Frustum frustum = new PortalCamera.Frustum(portalCam, remotePoly, entry.remoteHole, camera.depthFar);
        if (!frustum.valid) {
            return false;
        }

        if (!ctx.render(portalCam, frustum, entry.framebuffer.getTarget(),
                entry.framebuffer.width(), entry.framebuffer.height(), camera)) {
            return false;
        }
        entry.quadVp = new Matrix4f(frustum.projectionMatrix).mul(portalCam.viewMatrix);
        return true;
    }

    /**
     * 主相机屏幕棱锥的有效眼位。26.3 的视角摇晃（bob）以视图空间平移乘进投影矩阵，
     * 等价于相机位于 pos − R⁻¹·t；FBO 视锥必须用这个眼位，否则门内画面相对
     * 门框有 bob 幅度的错位，贴门时被放大成剧烈晃动。
     */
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
                .transpose(new Matrix4f())
                .transformPosition(new Vector3f(tX, tY, 0.0F));
        return new Vec3(camera.pos.x - worldBob.x, camera.pos.y - worldBob.y, camera.pos.z - worldBob.z);
    }

    /**
     * 主 pass：FBO 画面贴回门洞 quad。
     *
     * <p>UV 由对面门洞 4 角点经本帧视锥投影得出（正对门中心时退化为 0..1；
     * 斜视时 quad 对应 FBO 的斜投影梯形本身，楔形清屏区与透视畸变一并消除）。
     * GPU 对平面 quad 透视校正插值，4 角正确即整幅 homography 正确。
     * 冻结显示的门沿用上帧 quadVp——与上帧 FBO 内容自洽，
     * UV 映射依旧正确（有界的视差滞后，无撕裂）。
     *
     * <p>不受闸门约束：本 pass 无大额分配（quadBuffer 复用，仅几十字节），
     * 且干旱期冻结门全靠这里把上帧画面贴回门洞。
     */
    public void renderPortalQuad(RenderPass pass) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;

        var camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;

        var projection = RenderSystem.getProjectionMatrixBuffer();
        if (projection != null) pass.setUniform("Projection", projection);

        Matrix4f camMat = new Matrix4f(camera.viewRotationMatrix);
        camMat.translate((float) -camera.pos.x, (float) -camera.pos.y, (float) -camera.pos.z);
        var transform = RenderSystem.getDynamicUniforms().writeTransform(
                camMat, new Vector4f(1, 1, 1, 1), new Vector3f(), new Matrix4f());
        pass.setUniform("DynamicTransforms", transform);

        // 管线全程同一个，出循环（原来每门 setPipeline 一次）
        var pipeline = RenderSystem.getCompiledPipeline(PORTAL_PLANE);
        pass.setPipeline(pipeline);

        for (CacheEntry entry : cache.values()) {
            if (!entry.activeThisFrame) continue;
            if (entry.framebuffer == null || entry.hole == null) continue;
            if (entry.quadVp == null) continue;

            float[][] uvs = computeQuadUvs(entry);
            if (entry.quadBuffer == null || entry.quadHole != entry.hole
                    || quadAlphaOf(entry) != entry.lastQuadAlpha
                    || uvsChanged(uvs, entry.lastQuadUvs)) {
                // 复用 GpuBuffer，只覆写数据：转视角时 UV 每帧变，原来走
                // close → createBuffer → 上传的循环，纯驱动端 churn
                ByteBufferBuilder bb = new ByteBufferBuilder(256);
                try {
                    BufferBuilder builder = new BufferBuilder(
                            bb, PrimitiveTopology.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
                    int color = ARGB.color((int) (entry.fadeAlpha * 255.0f), 255, 255, 255);
                    putQuadVertex(builder, entry.hole.tl(), uvs[0][0], uvs[0][1], color);
                    putQuadVertex(builder, entry.hole.bl(), uvs[3][0], uvs[3][1], color);
                    putQuadVertex(builder, entry.hole.br(), uvs[2][0], uvs[2][1], color);
                    putQuadVertex(builder, entry.hole.tr(), uvs[1][0], uvs[1][1], color);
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
                entry.lastQuadAlpha = quadAlphaOf(entry);
                entry.lastQuadUvs = flattenUvs(uvs);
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

    /**
     * 门洞 4 角的 FBO 采样 UV。角对应由 180° 旋转穿门映射推导：
     * 本地 tl ↔ 远端 tr、tr ↔ tl、br ↔ bl、bl ↔ br（虚拟相机从远端门洞背面朝 fB 看）。
     * 返回下标：0=tl, 1=tr, 2=br, 3=bl。
     */
    private static float[][] computeQuadUvs(CacheEntry entry) {
        Matrix4f vp = entry.quadVp;
        Vec3[] remoteCorners = {
                entry.remoteHole.tr(), // ↔ 本地 tl
                entry.remoteHole.tl(), // ↔ 本地 tr
                entry.remoteHole.bl(), // ↔ 本地 br
                entry.remoteHole.br()  // ↔ 本地 bl
        };
        float[][] uvs = new float[4][2];
        for (int i = 0; i < 4; i++) {
            Vec3 c = remoteCorners[i];
            SCRATCH_V3.set((float) c.x, (float) c.y, (float) c.z);
            vp.transformProject(SCRATCH_V3);
            uvs[i][0] = SCRATCH_V3.x * 0.5f + 0.5f;
            uvs[i][1] = SCRATCH_V3.y * 0.5f + 0.5f;
        }
        return uvs;
    }

    private static boolean uvsChanged(float[][] uvs, float[] last) {
        if (last == null) return true;
        int k = 0;
        for (float[] uv : uvs) {
            if (uv[0] != last[k++] || uv[1] != last[k++]) return true;
        }
        return false;
    }

    private static float[] flattenUvs(float[][] uvs) {
        float[] flat = new float[8];
        for (int i = 0; i < 4; i++) {
            flat[i * 2] = uvs[i][0];
            flat[i * 2 + 1] = uvs[i][1];
        }
        return flat;
    }

    private static float quadAlphaOf(CacheEntry entry) {
        return entry.fadeAlpha;
    }

    private static void putQuadVertex(BufferBuilder builder, Vec3 worldPos, float u, float v, int color) {
        builder.addVertex((float) worldPos.x, (float) worldPos.y, (float) worldPos.z)
                .setUv(u, v)
                .setColor(color);
    }

    /**
     * mask 消费的本帧孔洞集合：只含 activeThisFrame（与 quad 同源，含冻结显示门）；
     * fade 进行中（alpha &lt; 1）摘出，让洞后真实地形透出配合半透明 quad。
     * 必须在同一帧 renderOffscreenPass 之后调用。
     */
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