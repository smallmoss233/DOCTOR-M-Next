package doctor_m.stp;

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
     * 把区块平稳发完。所以它同时也是"能铺多少区块"的上限：
     * 走完 24 格约 4.3 秒，按 {@link #CHUNK_SEND_PER_TICK} 每流每 tick 4 个算，
     * 约能铺 340 个区块 —— 足够覆盖半径 8（17×17=289）。
     */
    public static final double PRELOAD_DISTANCE = 24.0;
    public static final double PRELOAD_DISTANCE_SQ = PRELOAD_DISTANCE * PRELOAD_DISTANCE;

    /** 扫描间隔（tick）。5 tick = 0.25 秒，玩家冲刺也只移动约 1.4 格。 */
    public static final int CHECK_INTERVAL = 5;

    /**
     * 出 TARDIS 时预加载主世界落点周围的区块半径。
     *
     * <p>这是"出 TARDIS 卡不卡"最关键的一个数。旧值是 1（只铺 9 个区块）——
     * 而主世界视距内的区块数以百计，9 个区块对卡顿几乎没有任何帮助，
     * 玩家出门后仍然要在原地等其余地形下载。
     *
     * <p>取 8 时铺 289 个区块。配合 {@link #PRELOAD_DISTANCE} = 24 格的行进时间，
     * 可以在玩家走到门前把这一片全部铺完。
     */
    public static final int WORLD_PRELOAD_RADIUS = 8;

    /**
     * 进入 TARDIS 时预加载的区块半径。
     *
     * <p>TARDIS 内部维度本身很小（控制室约 9×11），半径 6 足以把整个房间
     * 连周边一起铺完，进门基本无感。
     */
    public static final int TARDIS_PRELOAD_RADIUS = 6;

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
     * 4 个/tick = 80 个/秒。单个区块包通常几 KB 到几十 KB，即数百 KB/s ~ 数 MB/s，
     * 对现代连接压力不大，而 289 个区块约 3.6 秒铺完。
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
     * 全量重灌节拍：每 N 轮 reconcile（6s/轮）做一次 clear + 全量 enqueue。
     * 兜底两件事：客户端溢出丢块后的补洞、mixin 漏标（理论不存在，防御）。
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
     *  超出需求（4K 窗口贴脸门）被 clamp，表现为极端贴近时略糊。 */
    public static final int PORTAL_FBO_MAX = 2048;

    /** 统一的日志出口。 */
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("doctor_m/STP");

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