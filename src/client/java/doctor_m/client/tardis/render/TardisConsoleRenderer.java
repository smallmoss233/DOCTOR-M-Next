package doctor_m.client.tardis.render;

import com.mojang.blaze3d.vertex.PoseStack;
import doctor_m.block.TardisConsoleBlock;
import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.client.tardis.console.ConsoleAnimationController;
import doctor_m.tardis.console.TardisConsoleAppearance;
import doctor_m.tardis.console.TardisConsoleRegistry;
import mosslib.core.bedrock.BedrockAnimationModel;
import mosslib.core.bedrock.BedrockCache;
import mosslib.core.bedrock.BedrockModelRef;
import mosslib.core.render.BedrockRenderPipeline;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

/**
 * 控制台渲染器。
 *
 * <p>动画分两层：
 * <ul>
 *   <li><b>主循环</b>：循环动画，由 TARDIS 状态驱动选择 clip（idle / 起飞循环），
 *       状态切换时从状态变化时刻起播。</li>
 *   <li><b>控件动画</b>：每个控件实体驱动它绑定的骨骼，非循环，通过
 *       {@code controlOverrides} 与主循环叠加共存，互不影响。</li>
 * </ul>
 *
 * <h2>时钟设计（别改回去）</h2>
 * <ul>
 *   <li>循环动画时钟<b>不锚 BE 实例</b>：门户对侧维度的 prepared ClientLevel 会被预加载池
 *       换血重建（全新 BE 实例），以 BE 为键的相位表会被反复重建 → 时间反复归零 →
 *       门户里永远停在起始帧（门渲染器与旧版控制台都踩过这个坑）。</li>
 *   <li>idle 用全局时钟，相位与「首次可见」无关；起飞循环用 <b>(维度, 坐标)</b> 键记录
 *       状态沿（跨池换血存活），从起飞那一刻起播。</li>
 *   <li>动画文件的 loop 标志不可改 → <b>代码级循环兜底</b>：所有循环动画统一走
 *       「探测 + 取模」，loop 标志写什么都不影响。</li>
 * </ul>
 *
 * <h2>模型加载</h2>
 * 首次 miss 会在渲染线程同步做磁盘 IO，应在控制台首次进入视距前
 * {@link BedrockCache#preload} 预热资源——<b>包括起飞动画 clip</b>，
 * 起飞瞬间才首次 miss 会在最扎眼的时刻卡一帧。
 */
public class TardisConsoleRenderer implements BlockEntityRenderer<TardisConsoleBlockEntity, TardisConsoleRenderState> {

    public TardisConsoleRenderer(BlockEntityRendererProvider.Context ctx) {}

    @Override
    public TardisConsoleRenderState createRenderState() {
        return new TardisConsoleRenderState();
    }

    // ---- 主循环状态沿：(维度, 坐标) 键，跨池换血存活 ----
    private record ConsoleKey(ResourceKey<Level> dimension, BlockPos pos) {}
    private record FlyingState(boolean flying, long edgeNs, long lastSeenMs) {}
    private static final Map<ConsoleKey, FlyingState> FLYING_STATES = new HashMap<>();
    private static long lastSweepMs;
    private static final long STATE_TTL_MS = 10_000L;

    // ---- 循环周期探测缓存：动画文件 loop 标志不可改 → 代码级循环兜底 ----
    // key = 动画文件#clip名，探测只跑一次。开发期热重载资源后需清缓存。
    private static final Map<String, Float> LOOP_WRAP_SEC = new HashMap<>();

