package doctor_m.client.tardis.portal;


import com.mojang.blaze3d.pipeline.RenderTarget;

/**
 * 门户离屏 pass 的 ThreadLocal 窗口。
 *
 * <p>窗口内置位的 RenderTarget 会被 GameRendererMixin 注入到
 * {@code mainRenderTarget()} 的返回值（覆盖 LevelRenderer/SkyRenderer/OIT/
 * depthBounds 全部 8 个调用点）；同时充当 executeSolid 注入的重入闸门——
 * lr2 渲染期间遮罩/门面注入必须静默，否则 FBO 自采样 + 主相机状态污染。
 *
 * <p>只在渲染线程、只在 lr2.render() 调用窗口内非空，窗口外零开销。
 */
public final class PortalTarget {

    private static final ThreadLocal<RenderTarget> CURRENT = new ThreadLocal<>();

    private PortalTarget() {}

    public static void push(RenderTarget target) {
        CURRENT.set(target);
    }

    public static RenderTarget current() {
        return CURRENT.get();
    }

    public static boolean active() {
        return CURRENT.get() != null;
    }

    public static void pop() {
        CURRENT.remove();
    }
}
