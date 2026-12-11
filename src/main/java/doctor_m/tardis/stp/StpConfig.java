package doctor_m.tardis.stp;

import net.minecraft.resources.Identifier;

/** STP 配置常量。集中在这里，避免散落在各处的魔数。 */
public final class StpConfig {
    private StpConfig() {}

    // ============================================================
    // 服务端触发
    // ============================================================
    /**
     * 触发预加载的距离（格）。
     *
     * <p>这个值本质上决定了"预加载有多少时间预算"。玩家朝门走过去时会先在
     * 这个距离触发排队，然后 {@link StpChunkPump} 在玩家走完这段路的时间里
     * 把区块平稳发完。触发时只铺远档（{@link #TIER_FAR_RADIUS}，25 块，
     * 约 0.3 秒铺完），走近再按 {@link #tierRadius} 逐级扩到满档——
     * 所以这段行进时间现在非常宽裕。
     */
    public static final double PRELOAD_DISTANCE = 24.0;
    public static final double PRELOAD_DISTANCE_SQ = PRELOAD_DISTANCE * PRELOAD_DISTANCE;

    /** 扫描间隔（tick）。5 tick = 0.25 秒，玩家冲刺也只移动约 1.4 格。 */
    public static final int CHECK_INTERVAL = 5;

    /**
     * 出 TARDIS 时主世界落点周围区块的<b>满档</b>半径。
     *
     * <p>触发时只铺 {@link #TIER_FAR_RADIUS}（25 块），玩家走近由
     * {@link #tierRadius} 逐级扩圈，最快在 {@link #TIER_NEAR_DISTANCE} 内
     * 补满到这里：81 块（9×9）按 {@link #CHUNK_SEND_PER_TICK} 约 1 秒铺完。
     *
     * <p>它同时是「门里能看到多远」与「穿门后脚下已加载范围」的上限——
     * 调小要同时接受门外远景变浅（远处提前进入 vanilla 流的渐入）。
     */
    public static final int WORLD_PRELOAD_RADIUS = 4;

    /**
     * 进入 TARDIS 时内饰周围区块的<b>满档</b>半径。
     *
     * <p>TARDIS 内部维度很小（控制室约 9×11），2 已覆盖整间房连周边。
     * {@link #tierRadius} 对它三档自然塌缩成 2——内饰流不参与扩圈。
     */
    public static final int TARDIS_PRELOAD_RADIUS = 2;

    // ============================================================
    // 分档扩圈
    // ============================================================
    // 触发时只铺最小档，玩家走近逐级扩，贴脸补满。站着不动的玩家只驻留
    // 25 块（原全量 81+），传送帧的 section 编译、GPU 网格、prepared level
    // 驻留全部等比缩小；扩圈靠 StpChunkPump 的 MARKED 去重，只补新环不重发。

    /** 远档半径：触发（{@link #PRELOAD_DISTANCE}）时立即铺设的范围。门景够用，25 块约 0.3 秒铺完。 */
    public static final int TIER_FAR_RADIUS = 2;

    /** 中档半径：玩家走进 {@link #TIER_MID_DISTANCE} 内时补到此处（受满档 clamp）。 */
    public static final int TIER_MID_RADIUS = 4;

    /** 中档触发距离（格）。 */
    public static final float TIER_MID_DISTANCE = 16f;

    /**
     * 满档触发距离（格）。满档尾环的传输时间必须小于玩家跑完这段距离的
     * 时间：冲刺（5.6 格/秒）跑完 12 格约 2.1 秒，够铺完尾环。多门同屏
     * 每流分不到满速时，可再上调此值。
     */
    public static final float TIER_NEAR_DISTANCE = 12f;

    /**
     * 距离 → 档位半径。全部 clamp 到 maxRadius（目标维度满档半径），
     * 因此满档较小的维度（如 TARDIS = 2）各档自然塌缩，无需单独分支。
     *
     * @param distance 玩家到门锚点的水平距离（格）
     * @param maxRadius 目标维度满档半径（WORLD / TARDIS_PRELOAD_RADIUS）
     * @return 档位半径，至少 1
     */
    public static int tierRadius(double distance, int maxRadius) {
        int r = distance <= TIER_NEAR_DISTANCE ? maxRadius
                : distance <= TIER_MID_DISTANCE ? Math.min(TIER_MID_RADIUS, maxRadius)
                : Math.min(TIER_FAR_RADIUS, maxRadius);
        return Math.max(1, r);
    }

    // ============================================================
    // 发送节流
    // ============================================================
    /**
     * 每条流（玩家 × 维度）每 tick 最多发多少个区块包。
     *
     * <p>这是"不突发"与"来得及"之间的平衡点：
     * <ul>
     * <li>太大 → 网络突发，客户端单帧解析过多，掉帧；</li>
     * <li>太小 → 玩家走到门前还没铺完，白等。</li>
     * </ul>
     * 4 个/tick = 80 个/秒。远档 25 块约 0.3 秒、满档 81 块约 1 秒铺完。
     * 多门并存时每条流独立拿这份预算；总闸见 {@link #GLOBAL_SEND_BUDGET_PER_TICK}。
     */
    public static final int CHUNK_SEND_PER_TICK = 4;

