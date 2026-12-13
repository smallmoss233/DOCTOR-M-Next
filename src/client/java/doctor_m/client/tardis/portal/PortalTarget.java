package doctor_m.client.tardis.portal;


import com.mojang.blaze3d.pipeline.RenderTarget;

import java.util.ArrayDeque;

/**
 * 门户离屏 pass 的 ThreadLocal 窗口。
 *
 * <p>窗口内置位的 RenderTarget 会被 GameRendererMixin 注入到
 * {@code mainRenderTarget()} 的返回值（覆盖 LevelRenderer/SkyRenderer/OIT/
 * depthBounds 全部 8 个调用点）；同时充当 executeSolid 注入的重入闸门——
 * lr2 渲染期间遮罩/门面注入必须静默，否则 FBO 自采样 + 主相机状态污染。
 *
 * <p>★ 修复：从单值 ThreadLocal 改为栈。原实现 pop() 直接 remove()，
 * 若未来出现嵌套 push（例如两个 mod 同时进离屏 pass，或本 mod 未来加
 * 递归门户），外层目标会被误清空。当前调用方都是单层，用栈语义上更安全，
 * 且空栈时移除 ThreadLocal 防泄漏。
 *
 * <p>只在渲染线程、只在 lr2.render() 调用窗口内非空，窗口外零开销。
 */
public final class PortalTarget {

    private static final ThreadLocal<ArrayDeque<RenderTarget>> STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    private PortalTarget() {}

    public static void push(RenderTarget target) {
        STACK.get().push(target);
    }

    public static RenderTarget current() {
        return STACK.get().peek();
    }

    public static boolean active() {
        return !STACK.get().isEmpty();
    }

    public static void pop() {
        ArrayDeque<RenderTarget> s = STACK.get();
        s.poll();
        if (s.isEmpty()) {
            // ★ 修复：空栈时回收 ThreadLocal，避免渲染线程长期持有空 deque
            STACK.remove();
        }
    }
}