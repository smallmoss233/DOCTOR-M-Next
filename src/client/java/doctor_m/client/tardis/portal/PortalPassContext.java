package doctor_m.client.tardis.portal;

/**
 * Portal 离屏渲染期间的主线程标记。
 *
 * <p>用途：{@code FrustumMixin} 在 portal pass 期间跳过 vanilla 的
 * {@code offsetToFullyIncludeCameraCube}。
 *
 * <p>为什么需要跳过：portal 视锥是钉洞斜投影视锥——m20/m21 非零，破坏了
 * vanilla「viewVector = matrix^T * (0,0,1,0) 等于真实视线方向」的假设。
 * offset 沿错误的 viewVector 倒退相机，把 camX 退到离真实虚拟相机很远的
 * 位置。后续 cubeInFrustum 用错误的 camX 计算相对坐标——近处区块相对位置
 * 变化最大，被错误剔除（用户实测「越远越近被剔除」）。
 *
 * <p>no-op 后：camX 保持真实虚拟相机位置，剔除用正确相对坐标，标准距离
 * 剔除恢复正常（远处区块先被剔除）。
 *
 * <p>为什么可以 no-op：主视角需要 offset 是为了「保证玩家脚下区块不被
 * 剔除」；portal 的虚拟相机不在玩家脚下，它所在 cube 在门洞前方（视锥外），
 * 本就不该被渲染，没有任何需要保护的理由。
 *
 * <p>为什么 ThreadLocal：空时零开销，未来若提取挪到异步线程也零污染。
 */
public final class PortalPassContext {

    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

    private PortalPassContext() {}

    public static void push() { ACTIVE.set(Boolean.TRUE); }
    public static void pop()  { ACTIVE.remove(); }
    public static boolean isActive() { return ACTIVE.get() != null; }
}