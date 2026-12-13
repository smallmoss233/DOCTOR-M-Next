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
 * 簿记（淘汰清扫、优先级表、冻结标记、池代际轮转）干旱期照常运行。
 * 超时强推帧只刷最近一扇门（{@link CommitGate#forcedOpen}）。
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
        /** 本帧是否上屏——mask 与 quad 的唯一事实来源，两边不得各自剔除。 */
        boolean activeThisFrame;
        /** 本帧 FBO 是否实际刷新（渲染表选中）。上屏但未刷新 = 冻结显示。 */
        boolean renderedThisFrame;
        /** 最近一次 FBO 实际刷新时刻——渲染表的饥饿时钟；0 = 从未渲染（首见最饿）。 */
        long lastRenderMs;
        /** 本门对侧维度（预加载数据源查询键）。null = 服务端未同步，本轮不渲染。 */
        Identifier counterpartDim;
        /** 最近一次实际上屏时刻——空闲 FBO 显存回收 + 闲置整条回收依据。 */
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
    private long lastFboStatMs;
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

    public void trackActiveDoor(TardisDoorBlockEntity door) {
        if (door.getLevel() != null && door.getLevel() == Minecraft.getInstance().level) {
            activeDoors.add(door);
        }
    }

    public void renderOffscreenPass() {
        var mc = Minecraft.getInstance();
        if (mc.level == null) {
            // ★ 修复：原实现直接 return，跳过末尾 endFrameAll。
            //   断线/加载屏期间共享池代际不转，飞行资源不释放，下次进世界时
            //   可能压着旧代资源挤占新的。这里补一次代际轮转。
            PortalDimRenderContext.endFrameAll();
            return;
        }

        // ===== 资源重载后作废门洞缓存 =====
        if (invalidateRequested) {
            invalidateRequested = false;
            for (CacheEntry e : cache.values()) {
                e.hole = null;
                e.remoteHole = null;
                e.lastQuadUvs = null;
            }
            holeRevision++;
        }

        // ===== 内存闸门 =====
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

            // 登记必须放在 portalLevelFor 判空之前：池里还没有这个维度时恰恰最需要优先级。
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

        // ===== 冻结显示配套：上屏洞集合变化必须 bump holeRevision =====
        // ★ 修复：原实现 hashCode 求和，A+B == B+A 会让「交换两门洞」漏检。
        //   Objects.hash 链式组合，交换/增减/内容变化都能检测到。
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
        for (Vec3 p : poly) {
            projectInto(bb, p, view, proj, SCRATCH_V3, SCRATCH_P4);
        }
        for (double[] uv : new double[][]{{uMin, vMin}, {uMax, vMin}, {uMax, vMax}, {uMin, vMax}}) {
            // R 四角可能落到 near 后（包围盒松弛）。★ 修复：projectInto 内部
            // 会把 near 后的点沿视线拉到近平面再投影，而非丢弃——原实现丢弃
            // 让包围盒偏小，FBO 尺寸不足，贴脸斜视时门内画面边缘出黑洞。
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
        // ★ 修复：near 后的点不再丢弃，沿相机视线拉到近平面再投影。
        //   原实现 `if (-v3.z <= 0.05f) return;` 会让包围盒丢角，FBO 偏小。
        if (-v3.z <= 0.05f) {
            if (-v3.z <= 1.0e-6f) return;   // 点在相机平面上或之后：方向无效，放弃
            v3.mul(0.05f / -v3.z);          // 视图空间沿 -Z 缩放到 near 平面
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
        if (buffer != null) {
            try {
                buffer.close();
            } catch (Exception ignored) {
            }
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
        if (!frustum.valid) {
            return false;
        }
        PortalDimRenderContext ctx = PortalDimRenderContext.obtain(entry.sourceLevel);
        if (ctx == null) return false;
        if (!ctx.render(portalCam, frustum, entry.framebuffer.getTarget(), entry.framebuffer.width(), entry.framebuffer.height(), camera)) {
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
                .transpose(new Matrix4f())
                .transformPosition(new Vector3f(tX, tY, 0.0F));
        return new Vec3(camera.pos.x - worldBob.x, camera.pos.y - worldBob.y, camera.pos.z - worldBob.z);
    }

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

    private static float[][] computeQuadUvs(CacheEntry entry) {
        Matrix4f vp = entry.quadVp;
        Vec3[] remoteCorners = {
                entry.remoteHole.tr(),
                entry.remoteHole.tl(),
                entry.remoteHole.bl(),
                entry.remoteHole.br()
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

    /**
     * ★ 修复：浮点精确比较改为 epsilon。原实现 `uv[0] != last[k++]`
     * 在静止视角下浮点尾部噪声也会触发 quad buffer 重建 + map/unmap，
     * Vulkan 上 map 非持久化内存可能触发同步。1e-5 对应亚像素级变化，视觉无感。
     */
    private static boolean uvsChanged(float[][] uvs, float[] last) {
        if (last == null) return true;
        int k = 0;
        for (float[] uv : uvs) {
            if (Math.abs(uv[0] - last[k++]) > 1e-5f || Math.abs(uv[1] - last[k++]) > 1e-5f) return true;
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