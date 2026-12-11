package doctor_m.client.tardis.portal;

import doctor_m.tardis.stp.StpConfig;

import java.lang.management.ManagementFactory;

/**
 * 传送帧内存闸门（commit 断路器）：重活开跑前看一眼系统可用 commit，
 * 低于地板就先等等——让池子回血，而不是把最后几 MB 也吃掉、
 * 撞死在 vkCreateImage / Chunk::new 上。
 *
 * <p>保护范围（诚实声明）：只管「本 mod 追加的重活」——离屏门户渲染、
 * FBO 重建、对侧渲染上下文建立。vanilla 自己的 handover 不可延迟，
 * JIT 编译线程的 arena 也不归我们管。闸门把「mod 补刀」的概率降到最低；
 * 池子若被别的进程吃干，超时后仍会硬着头皮上——那时的崩溃，
 * 日志里会明确写着「闸门超时强推」，责任归属一目了然。
 *
 * <p>状态机：OK →(avail &lt; FLOOR)→ DEFER →(avail ≥ FLOOR+HYSTERESIS 或超时)→ OK。
 * 滞回防抖；超时保活；fail-open——量表读不出来一律放行，
 * 监控故障不能变成功能故障。
 *
 * <p>超时强推的那一帧额外暴露 {@link #forcedOpen()}：让调用方能把
 * 「强推帧」降级为最小必要工作量（见其 Javadoc），避免救助帧本身
 * 成为压垮池子的最后一根稻草。
 *
 * <p>仅渲染线程使用，无同步。
 */
public final class CommitGate {
    private CommitGate() {}

    // ================= 调参区 =================
    /** 进闸地板（MB）：可用 commit 低于此值开始 defer。
     *  传送帧瞬时需求（section 编译 + FBO + framegraph 池）约 300–600MB，
     *  1GB 留了一倍余量；健康机器常态远高于此，闸门不触发。 */
    public static long floorMb = 1024;
    /** 滞回带宽（MB）：回血必须超过 floor + 此值才恢复，防阈值附近每帧抖动。 */
    public static long hysteresisMb = 512;
    /** 最长静帧（ms）：等不到回血就强制放行一帧。
     *  持续干旱下退化为「每 maxDeferMs 强推一帧」的脉冲模式。 */
    public static long maxDeferMs = 2000;
    /** 采样间隔（ms）。GlobalMemoryStatusEx 很便宜，但没必要每帧问。 */
    private static final long SAMPLE_INTERVAL_MS = 250;

    // ================= 状态（仅渲染线程） =================
    // 全限定名：避免和 java.lang.management.OperatingSystemMXBean 撞名
    private static final com.sun.management.OperatingSystemMXBean OS =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    /** 缓存的可用 commit（字节）；Long.MAX_VALUE = 未知 → fail-open 放行。 */
    private static long availBytes = Long.MAX_VALUE;
    private static long lastSampleMs = Long.MIN_VALUE;
    private static long deferStartMs = -1;
    private static boolean tripLogged;
    /** 超时强推帧闩锁：仅强推那一帧为 true，下帧 beginFrame 复位。 */
    private static boolean forcedLatch;

    /** 每帧进入离屏通道前调<b>一次</b>：刷新采样并推进状态机。 */
    public static void beginFrame() {
        forcedLatch = false;                    // 帧首复位：闩锁只存活一帧
        long now = System.currentTimeMillis();
        if (now - lastSampleMs >= SAMPLE_INTERVAL_MS) {
            lastSampleMs = now;
            availBytes = sampleAvailableCommitBytes();
        }
        long availMb = availBytes == Long.MAX_VALUE ? Long.MAX_VALUE : availBytes >> 20;
        if (deferStartMs < 0) {
            if (availMb < floorMb) {
                deferStartMs = now;
                if (!tripLogged) {
                    tripLogged = true;
                    StpConfig.warn("[commit gate] tripped: available {}MB < floor {}MB — deferring portal work", availMb, floorMb);
                }
            }
        } else if (availMb >= floorMb + hysteresisMb) {
            deferStartMs = -1;
            tripLogged = false;
            StpConfig.info("[commit gate] released: {}MB available", availMb);
        } else if (now - deferStartMs >= maxDeferMs) {
            deferStartMs = -1;
            tripLogged = false;
            forcedLatch = true;
            StpConfig.warn("[commit gate] timeout after {}ms at {}MB — forcing one frame. 若随后崩溃：池子是被其它进程吃干的，不是本 mod",
                    maxDeferMs, availMb);
            // 放行只管本帧。下一帧若仍低于地板会重新进闸——
            // 持续干旱下即「每 maxDeferMs 强推一帧」的脉冲模式。
        }
    }

    /** 本帧重活是否放行。先 beginFrame() 再查。 */
    public static boolean allowHeavyWork() {
        return deferStartMs < 0;
    }

    /** 本帧是否为「超时强推」帧。强推帧只放行最小必要工作量——
     *  PortalViewManager 只刷最近一扇门，救助帧自己不能变成压垮池子的那根稻草。
     *  仅当 {@link #allowHeavyWork()} 为 true 时才可能为 true；非强推的
     *  正常放行帧一律返回 false。 */
    public static boolean forcedOpen() {
        return forcedLatch;
    }

    /** 断线/离开世界时调（和 releaseAll 同一处）：状态归零，
     *  别带着 defer 计时进新世界。 */
    public static void reset() {
        deferStartMs = -1;
        tripLogged = false;
        forcedLatch = false;
        lastSampleMs = Long.MIN_VALUE;   // 下帧强制重采样
    }

    /**
     * 可用 commit 采样。Windows 上 HotSpot 把 getFreeSwapSpaceSize 映射到
     * GlobalMemoryStatusEx.ullAvailPageFile（≈ 本进程还能 commit 的量，
     * 是系统可用 commit 的保守近似）——零依赖，但语义请用校准代码验一次。
     *
     * <p>注意公式里<b>不加</b> freePhys：物理空闲和 commit 余量是两本账，
     * 加起来会高估余量（commit 可以吃满而物理还空着）。读不出来返回
     * Long.MAX_VALUE，调用方按放行处理（fail-open）。
     */
    private static long sampleAvailableCommitBytes() {
        try {
            long commit = OS.getFreeSwapSpaceSize();   // Windows 上≈ ullAvailPageFile，见上
            return commit < 0 ? Long.MAX_VALUE : commit;
        } catch (Throwable t) {
            return Long.MAX_VALUE;
        }
    }
}