    /**
     * 全服每 tick 发送总闸。多玩家 × 多维度同时泵区块时防止带宽被打满：
     * 各流预算照常，但全服发送量到达此值即停（剩余留到下 tick）。
     * 按 10 个玩家 × 每人 2 条流 × 4 包/tick 的极端场景取 48 留余量。
     */
    public static final int GLOBAL_SEND_BUDGET_PER_TICK = 48;

    // ============================================================
    // 客户端预算
    // ============================================================
    /**
     * 预构建的 ClientLevel 在多长时间内无保鲜信号即淘汰（毫秒）。
     *
     * <p>保鲜信号（touch 点）只有两个真信号：服务端仍在周期同步（prepare 重发）、
     * 门户正在渲染该维度（keepAliveFor）。两者都停 = 数据确实没人用，过期淘汰：
     * <ul>
     * <li>占着内存不放；</li>
     * <li>更糟的是 —— 它可能在很久以后被错误地换进一个早已过时的场景。</li>
     * </ul>
     * <p>必须大于"从触发预加载到玩家走到门"的最长用时，否则区块还没灌完就过期了。
     * 注意：影世界持续同步期间该值<b>不会</b>触发（prepare 每 2s touch 一次）——
     * 旧版 reusable 分支忘 touch 导致每 30s 全量重建的死循环已修。
     */
    public static final long PREPARE_TIMEOUT_MS = 30_000L;

    /**
     * 客户端每 tick 最多把多少个收到的区块写入 ClientChunkCache。
     *
     * <p>区块数据的<b>反序列化</b>发生在网络线程（不占渲染帧），但写入
     * {@code ClientChunkCache} 必须回到主线程。如果一帧里写入几百个，
     * 主线程就会卡住 —— 这正是"传送那一瞬间的卡顿"最可能的来源之一。
     *
     * <p>限制每 tick 写入数量，把写入摊到多帧上，用极小的延迟换取帧率平稳。
     * 池化后多维度并存时总量仍以此值为限（在有积压的条目间轮转分摊）。
     */
    public static final int CLIENT_APPLY_PER_TICK = 12;

    /**
     * 每玩家每 tick 的区块发送总闸（跨该玩家全部流分摊）。
     *
     * <p>必须等于 {@link #CLIENT_APPLY_PER_TICK}：到达 ≤ 应用是
     * 「队列永不积压」的结构保证，两数同源、同进退。
     * 20 门展厅：不设此闸到达 = 20 流 × 4 = 80/tick，客户端 12/tick
     * 追不上，{@link #CLIENT_QUEUE_LIMIT} 0.7s 打穿丢最旧，门洞留洞
     * 到 30s 全量兜底。设闸后到达钉死 12/tick，队列回归纯减震。
     * 单流仍受 {@link #CHUNK_SEND_PER_TICK} 约束，本闸只管多流叠加。
     */
    public static final int PLAYER_SEND_BUDGET_PER_TICK = CLIENT_APPLY_PER_TICK;

    /**
     * 等待写入的区块队列上限。超过则丢弃最旧的 ——
     * 积压太多说明网络比主线程快得多，此时保留最新的更有价值。
     */
    public static final int CLIENT_QUEUE_LIMIT = 512;

    /**
     * 客户端每 tick 区块写入的时间上限（毫秒）。数量上限（CLIENT_APPLY_PER_TICK）
     * 管平均速率，时间上限管单帧尖峰：区块首次写入要建空区块 + 解码光照 +
     * section 标脏，单个可达数 ms，12 个连做就是一帧的灾难。
     * 至少应用 2 个再检查时间，防止极端慢 chunk 把排空拖死。
     * 服务端发送 4/tick 锚死了到达速率，时间闸不损失任何实际吞吐。
     */
    public static final long CLIENT_APPLY_BUDGET_MS = 6L;

    /**
     * 全量重灌节拍：每 N 轮 reconcile（6s/轮）做一次 clear + 按当前档位全量 enqueue。
     * 兜底两件事：客户端溢出丢块后的补洞、mixin 漏标（理论不存在，防御）。
     * 注意「全量」指档位内全量——玩家站着不动时重灌的是远档 25 块，不是满档。
     * N=5 → 30s。与 7s 编码缓存 TTL 无冲突：全量轮间隔 30s > TTL，
     * 必然全量重编码，频率从「每 12s 一次」降到「每 30s 一次」。
     */
    public static final int FULL_FLOOD_EVERY = 5;

    // ============================================================
    // 调试
    // ============================================================
    /** 是否把 STP 的关键节点写进日志（排查"传送有缝"时开）。 */
    public static boolean debugLogging = false;

    /** 门户 FBO 单边像素上限（显存安全阀）。2048 = 所有 GPU 都保证的纹理尺寸；
     * 超出需求（4K 窗口贴脸门）被 clamp，表现为极端贴近时略糊。 */
    public static final int PORTAL_FBO_MAX = 2048;

    /** 统一的日志出口。 */
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("doctor_m/STP");

    public static void debug(String format, Object... args) {
        if (debugLogging) LOGGER.info("[STP] " + format, args);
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