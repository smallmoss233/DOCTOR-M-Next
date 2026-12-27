package doctor_m.client.tardis.portal;

import doctor_m.tardis.stp.StpConfig;

import java.lang.management.ManagementFactory;

/**
 * 传送帧内存闸门（commit 断路器）：重活开跑前看一眼系统可用 commit，
 * 低于地板就先等等，让池子回血而不是撞死在 vkCreateImage / Chunk::new 上。
 *
 * <p>状态机：OK →(avail &lt; FLOOR)→ DEFER →(avail ≥ FLOOR+HYSTERESIS 或超时)→ OK。
 * 滞回防抖、超时保活、fail-open——量表读不出来一律放行。超时强推帧暴露
 * {@link #forcedOpen()}，让调用方降级为最小必要工作量。
 *
 * <p>与 STP 交接宽限窗的优先级：宽限窗【优先于】forcedOpen
 * （PortalViewManager 里 heavyAllowed = allowHeavyWork() && !inHandoverGrace()）。
 * 交接帧的 vanilla 重活不可延迟，本 mod 的救助帧可以再等一帧。此优先级是刻意的。
 *
 * <p>仅渲染线程使用，无同步。
 */
public final class CommitGate {

    private CommitGate() {}

    // 进闸地板（MB）：传送帧瞬时需求约 300–600MB，512 留一倍余量。
    // 1024 在页面文件小的机器上常态贴地，闸门形同虚设还刷屏——
    // 地板是最后防线，不是常态工作点。
    public static long floorMb = 512;
    // 滞回带宽（MB）：防阈值附近每帧抖动
    public static long hysteresisMb = 512;
    // 最长静帧（ms）：等不到回血就强制放行一帧
    public static long maxDeferMs = 2000;
    // 采样间隔（ms）
    private static final long SAMPLE_INTERVAL_MS = 250;
    // tripped/timeout 日志节流（ms）：持续干旱下 2s 一条会把真日志淹掉
    private static final long LOG_INTERVAL_MS = 30_000;

    private static final com.sun.management.OperatingSystemMXBean OS =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    /** 缓存的可用 commit（字节）；Long.MAX_VALUE = 未知 → fail-open 放行 */
    private static long availBytes = Long.MAX_VALUE;
    private static long lastSampleMs = 0L;
    private static long deferStartMs = -1;
    private static long lastTripLogMs = -1;
    private static long lastTimeoutLogMs = -1;
    /** 超时强推帧闩锁：仅强推那一帧为 true，下帧 beginFrame 复位 */
    private static boolean forcedLatch;

    /** 每帧进入离屏通道前调一次：刷新采样并推进状态机。 */
    public static void beginFrame() {
        forcedLatch = false;
        long now = System.currentTimeMillis();
        if (now - lastSampleMs >= SAMPLE_INTERVAL_MS) {
            lastSampleMs = now;
            availBytes = sampleAvailableCommitBytes();
        }
        long availMb = availBytes == Long.MAX_VALUE ? Long.MAX_VALUE : availBytes >> 20;
        if (deferStartMs < 0) {
            if (availMb < floorMb) {
                deferStartMs = now;
                if (now - lastTripLogMs >= LOG_INTERVAL_MS) {
                    lastTripLogMs = now;
                    StpConfig.warn("[commit gate] tripped: available {}MB < floor {}MB — deferring portal work", availMb, floorMb);
                }
            }
        } else if (availMb >= floorMb + hysteresisMb) {
            deferStartMs = -1;
            StpConfig.info("[commit gate] released: {}MB available", availMb);
        } else if (now - deferStartMs >= maxDeferMs) {
            deferStartMs = -1;
            forcedLatch = true;
            if (now - lastTimeoutLogMs >= LOG_INTERVAL_MS) {
                lastTimeoutLogMs = now;
                StpConfig.warn("[commit gate] timeout after {}ms at {}MB — forcing one frame. 若随后崩溃：池子是被其它进程吃干的，不是本 mod", maxDeferMs, availMb);
            }
            // 放行只管本帧；持续干旱下退化为每 maxDeferMs 强推一帧的脉冲模式
        }
    }

    public static boolean allowHeavyWork() {
        return deferStartMs < 0;
    }

    /** 本帧是否为「超时强推」帧。强推帧只放行最小必要工作量。 */
    public static boolean forcedOpen() {
        return forcedLatch;
    }

    /** 断线/离开世界时调（和 releaseAll 同一处）：状态归零，别带着 defer 计时进新世界。 */
    public static void reset() {
        deferStartMs = -1;
        forcedLatch = false;
        lastSampleMs = 0L; // 下帧强制重采样
        lastTripLogMs = -1; // 新世界立即可见首条 tripped，别被旧节流窗口压住
        lastTimeoutLogMs = -1;
    }

    /**
     * 可用 commit 采样。仅 Windows 有 commit 语义（≈ ullAvailPageFile）；
     * 其他平台 fail-open——Linux 的 getFreeSwapSpaceSize 是 swap 空闲，
     * swap 关闭的机器会永久误判干旱，错误的干旱判断比不测量更糟。
     * Windows 公式不加 freePhys：物理空闲和 commit 余量是两本账，加起来会高估。
     */
    private static long sampleAvailableCommitBytes() {
        if (!IS_WINDOWS) return Long.MAX_VALUE;
        try {
            long commit = OS.getFreeSwapSpaceSize();
            return commit < 0 ? Long.MAX_VALUE : commit;
        } catch (Throwable t) {
            return Long.MAX_VALUE;
        }
    }
}