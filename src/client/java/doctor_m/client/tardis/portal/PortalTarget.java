package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.ArrayDeque;
import net.minecraft.world.attribute.EnvironmentAttributeProbe;

/**
 * 门户离屏 pass 的 ThreadLocal 作用域：目标栈 + 深度计数 + 光照贴图槽 + 环境属性探针槽。
 *
 * <p>窗口内置位的 RenderTarget 由 GameRendererMixin 注入 {@code mainRenderTarget()}（8 个调用点）；
 * 光照贴图 view 由同一个 Mixin 注入 {@code lightmap()} / {@code levelLightmap()}。
 *
 * <p>{@link #active()} 是唯一「正在离屏渲染」开关：FrustumMixin 跳过 offsetToFullyIncludeCameraCube，
 * captureMainProjection 丢弃门户投影，别污染 bob 补偿历史。
 *
 * <p>★ 探针槽独立于窗口栈：只在 LightmapRenderStateExtractor.extract 前后压/弹，
 * 免得窗口内别的 vanilla 代码误拿门户探针。
 */
public final class PortalTarget {

    private static final ThreadLocal<ArrayDeque<RenderTarget>> STACK = ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<ArrayDeque<GpuTextureView>> LIGHTMAP = ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<ArrayDeque<EnvironmentAttributeProbe>> PROBE = ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    private PortalTarget() {}

    /** try-with-resources 用，close 可重入。 */
    public static final class Scope implements AutoCloseable {
        private boolean closed;
        /** 本 Scope 是否往 LIGHTMAP 栈压过项；没压过就不动它 */
        private final boolean hasLightmap;

        private Scope(boolean hasLightmap) {
            this.hasLightmap = hasLightmap;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (hasLightmap) {
                LIGHTMAP.get().poll();
            }
            STACK.get().poll();
            int d = DEPTH.get() - 1;
            if (d <= 0) {          // 空栈回收 ThreadLocal
                STACK.remove();
                LIGHTMAP.remove();
                DEPTH.remove();
            } else {
                DEPTH.set(d);
            }
        }
    }

    public static Scope open(RenderTarget target) {
        return open(target, null);
    }

    /** @param lightmap 窗口内绑定的光照贴图 view；null = 不覆盖，仍用 vanilla 那张 */
    public static Scope open(RenderTarget target, GpuTextureView lightmap) {
        STACK.get().push(target);   // target 为 null 在这里抛，不会留下半开的 Scope
        boolean hasLightmap = lightmap != null;
        if (hasLightmap) {
            LIGHTMAP.get().push(lightmap);
        }
        DEPTH.set(DEPTH.get() + 1);
        return new Scope(hasLightmap);
    }

    /** GameRendererMixin 读：当前该往哪个 target 画。 */
    public static RenderTarget current() {
        return STACK.get().peek();
    }

    /** GameRendererMixin 读：窗口内的光照贴图 view；null = 用 vanilla 的。 */
    public static GpuTextureView currentLightmap() {
        return LIGHTMAP.get().peek();
    }

    /** 唯一的「离屏中」开关。 */
    public static boolean active() {
        return DEPTH.get() > 0;
    }

    // ★ 新增：光照贴图提取用的环境属性探针槽（CameraMixin 读）
    public static void pushProbe(EnvironmentAttributeProbe probe) {
        PROBE.get().push(probe);
    }

    public static void popProbe() {
        ArrayDeque<EnvironmentAttributeProbe> s = PROBE.get();
        s.poll();
        if (s.isEmpty()) PROBE.remove();
    }

    /** null = 不覆盖，仍用 vanilla 主相机自己的探针。 */
    public static EnvironmentAttributeProbe currentProbe() {
        return PROBE.get().peek();
    }
}