    @Override
    public void extractRenderState(TardisConsoleBlockEntity be, TardisConsoleRenderState state, float partialTicks, Vec3 cameraPos, ModelFeatureRenderer.CrumblingOverlay breakProgress) {
        BlockEntityRenderer.super.extractRenderState(
                be, state, partialTicks, cameraPos, breakProgress);

        state.appearanceId = be.getAppearanceId();
        BlockState s = be.getBlockState();
        if (s.getBlock() instanceof TardisConsoleBlock) {
            state.facing = s.getValue(TardisConsoleBlock.FACING);
        }

        TardisConsoleAppearance ca = TardisConsoleRegistry.get(be.getAppearanceId());
        state.appearance = ca;
        if (ca == null) {
            state.loopAnimName = null;
            state.loopElapsedSec = 0.0f;
            state.controlOverrides = Map.of();
            return;
        }

        // ---- 状态驱动的主循环选择 ----
        long nowNs = System.nanoTime();
        long nowMs = Util.getMillis();

        boolean flying = be.isFlying();
        String takeoff = ca.takeoffAnimation();
        // 未配起飞动画的外观回落到 idle
        String loopAnim = (flying && takeoff != null) ? takeoff : ca.idleAnimation();
        state.loopAnimName = loopAnim;

        float t;
        if (flying) {
            // 起飞循环：从「状态变化时刻」起播
            t = (nowNs - flyingEdgeOrInit(be, flying, nowNs, nowMs)) / 1_000_000_000f;
        } else {
            // idle：全局时钟，相位与「首次可见」无关（避免池换血归零）
            t = (nowNs % 3_600_000_000_000L) / 1_000_000_000f;
        }

        // 代码级循环：非循环动画超时长采样会钳在末尾（≈时长），两次探测同值 → 自己取模；
        // 循环动画两次探测值差 0.5 → 不处理（或 render 内部已取模，预取模也是无害 no-op）
        String wrapKey = ca.animation() + "#" + loopAnim;
        Float w = LOOP_WRAP_SEC.get(wrapKey);
        if (w == null) {
            w = probeWrapSec(ca, loopAnim);
            LOOP_WRAP_SEC.put(wrapKey, w);
        }
        if (w > 0.0f) t %= w;
        state.loopElapsedSec = t;

        // ---- 控件动画 overrides（与主循环叠加共存，互不影响）----
        Map<String, BedrockAnimationModel.Animation> clips = BedrockCache.animations(ca.animation());
        state.controlOverrides = ConsoleAnimationController.buildOverrides(be, clips, ca);
    }

    /** 资源重载后调用：清循环周期探测缓存（动画时长可能已变）。 */
    public static void invalidateAnimCaches() {
        LOOP_WRAP_SEC.clear();
    }

    /**
     * 起飞循环的起播时刻：首见或 flying 状态沿时记为当前时刻；否则沿用已记录的沿。
     * (维度, 坐标) 为键，prepared ClientLevel 换血重建后记录仍存活。
     */
    private static long flyingEdgeOrInit(TardisConsoleBlockEntity be, boolean flying, long nowNs, long nowMs) {
        Level level = be.getLevel();
        if (level == null) return nowNs;
        ConsoleKey key = new ConsoleKey(level.dimension(), be.getBlockPos());
        FlyingState fs = FLYING_STATES.get(key);
        if (fs == null || fs.flying() != flying) {
            fs = new FlyingState(flying, nowNs, nowMs);
        } else {
            fs = new FlyingState(flying, fs.edgeNs(), nowMs);
        }
        FLYING_STATES.put(key, fs);
        if (nowMs - lastSweepMs >= STATE_TTL_MS) {
            lastSweepMs = nowMs;
            FLYING_STATES.entrySet().removeIf(e -> nowMs - e.getValue().lastSeenMs() > STATE_TTL_MS);
        }
        return fs.edgeNs();
    }

    /** 需手动循环时返回循环周期（秒）；动画本身会循环则返回 0。 */
    private static float probeWrapSec(TardisConsoleAppearance ca, String animName) {
        try {
            BedrockRenderPipeline.SampledAnim a =
                    BedrockRenderPipeline.sample(ca.animation(), animName, 1.0e4f);
            BedrockRenderPipeline.SampledAnim b =
                    BedrockRenderPipeline.sample(ca.animation(), animName, 1.0e4f + 0.5f);
            if (a == null || b == null) return 0.0f;
            boolean clamped = Math.abs(a.time() - b.time()) < 1.0e-4f;
            float end = a.time();
            return (clamped && end > 0.05f && end < 3_600.0f) ? end : 0.0f;
        } catch (RuntimeException e) {
            return 0.0f;
        }
    }

    @Override
    public void submit(TardisConsoleRenderState state, PoseStack poseStack, SubmitNodeCollector collector, CameraRenderState camera) {
        TardisConsoleAppearance ca = state.appearance;
        if (ca == null || state.loopAnimName == null) return;

        BedrockModelRef ref = BedrockRenderPipeline.resolve(ca.geometry(), ca.texture());
        if (ref == null) return;

        BedrockRenderPipeline.SampledAnim sa = BedrockRenderPipeline.sample(
                ca.animation(), state.loopAnimName, state.loopElapsedSec);
        BedrockRenderPipeline.render(
                poseStack,
                collector,
                ref,
                sa.anim(),
                sa.time(),
                state.controlOverrides,
                state.facing,
                ca.modelFacing(),
                ca.offsetX(),
                ca.offsetY(),
                ca.offsetZ(),
                ca.scale(),
                state.lightCoords,
                RenderTypes.cutoutMovingBlock(),
                1.0f);
    }
}