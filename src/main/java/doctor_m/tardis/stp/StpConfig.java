package doctor_m.tardis.stp;

import net.minecraft.resources.Identifier;

/** STP 配置常量。集中在这里，避免散落在各处的魔数。 */
public final class StpConfig {

    private StpConfig() {}

    // ---- 服务端触发 ----

    /**
     * 触发预加载的距离（格）。这个值本质决定「预加载的时间预算」：
     * 触发时只铺远档（{@link #TIER_FAR_RADIUS}，约 0.3 秒铺完），
     * 走近再由 {@link #tierRadius} 逐级扩到满档，行进时间非常宽裕。
     */
    public static final double PRELOAD_DISTANCE = 24.0;
    public static final double PRELOAD_DISTANCE_SQ = PRELOAD_DISTANCE * PRELOAD_DISTANCE;

    /** 扫描间隔（tick）。5 tick = 0.25 秒，玩家冲刺也只移动约 1.4 格。 */
    public static final int CHECK_INTERVAL = 5;

    /**
     * 出 TARDIS 时主世界落点周围区块的满档半径。同时是「门里能看到多远」
     * 与「穿门后脚下已加载范围」的上限——调小要接受门外远景变浅。
     */
    public static final int WORLD_PRELOAD_RADIUS = 4;

    /** 进入 TARDIS 时内饰周围的满档半径。内饰很小，2 覆盖整间房；
     *  {@link #tierRadius} 对它三档自然塌缩成 2。 */
    public static final int TARDIS_PRELOAD_RADIUS = 2;

    // ---- 分档扩圈 ----
    // 触发只铺最小档，走近逐级扩。站着不动的玩家只驻留 25 块（原全量 81+），
    // 传送帧的 section 编译、GPU 网格、prepared level 驻留全部等比缩小；
    // 扩圈靠 MARKED 去重，只补新环不重发。

    /** 远档半径：触发时立即铺设。门景够用，约 0.3 秒铺完。 */
    public static final int TIER_FAR_RADIUS = 2;
    /** 中档半径：走进 {@link #TIER_MID_DISTANCE} 内补到此处（受满档 clamp）。 */
    public static final int TIER_MID_RADIUS = 4;
    public static final float TIER_MID_DISTANCE = 16f;
    /** 满档触发距离（格）：尾环传输时间必须小于跑完这段距离的时间
     *  （冲刺 5.6 格/秒跑完 12 格约 2.1 秒）。 */
    public static final float TIER_NEAR_DISTANCE = 12f;

    /** 距离 → 档位半径。全部 clamp 到 maxRadius，满档小的维度各档自然塌缩。 */
    public static int tierRadius(double distance, int maxRadius) {
        int r = distance <= TIER_NEAR_DISTANCE ? maxRadius
                : distance <= TIER_MID_DISTANCE ? Math.min(TIER_MID_RADIUS, maxRadius)
                : Math.min(TIER_FAR_RADIUS, maxRadius);
        return Math.max(1, r);
    }

    // ---- 发送节流 ----

    /** 每流每 tick 最多发包数：4/tick = 80 个/秒，远档约 0.3 秒铺完。 */
    public static final int CHUNK_SEND_PER_TICK = 4;

    /** 全服每 tick 发送总闸，防多人 × 多维度打满带宽。 */
    public static final int GLOBAL_SEND_BUDGET_PER_TICK = 48;

    // ---- 客户端预算 ----

    /**
     * 预构建 ClientLevel 的无保鲜淘汰时限（ms）。保鲜信号只有 prepare 重发和
     * 门户 keepAliveFor，两者都停 = 数据确实没人用。必须大于「触发预加载到走到门」
     * 的最长用时，否则区块还没灌完就过期。
     */
    public static final long PREPARE_TIMEOUT_MS = 30_000L;

    /**
     * 客户端每 tick 最多写入的区块数。反序列化在网络线程，但写入
     * ClientChunkCache 必须回主线程——不限量会把传送瞬间的卡顿全压进一帧。
     */
    public static final int CLIENT_APPLY_PER_TICK = 12;

    /**
     * 每玩家每 tick 发送总闸（跨全部流分摊）。必须等于
     * {@link #CLIENT_APPLY_PER_TICK}：到达 ≤ 应用是「队列永不积压」的结构保证，
     * 两数同源、同进退。单流仍受 {@link #CHUNK_SEND_PER_TICK} 约束。
     */
    public static final int PLAYER_SEND_BUDGET_PER_TICK = CLIENT_APPLY_PER_TICK;

    /** 写入队列上限，超过丢最旧：积压说明网络远快于主线程，最新更有价值。 */
    public static final int CLIENT_QUEUE_LIMIT = 512;

    /**
     * 每 tick 区块写入时间上限（ms）。数量闸管平均速率，时间闸管单帧尖峰
     * （首次写入建空区块 + 解码光照，单个可达数 ms）。发送端 4/tick 锚死了
     * 到达速率，时间闸不损失实际吞吐。
     */
    public static final long CLIENT_APPLY_BUDGET_MS = 6L;

    /**
     * 全量重灌节拍：每 N 轮 reconcile（6s/轮）clear + 按当前档位全量 enqueue，
     * 兜底客户端丢块补洞。注意「全量」指档位内全量。N=5 → 30s，
     * 大于 7s 编码缓存 TTL，必然全量重编码。
     */
    public static final int FULL_FLOOD_EVERY = 5;

    /** 池内单维度保留窗口（切比雪夫半径，区块数）。默认 8 → 最多 17² = 289 块/维度。 */
    public static int POOL_WINDOW_CHUNKS = 8;
    /** 每 tick 最多释放多少出窗区块（防帧尖峰）。 */
    public static int POOL_EVICT_PER_TICK = 64;


    // ---- 调试 ----

    /** 排查「传送有缝」时开。 */
    public static boolean debugLogging = false;

    /** 门户 FBO 单边像素上限（显存安全阀）。超出需求被 clamp，极端贴脸时略糊。 */
    public static final int PORTAL_FBO_MAX = 2048;

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("doctor_m/STP");

    public static void debug(String format, Object... args) {
        if (debugLogging) LOGGER.debug("[STP] " + format, args); // 原来错用 info 级
    }
    public static void info(String format, Object... args) {
        LOGGER.info("[STP] " + format, args);
    }
    public static void warn(String format, Object... args) {
        LOGGER.warn("[STP] " + format, args);
    }
    /** 便于把 Identifier 之类直接放进日志。 */
    public static String name(Identifier id) {
        return id == null ? "null" : id.toString();
    }
}