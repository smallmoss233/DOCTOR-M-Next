package doctor_m.client.tardis.stp;

import doctor_m.client.mixin.accessor.ClientLevelAccessor;
import doctor_m.client.mixin.accessor.ClientPacketListenerAccessor;
import doctor_m.client.mixin.accessor.ParticleEngineAccessor;
import doctor_m.client.tardis.portal.PortalDimRenderContext;
import doctor_m.tardis.stp.StpConfig;
import doctor_m.tardis.stp.StpPackets;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * STP 客户端预加载池：为需求集合内每个维度维护一份预构建 {@link ClientLevel}。
 *
 * <h2>池模型</h2>
 * 需求集合 = 玩家附近所有门"对侧维度"的并集 − 玩家所在维度。按维度键控，同维度
 * 天然合并（键去重）。池<b>无容量上限</b>：唯一回收路径是 30s 保鲜过期
 * （{@link StpConfig#PREPARE_TIMEOUT_MS}，tick 开头清扫）——不要重新引入容量驱逐，
 * 它会与跟踪集（只受半径约束）互搏产生驱逐/重建乒乓。
 *
 * <h2>保鲜时钟</h2>
 * {@code lastTouchMs} 是唯一过期时钟。合法 touch 点只有两个：prepare 重发
 * （服务端仍在同步 = 数据在用）、门户渲染 keepAliveFor（正在看这扇门）。
 * {@link #tickShadowWorld()} 刻意<b>不 touch</b>——条目存在 ≠ 数据在用。
 *
 * <h2>交接契约（本类最重要的不变量）</h2>
 * {@link #consumePreparedLevel} 只在「STP 穿门意图」上膛时才把 prepared level
 * 交给 vanilla respawn。意图由 prepare 的 enterNow 上膛，有效期
 * {@link #STP_INTENT_WINDOW_MS}，交接即消费（一次性）。指令 tp / 其他 mod 传送 /
 * 死亡重生碰到池条目 → <b>弃条目走 vanilla 新建</b>（对照实验实证 vanilla 路径
 * 完全健康；劫持非 STP 传送 = 卡加载屏 + 无地形）。
 *
 * <p>无缝交接时序（vanilla 顺序反编译实锤，注入点必须严格配合）：
 * <ol>
 * <li><b>handleRespawn HEAD</b> → {@link #armOverlayForPendingHandover}：
 * 跳屏标志必须在此就位——vanilla 开加载屏发生在本方法前半段的
 * startWaitingForNewLevel 里，晚于 NEW 注入点的任何上膛都慢一步
 * （「屏已开完才置位」，第一版无缝失败实测根因）；</li>
 * <li><b>new ClientLevel（NEW redirect）</b> → {@link #consumePreparedLevel}
 * 过五关：意图 / 条目 / 过期 / 就绪，全过才交接；mixin 侧完成
 * extractor 重指向 + cache 重置 + viewCenter 过户（{@link #pendingHandoverCenter}）；</li>
 * <li><b>startWaitingForNewLevel</b>：levelLoadTracker.startClientLoad 照跑，
 * 唯一开屏调用 {@code setScreenAndShow(new LevelLoadingScreen)} 被 redirect
 * 吞掉（{@link #pendingOverlaySkip} 一次性消费）。tracker 完整链路后台收尾：
 * 区块收齐 → 相机 section 编译 → ready → player_loaded → 服务端放行；
 * 绝不 cancel 整个方法——tracker 注册丢了 30s 就回来；</li>
 * <li><b>handleRespawn RETURN</b> → {@link #discardUnconsumedOverlaySkip}：
 * 标志无人消费（如进方法时加载屏已开、走了 update 分支）立即作废，
 * 防挂窗期间误吞玩家主动 UI（背包/聊天）。</li>
 * </ol>
 * 观感：无加载屏，0.3~0.6s 输入冻结，0.5~2s 地形渐入（vanilla 区块流）。
 *
 * <h2>交接宽限窗（CommitGate 的邻居）</h2>
 * 交接成功后的 {@link #HANDOVER_GRACE_MS} 内，本 mod 的两处主线程重活让路：
 * 客户端区块写入泵（{@link #tick} 的应用段整体暂停）与门户离屏刷新
 * （PortalViewManager 查询 {@link #inHandoverGrace}，已渲染的门走冻结显示）。
 * 让的是 <b>vanilla 的首波 section 编译 + 区块洪泛</b>——交接帧若池子紧张，
 * 我们跟它抢主线程就是压垮池子的最后一根稻草。与 CommitGate 同一条纪律：
 * <b>拦花钱的，不拦记账的</b>——过期清扫、观察窗撤单等簿记不受宽限影响照常跑
 * （所以宽限检查排在 tick 的簿记段之后）。暂停扛得住：到达 ≤ 12/tick
 * （服务端每玩家预算闸），50ms 至多积 12 个包，离 {@link StpConfig#CLIENT_QUEUE_LIMIT}
 * 的 512 很远；积压在宽限结束后按锚点优先序消化，交接残留直写 handedOver 的
 * 路径同样只是晚 50ms——vanilla 自己的区块流同时在灌，不产生可感知的洞。
 * 到点自动失效：无状态机、无量表、无日志。
 *
 * <h2>条目创建路由（★ 借字段机制，保持原样）</h2>
 * LevelExtractor 的 section 条目只在「区块创建」那一瞬间（replaceWithPacketData）
 * 经 {@code level.levelExtractor} 字段通知创建；{@code setSectionRangeDirty} /
 * {@code allChanged} 只能标脏【已存在】的条目，创建不了新条目。
 * 门户渲染期间该字段 = extractor2 → 条目会被建到门户提取器里，主渲染器对这批
 * 区块一无所知 → 交接后「F3 维度/坐标全对，但画面一片空白」。
 * 因此 tick() 的 apply 循环在 replaceWithPacketData 的创建瞬间把字段临时借给
 * 主提取器（创建完立刻还原，光照/标脏仍走门户上下文，预览不受影响）。
 * 交接后借字段退役：chunkSource 重置为全新 cache，服务端重发区块在重指向的
 * 新提取器上按创建分支重建条目，tracker 重建即全脏驱动编译——
 * 无认领扫、无重发脏标记（编译需求来源是 tracker 重建全脏，非区块创建通知）。
 *
 * <h2>per-条目状态</h2>
 * chunkRevision / 实体注入列表 / CRC 指纹 / 光照泵脏位 / viewCenter 兜底
 * 全部随条目走——一个维度的区块更新只触发指向它的门重烘，不跨维度联动。
 *
 * <h2>实体快照生命周期</h2>
 * 注入实体记在各自 Prepared 上；交接/淘汰按条目清理。交接只摘目标维度一条，
 * 池内其余保留——穿门不清池，转身看回门立即有数据。
 *
 * <p>快照换血是 <b>UUID 差分</b>而非全量重建：UUID 未变、乘客名单未变的根实体
 * <b>原样保留</b>（位姿、yBodyRot/yHeadRot、lerp 进度一概不碰），只摘消失的、
 * 注册新出现的。全量重建会把 NBT 里不存在的 yBodyRot/lerp 状态归零——
 * 盔甲架这类全刚性模型每次快照都会「归零→追回」摆一下（实体抽搐的正主）。
 * 代价：被保留的实体不重读 NBT，快照周期内的静态 NBT 变化（如命令改盔甲架
 * 姿势）要等它离场重进或骑乘关系变化才生效；生物姿态走 vanilla 元数据包不受影响。
 *
 * <p>增量流带<b>目标备忘录</b>（{@link Prepared#lastTarget}）：与上拍逐位相同的
 * 目标直接跳过——治编码量化颤抖（float 在大坐标下步长 ≈1–2mm，超过静止阈值，
 * 「目标 vs 当前」永远差一个步长 → 每 100ms 重置一次 lerp）。与 vanilla
 * 「静止实体不发移动包」同语义。详见 {@link #applyOneDelta}。
 */
public final class StpClientState {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/STP");

    private StpClientState() {}

    /** ★ STP 交接意图有效期：防陈旧意图（穿门中止后残留）误放行下一次无关 respawn。 */
    private static final long STP_INTENT_WINDOW_MS = 10_000L;

    // ============================================================
    // Prepared：池内单条目
    // ============================================================
    private static final class Prepared {
        final UUID sessionId;
        final ResourceKey<Level> dimension;
        final ResourceKey<DimensionType> dimensionType;
        final ClientLevel level;
        final ClientLevel.ClientLevelData levelData;
        /** 对侧维度 dayTime 快照；-1 = 未同步。影世界每 tick 本地 +1，prepare 重发作真值覆盖。 */
        volatile long dayTime = -1;
        /** 保鲜时钟：最后一次 touch 的毫秒时刻。touch 点见类头。 */
        volatile long lastTouchMs;
        /** 本条目区块版本号：区块写入 / 光照泵排空时自增，驱动门户网格重烘。
         * 实体换血【不】bump——实体是活体层，不进网格（见 applyEntitySnapshot）。 */
        volatile int chunkRevision;
        /** 光照引擎尚有积压时置位；排空那一刻翻回 false 并 bump 一次 revision。 */
        volatile boolean lightPumpDirty;
        /** 本条目区块内容指纹（影世界周期重灌去重）。
         * ★ ConcurrentHashMap：onChunkData 可能跑在网络线程，而 tick 的溢出撤销
         * 在主线程写同一个 map——裸 HashMap 存在并发写窗口。随条目生命周期消亡，
         * 不污染 vanilla 路径（vanilla 区块包从不进这张表）。 */
        final Map<Long, Integer> chunkCrc = new ConcurrentHashMap<>();
        /** 注入的快照实体：门户烘焙与增量查找的权威数据源，交接/淘汰时清理。 */
        final List<Entity> injectedEntities = new ArrayList<>();
        int lastAppliedEntityCount = -1;
        /** 对侧天气强度快照（0=晴，1=暴雨）。prepare 重发时刷新；
         * drawWeather 首行判 0 跳过——未同步/晴天零开销。 */
        volatile float rainStrength;
        /** ★ viewCenter 兜底：本 level 的 cache 是否已预设中心区块。
         * 两个设定点：锚点登记（setPriorityAnchors，门的首锚 = 权威中心）、
         * 首块兜底（onChunkData）。不设则远离原点的目的地在 cache 上被
         * replaceWithPacketData 的 inRange 全拒——预载静默丢包 +
         * 交接后 hasAllNeighbors 恒 false → 30s + 空渲染。
         * 交接时经 {@link #pendingHandoverCenter} 过户给重置后的新 cache。 */
        volatile boolean viewCenterSet;
        int centerChunkX, centerChunkZ;
        /** 快照落地前积压的增量（applyEntityDelta 的 miss 分支存的），快照落地后回放。 */
        final Map<UUID, StpPackets.StpEntityDeltaS2C.Entry> pendingDelta = new LinkedHashMap<>();
        /** 增量目标备忘录（uuid → 上次实际应用的目标）：与上拍逐位相同的目标
         * 直接跳过，治编码量化颤抖（见 applyOneDelta）。主线程独占，无并发。 */
        final Map<UUID, AppliedTarget> lastTarget = new HashMap<>();
        /** 备忘录首跳计数（诊断：首次跳过打一条 debug，确认量化追逐被摁住）。 */
        int memoSkips;

        /** ★ 新增：独立的粒子引擎，隔离预加载维度的粒子效果 */
        public final ParticleEngine particleEngine;

        Prepared(UUID sessionId, ResourceKey<Level> dimension, ResourceKey<DimensionType> dimensionType, ClientLevel level, ClientLevel.ClientLevelData levelData) {
            this.sessionId = sessionId;
            this.dimension = dimension;
            this.dimensionType = dimensionType;
            this.level = level;
            this.levelData = levelData;
            this.lastTouchMs = System.currentTimeMillis();
            // ★ 初始化粒子引擎，借用原版主引擎的 ParticleResources 提供者
            this.particleEngine = new ParticleEngine(level, ((ParticleEngineAccessor) Minecraft.getInstance().particleEngine).getResourceManager());
        }

        void touch() {
            this.lastTouchMs = System.currentTimeMillis();
        }

        boolean isExpired(long nowMs) {
            return nowMs - lastTouchMs > StpConfig.PREPARE_TIMEOUT_MS;
        }
    }

    // ============================================================
    // 池与交接意图
    // ============================================================
    private static final Map<ResourceKey<Level>, Prepared> POOL = new ConcurrentHashMap<>();

    /** ★ STP 交接意图：prepare 的 enterNow 上膛的目标维度 + 时刻。
     * 交接门只认它，不认「池里有没有条目」——后者会把指令 tp / 死亡重生
     * 劫持成交接（卡加载屏 + 无地形的实锤根因）。 */
    private static volatile ResourceKey<Level> stpIntentDim;
    private static volatile long stpIntentMs;

    /** ★ 交接出去的 level：仅作观察窗锚点（mc.level 是否换入的判据）+
     * 队列残留区块的直写目标；不再做认领扫——cache 重置路径下编译由
     * 服务端重发区块走创建分支 + tracker 重建全脏驱动，重发脏标记冗余。 */
    private static volatile ClientLevel handedOver;

    /** handedOver 上膛时刻；观察期（= 意图窗口）过后统一撤单：
     * 正常穿门（标志已被消费）、respawn 中断、注入点未消费等泄漏场景全走这里。 */
    private static volatile long handedOverMs;

    // ---- 交接宽限窗（成功交接时上膛，见类头）----

    /** 交接后宽限时长：vanilla 首波 section 编译 + 区块洪泛的主线程窗口。
     * 50ms ≈ 3 帧（60fps）/ 1 个游戏 tick；实机仍抢主线程就加到 100。 */
    private static final long HANDOVER_GRACE_MS = 50L;

    /** 宽限截止时刻（ms）；0 = 无宽限。仅 consumePreparedLevel 成功路径上膛，
     * 到点自然失效；clear() 归零防跨会话残留。 */
    private static volatile long handoverGraceUntilMs;

    /** 是否处于交接宽限窗。两个消费点：PortalViewManager 的离屏重活、
     * {@link #tick} 的应用段——据此让路（见类头「交接宽限窗」）。 */
    public static boolean inHandoverGrace() {
        return System.currentTimeMillis() < handoverGraceUntilMs;
    }

    // ---- 无缝交接标志（一次性消费）----

    /** ★ 无缝跳屏标志（一次性）。上膛点：handleRespawn HEAD
     * （{@link #armOverlayForPendingHandover}，必须早于 vanilla 在
     * startWaitingForNewLevel 里的开屏）；消费点：startWaitingForNewLevel 内
     * setScreenAndShow redirect——该方法是反编译实锤的唯一开屏调用点。
     * 泄漏防护三层：vanilla 回退路径由 {@link #abandonStpIntent} 撤销；
     * handleRespawn 退出无人消费由 {@link #discardUnconsumedOverlaySkip} 作废；
     * 观察窗过期 tick 再兜一层。 */
    private static volatile boolean pendingOverlaySkip;

    /** 预载 viewCenter（chunkKey 打包，0 = 未设）：交接瞬间打进重置后的新 cache，
     * 让重发区块在 vanilla 区块中心包到达前就落进 inRange。
     * 上膛/撤销时机与 {@link #pendingOverlaySkip} 完全同步。 */
    private static volatile long pendingHandoverCenter;

    /** 跳屏标志一次性消费（读即清）。 */
    public static boolean consumeOverlaySkip() {
        boolean v = pendingOverlaySkip;
        pendingOverlaySkip = false;
        return v;
    }

    /** 交接中心一次性消费（读即清）。 */
    public static long consumeHandoverCenter() {
        long v = pendingHandoverCenter;
        pendingHandoverCenter = 0;
        return v;
    }

    /**
     * handleRespawn HEAD 调用：存在新鲜 STP 意图时提前上膛跳屏标志 + viewCenter。
     *
     * <p>★ 为什么在 HEAD 而不是 consumePreparedLevel：vanilla respawn 在
     * handleRespawn 前半段经 startWaitingForNewLevel 就打开 LevelLoadingScreen
     * （反编译实锤），而 consumePreparedLevel 跑在 NEW 注入点（建 level 时）——
     * 那里上膛永远慢一步，正是第一版无缝「屏照开」的根因。
     * 判定用「意图新鲜」而非完整交接门槛——完整门槛仍由 consumePreparedLevel
     * 把关；此处误上膛的兜底：abandonStpIntent（全部回退路径）+
     * discardUnconsumedOverlaySkip（handleRespawn 退出点）双重作废。
     */
    public static void armOverlayForPendingHandover() {
        ResourceKey<Level> dim = stpIntentDim;
        if (dim == null || System.currentTimeMillis() - stpIntentMs >= STP_INTENT_WINDOW_MS) return;
        pendingOverlaySkip = true;
        Prepared p = POOL.get(dim);
        if (p != null && p.viewCenterSet) {
            pendingHandoverCenter = chunkKey(p.centerChunkX, p.centerChunkZ);
        }
    }

    /**
     * handleRespawn 退出点调用：同步流程结束仍无人消费（如进方法时
     * LevelLoadingScreen 已开着 → vanilla 走 update 分支，开屏 redirect 不触发）
     * → 立即作废，防标志挂窗期间误吞玩家主动 UI（背包/聊天）。
     * 成功路径下标志已在开屏点消费，此处空操作。
     */
    public static void discardUnconsumedOverlaySkip() {
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
    }

    private static ResourceKey<Level> keyOf(Identifier dimensionId) {
        return ResourceKey.create(Registries.DIMENSION, dimensionId);
    }

    // ---- 门户渲染查询口（全部按维度；无全局单槽口，杜绝错画别门） ----

    /** 指定对侧维度的预构建 level；无数据返回 null（门户不渲染，绝不回退别门）。 */
    public static ClientLevel portalLevelFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? null : p.level;
    }

    /** 指定维度的 dayTime 快照；-1 = 未同步。 */
    public static long dayTimeFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? -1 : p.dayTime;
    }

    /** 指定维度的区块版本号（门户网格重烘信号，per 条目）。 */
    public static int chunkRevisionFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? 0 : p.chunkRevision;
    }

    /** 指定维度已注入实体快照（门户活体层数据源）。
     * 直接返回内部列表（免拷贝）：调用方只读；增删只发生在主线程 tick
     * （applyEntitySnapshot / applyEntityDelta），与渲染同线程，无并发。 */
    public static List<Entity> injectedEntitiesFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? List.of() : p.injectedEntities;
    }

    /** 渲染端正在使用该维度：刷新保鲜时钟。 */
    public static void keepAliveFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        if (p != null) p.touch();
    }

    // ============================================================
    // prepare 包（按维度路由进池）
    // ============================================================
    public static void onPrepare(StpPackets.StpPrepareS2C payload) {
        ResourceKey<Level> dim = keyOf(payload.dimensionId());
        Prepared current = POOL.get(dim);
        boolean reusable = current != null
                && !current.isExpired(System.currentTimeMillis())
                && payload.sessionId().equals(current.sessionId)
                && payload.dimensionTypeId().equals(current.dimensionType.identifier());
        if (reusable) {
            // level 复用，时间/天气快照刷新。touch 必须发生：服务端还在周期同步
            // = 数据在用，绝不能让 30s 过期把它重建掉。
            current.dayTime = payload.dayTime();
            current.rainStrength = payload.rainStrength();
            current.touch();
            StpConfig.debug("prepare: reusing prepared level for {}", payload.dimensionId());
        } else {
            if (current != null) disposePrepared(current);
            if (!build(payload, dim)) {
                // ★ build 失败：绝不能留下半上膛状态——意图必须立刻作废
                if (payload.enterNow()) abandonStpIntent();
                return;
            }
        }
        if (payload.enterNow()) {
            if (POOL.containsKey(dim)) {
                stpIntentDim = dim;
                stpIntentMs = System.currentTimeMillis();
            } else {
                stpIntentDim = null;
            }
            StpConfig.debug("prepare: enterNow for {}", payload.dimensionId());
        }
    }

    private static boolean build(StpPackets.StpPrepareS2C payload, ResourceKey<Level> dim) {
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return false;

        var dimTypeReg = conn.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        ResourceKey<DimensionType> dimTypeKey = ResourceKey.create(Registries.DIMENSION_TYPE, payload.dimensionTypeId());
        var holderOpt = dimTypeReg.get(dimTypeKey);
        if (holderOpt.isEmpty()) {
            StpConfig.warn("dimension type {} not found; cannot prebuild", payload.dimensionTypeId());
            return false;
        }

        ClientLevel.ClientLevelData levelData = new ClientLevel.ClientLevelData(
                mc.level != null ? mc.level.getDifficulty() : Difficulty.NORMAL, false, false);
        int chunkRadius = ((ClientPacketListenerAccessor) conn).doctor_m$getServerChunkRadius();
        int simDist = ((ClientPacketListenerAccessor) conn).doctor_m$getServerSimulationDistance();
        try {
            // 注意 extractor 实参传的是 mc.levelExtractor：prepared level 出生的
            // levelExtractor 是主提取器。门户上下文会把它换成 extractor2、close 时还回。
            ClientLevel level = new ClientLevel(conn, levelData, dim, holderOpt.get(), chunkRadius, simDist, mc.levelExtractor, false, payload.biomeZoomSeed(), payload.seaLevel());
            Prepared p = new Prepared(payload.sessionId(), dim, dimTypeKey, level, levelData);
            p.dayTime = payload.dayTime();
            p.rainStrength = payload.rainStrength();
            POOL.put(dim, p);
            StpConfig.debug("prebuilt ClientLevel for {} (chunkRadius={}, simDist={}, dayTime={})",
                    payload.dimensionId(), chunkRadius, simDist, p.dayTime);
            return true;
        } catch (Throwable t) {
            StpConfig.warn("prebuilding ClientLevel for {} failed: {}", payload.dimensionId(), t.toString());
            return false;
        }
    }

    private static void disposePrepared(Prepared p) {
        POOL.remove(p.dimension, p);
        // ★ 清空粒子
        if (p.particleEngine != null) {
            p.particleEngine.clearParticles();
        }
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {}
        }
        p.injectedEntities.clear();
        // chunkCrc / pendingDelta / lastTarget / viewCenter 兜底随条目对象一起消亡，无残留。
    }

    /** 提取粒子状态供离屏渲染使用。调用点必须排在所有 extractor.extract(...) 之后（最后写者赢）。 */
    public static void extractParticles(ClientLevel level, LevelRenderState renderState, Frustum frustum, Camera camera, float partialTick) {
        Prepared p = POOL.get(level.dimension());
        if (p == null || p.particleEngine == null) {
            return;
        }

        renderState.particlesRenderState.reset();
        p.particleEngine.extract(renderState.particlesRenderState, frustum, camera, partialTick);
    }

    /** 供粒子 Mixin 判定：该 level 是否为池内预载维度（身份比较，防同维度重建误判）。 */
    public static boolean isPoolLevel(ClientLevel level) {
        Prepared p = POOL.get(level.dimension());
        return p != null && p.level == level;
    }

    /**
     * ParticleEngine.add 改道口：池维度粒子若被直捅进主引擎，改道到该维度的池引擎。
     * @return true = 已改道，调用方取消原 add
     */
    public static boolean redirectParticleToPool(ClientLevel particleLevel, Particle particle) {
        if (particleLevel == null || particle == null) return false;
        Prepared p = POOL.get(particleLevel.dimension());
        if (p != null && p.level == particleLevel && p.particleEngine != null) {
            p.particleEngine.add(particle);
            return true;
        }
        return false;
    }

    // ============================================================
    // 区块数据（按维度路由）
    // ============================================================
    /** 待应用区块；携带目标维度，主线程应用时定位池条目。 */
    private record PendingChunk(int x, int z, ResourceKey<Level> dim, ClientboundLevelChunkPacketData data, ClientboundLightUpdatePacketData light) {}

    private static final ConcurrentLinkedQueue<PendingChunk> PENDING = new ConcurrentLinkedQueue<>();

    /** ★ PENDING 的 O(1) 计数器：CLQ 的 size()/isEmpty() 都是 O(n) 遍历——
     * 旧代码每收一个包遍历一次（溢出检查）、每 tick 遍历一次（早退判定）。
     * 计数器与队列的微小漂移可接受：软上限语义，与原实现一致。 */
    private static final AtomicInteger PENDING_COUNT = new AtomicInteger();

    private static void enqueueChunk(PendingChunk pc) {
        PENDING.offer(pc);
        PENDING_COUNT.incrementAndGet();
    }

    private static PendingChunk dequeueChunk() {
        PendingChunk pc = PENDING.poll();
        if (pc != null) PENDING_COUNT.decrementAndGet();
        return pc;
    }

    /**
     * 网络线程/主线程调用：解码区块包并排队。CRC 指纹记在目标条目上，
     * 影世界周期重灌时未变区块在此拦截，不排队、不 bump 该条目的 revision。
     */
    public static void onChunkData(StpPackets.StpChunkS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return;
        try {
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(
                    Unpooled.wrappedBuffer(payload.packetData()), conn.registryAccess());
            ClientboundLevelChunkWithLightPacket pkt = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            // ★ viewCenter 兜底：锚点未及时登记时，首块即中心。修远坐标场景预载
            // 直写被 inRange 静默拒包（"Ignoring chunk since it's not in the view range"）。
            // ⚠ 数据竞争（已知）：本方法跑在网络线程，写的 centerChunkX/Z 与
            // ClientChunkCache.viewCenterX/Z 都是普通 int（非 volatile），主线程
            // 读无 happens-before 保证。实际无害——32 位 int 读写不撕裂，读旧值
            // 最多让单块 inRange 判断用旧中心被拒一次，下次 prepare 重发修复。
            // 不为这个加同步：代价远大于收益，且两个 int 不是原子对，同步也
            // 解决不了「读到中心只更新一半」的语义问题（当前实现下一帧会被整体覆盖）。
            if (!target.viewCenterSet) {
                target.centerChunkX = pkt.x();
                target.centerChunkZ = pkt.z();
                target.level.getChunkSource().updateViewCenter(pkt.x(), pkt.z());
                target.viewCenterSet = true;
                StpConfig.debug("viewCenter fallback set to {}/{} for {}", pkt.x(), pkt.z(), payload.dimensionId());
            }
            Long key = chunkKey(pkt.x(), pkt.z());
            int crc = chunkFingerprint(payload.packetData());
            Integer prev = target.chunkCrc.get(key);
            if (prev != null && prev == crc) return; // prev 自动拆箱，值比较
            // 溢出丢包必须同步撤销指纹：被挤掉的区块若留着 CRC，同内容重发
            // 被永久去重 → 门里永久空洞。穿门瞬间 289 包爆发正是触发场景。
            while (PENDING_COUNT.get() >= StpConfig.CLIENT_QUEUE_LIMIT) {
                PendingChunk dropped = dequeueChunk();
                if (dropped == null) break;
                Prepared dp = POOL.get(dropped.dim());
                if (dp != null) dp.chunkCrc.remove(chunkKey(dropped.x(), dropped.z()));
            }
            target.chunkCrc.put(key, crc);
            enqueueChunk(new PendingChunk(pkt.x(), pkt.z(), target.dimension, pkt.chunkData(), pkt.lightData()));
        } catch (Throwable t) {
            StpConfig.warn("decoding chunk {}/{} failed: {}", payload.chunkX(), payload.chunkZ(), t.toString());
        }
    }

    private static int chunkFingerprint(byte[] packetData) {
        CRC32 crc = new CRC32();
        crc.update(packetData, 0, packetData.length);
        return (int) crc.getValue();
    }

    /** 26.3 无 ChunkPos.asLong 静态入口，本地等价实现（负数安全）。 */
    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    // ============================================================
    // 实体快照（按维度路由）
    // ============================================================
    private record PendingEntities(ResourceKey<Level> dim, CompoundTag root) {}

    private static final ConcurrentLinkedQueue<PendingEntities> PENDING_ENTITIES = new ConcurrentLinkedQueue<>();

    /** 快照实体 ID 空间：1<<30 起步，与真实实体 ID（小整数）不碰撞。 */
    private static final AtomicInteger SNAPSHOT_ENTITY_IDS = new AtomicInteger(1 << 30);

    /** 网络线程/主线程调用：解码实体快照 NBT，排队等主线程按维度注入。 */
    public static void onEntitySnapshot(StpPackets.StpEntitiesS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        try {
            CompoundTag root = NbtIo.readCompressed(
                    new ByteArrayInputStream(payload.nbtData()), NbtAccounter.unlimitedHeap());
            PENDING_ENTITIES.add(new PendingEntities(target.dimension, root));
        } catch (Throwable t) {
            StpConfig.warn("decoding entity snapshot failed: {}", t.toString());
        }
    }

    /** 实体换血：先构建（零副作用，失败保留旧实体）后 UUID 差分注入（同 tick 完成）。 */
    private static void applyEntitySnapshot(Prepared p, CompoundTag root) {
        List<Entity> loaded = new ArrayList<>();
        int declared = 0;
        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(LOGGER)) {
            var input = TagValueInput.create(reporter, p.level.registryAccess(), root);
            var list = input.childrenListOrEmpty("Entities");
            var players = input.childrenListOrEmpty("Players");
            declared = countChildren(list) + countChildren(players);
            EntityType.loadEntitiesRecursive(list, p.level, EntitySpawnReason.LOAD).forEach(loaded::add);
            Minecraft mc = Minecraft.getInstance();
            ClientPacketListener conn = mc.getConnection();
            if (conn != null) {
                for (ValueInput pt : players) {
                    try {
                        Entity player = createSnapshotPlayer(p.level, conn, pt);
                        if (player != null) loaded.add(player);
                    } catch (Throwable t) {
                        StpConfig.warn("creating snapshot player failed: {}", t.toString());
                    }
                }
            }
        } catch (Throwable t) {
            StpConfig.warn("entity snapshot BUILD failed, keeping {} entities: {}", p.injectedEntities.size(), t.toString());
            return;
        }
        // 声明了实体却一个没建出来 → 构建链路出问题，保留旧实体并告警
        if (loaded.isEmpty() && declared > 0) {
            StpConfig.warn("entity snapshot for {} decoded {} but built 0; keeping {} existing", p.dimension.identifier(), declared, p.injectedEntities.size());
            return;
        }
        // ===== UUID 差分换血：能留的留，护住插值/姿态状态 =====
        // 全量重建是实体抽搐的正主（盔甲架左右摆动的实锤根因）：
        // 1) yBodyRot / yHeadRot / lerp 进度都不在 NBT 里，重建即归零——
        //    盔甲架整身模型跟 yBodyRot，归零→追回 = 每次快照一次左右摆动；
        // 2) 重建瞬间插值链断裂（旧 DISCARD、新从 NBT 位姿出生）。
        // 差分后：UUID 未变、乘客名单未变的根实体【原样保留】——位姿、
        // 姿态角、lerp 进度一概不碰。只摘消失的、注册新出现的。
        Map<UUID, Entity> oldRoots = new HashMap<>();
        for (Entity old : p.injectedEntities) {
            if (!old.isPassenger()) oldRoots.put(old.getUUID(), old);
        }
        Set<UUID> newRootIds = new HashSet<>();
        for (Entity e : loaded) {
            if (!e.isPassenger()) newRootIds.add(e.getUUID());
        }
        List<Entity> newRegistry = new ArrayList<>();
        // ★ 去重：loadEntitiesRecursive 的返回列表若含乘客，外层 for 与
        // getPassengers() 递归会碰到同一实体对象。IdentityHashSet 保证每个实体
        // 只注册一次。
        Set<Entity> registered = Collections.newSetFromMap(new IdentityHashMap<>());
        int added = 0, removed = 0, keptCount = 0;
        // ---- 1. 移除：快照里已消失的根（连乘客一起摘）----
        for (Entity oldRoot : oldRoots.values()) {
            if (!newRootIds.contains(oldRoot.getUUID())) {
                removeSubtree(p, oldRoot);
                removed++;
            }
        }
        // ---- 2. 保留 or 注册（只遍历根；乘客随根的递归注册走）----
        for (Entity e : loaded) {
            if (e.isPassenger()) continue;
            Entity kept = oldRoots.get(e.getUUID());
            if (kept != null) {
                // 乘客名单变了（上下骑乘）→ 整棵子树重建，别做半新旧拼接
                boolean passengersChanged = kept.getPassengers().size() != e.getPassengers().size();
                if (!passengersChanged) {
                    for (int i = 0; i < kept.getPassengers().size(); i++) {
                        if (!kept.getPassengers().get(i).getUUID().equals(e.getPassengers().get(i).getUUID())) {
                            passengersChanged = true;
                            break;
                        }
                    }
                }
                if (!passengersChanged) {
                    // 漏流保险：漂移超过 16 格说明增量流断了很久，认快照位置。
                    // 常态不触发——增量流（10Hz）永远比快照新。
                    if (kept.position().distanceToSqr(e.position()) > 256.0) {
                        kept.snapTo(e.position(), e.getYRot(), e.getXRot());
                    }
                    if (registered.add(kept)) {
                        newRegistry.add(kept);
                        keptCount++;
                        for (Entity pas : kept.getPassengers()) {
                            if (registered.add(pas)) newRegistry.add(pas);
                        }
                    }
                    continue;
                }
                removeSubtree(p, kept);
                removed++;
            }
            // ---- 3. 新增 / 乘客变更后重建：整棵子树注册，IdentityHashSet 防重 ----
            if (registerWithPassengers(p.level, newRegistry, e, registered)) added++;
        }
        p.injectedEntities.clear();
        p.injectedEntities.addAll(newRegistry);
        StpConfig.debug("snapshot diff {}: built={} kept={} added={} removed={} injected={}",
                p.dimension.identifier(), loaded.size(), keptCount, added, removed, p.injectedEntities.size());
        // 差分下 added=0 是稳态（不是可疑信号）；只有「老池空 + 全注册失败」才告警
        if (added == 0 && !loaded.isEmpty() && oldRoots.isEmpty()) {
            StpConfig.warn("snapshot swap {}: built {} but injected 0 — addEntity path suspect", p.dimension.identifier(), loaded.size());
        }
        p.lastAppliedEntityCount = p.injectedEntities.size();
        // 换血不 bump revision：实体是每帧从 injectedEntities 提取的活体层，不进网格。
        // bump 会引发 33³ mesh + VBO 重传 + holeRevision 连锁重建，纯浪费。
        // 回放快照落地前积压的增量
        if (!p.pendingDelta.isEmpty()) {
            int replayed = 0;
            for (StpPackets.StpEntityDeltaS2C.Entry en : p.pendingDelta.values()) {
                Entity e = findInjected(p, en.uuid());
                if (e == null) continue;
                applyOneDelta(p, e, en);
                replayed++;
            }
            p.pendingDelta.clear();
            if (replayed > 0) {
                StpConfig.debug("delta replay {}: {}", p.dimension.identifier(), replayed);
            }
        }
    }

    /** 摘除一棵骑乘子树（根 + 递归乘客）。差分换血的移除路径。 */
    private static void removeSubtree(Prepared p, Entity root) {
        for (Entity passenger : root.getPassengers()) {
            removeSubtree(p, passenger);
        }
        p.lastTarget.remove(root.getUUID());
        try {
            p.level.removeEntity(root.getId(), Entity.RemovalReason.DISCARDED);
        } catch (Throwable ignored) {}
    }

    /** ValueInputList 无 size()（26.3 实锤）：迭代计数。参数用 Iterable 免引入新 import。 */
    private static int countChildren(Iterable<ValueInput> list) {
        int n = 0;
        for (ValueInput ignored : list) {
            n++;
        }
        return n;
    }

    /**
     * 递归注册实体与乘客。
     *
     * @param seen 已注册实体集合（IdentityHashSet）；命中即跳过——防止
     *             {@code loadEntitiesRecursive} 返回列表已含乘客时同一实体被注册两次
     *             （id 被覆盖、registry 出现重复引用）
     * @return true = 本次新注册；false = 已注册过（去重跳过，不计数）
     */
    private static boolean registerWithPassengers(ClientLevel level, List<Entity> registry, Entity entity, Set<Entity> seen) {
        if (!seen.add(entity)) return false;
        entity.setId(SNAPSHOT_ENTITY_IDS.incrementAndGet());
        level.addEntity(entity);
        registry.add(entity);
        for (Entity passenger : entity.getPassengers()) {
            registerWithPassengers(level, registry, passenger, seen);
        }
        return true;
    }

    private static Entity createSnapshotPlayer(ClientLevel level, ClientPacketListener conn, ValueInput pt) {
        UUID uuid = new UUID(pt.getLongOr("DM_UUID_MOST", 0L), pt.getLongOr("DM_UUID_LEAST", 0L));
        if (uuid.getMostSignificantBits() == 0L && uuid.getLeastSignificantBits() == 0L) return null;
        PlayerInfo info = conn.getPlayerInfo(uuid);
        if (info == null) return null;
        RemotePlayer rp = new RemotePlayer(level, info.getProfile());
        rp.load(pt);
        return rp;
    }

    // ============================================================
    // 实体增量流（按维度路由）
    // ============================================================
    private record PendingDelta(ResourceKey<Level> dim, StpPackets.StpEntityDeltaS2C payload) {}

    private static final ConcurrentLinkedQueue<PendingDelta> PENDING_DELTAS = new ConcurrentLinkedQueue<>();

    /** 上次实际应用的增量目标（备忘录值对象）。全 double：accessor 若返回
     * float，widening 幂等，同一编码的重复目标解码后<b>逐位相等</b>——
     * record.equals 即「服务端这拍没动」。对编码量化天然免疫。 */
    private record AppliedTarget(double x, double y, double z, double bodyYaw, double pitch, double headYaw, int pose, int flags) {}

    public static void onEntityDelta(StpPackets.StpEntityDeltaS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) return;
        PENDING_DELTAS.add(new PendingDelta(target.dimension, payload));
    }

    /** 一次 uuid 索引替代逐条线性扫（100 实体 × 50 动条目 = 每包 5000 次比较 → O(1)）。 */
    private static void applyEntityDelta(Prepared p, StpPackets.StpEntityDeltaS2C payload) {
        Map<UUID, Entity> byUuid = new HashMap<>();
        for (Entity e : p.injectedEntities) byUuid.put(e.getUUID(), e);
        for (StpPackets.StpEntityDeltaS2C.Entry en : payload.entries()) {
            Entity e = byUuid.get(en.uuid());
            if (e == null) {
                // 快照还没注入（本维度区块没排空 / 正在重灌）→ 缓存而不是丢弃。
                // 丢弃 = 实体永远停在快照位置。
                p.pendingDelta.put(en.uuid(), en);
                continue;
            }
            applyOneDelta(p, e, en);
        }
        // 防泄漏：真消失的实体不会无限积压（gone 分支同步摘除）
        if (p.pendingDelta.size() > 512) p.pendingDelta.clear();
        for (UUID gone : payload.gone()) {
            p.pendingDelta.remove(gone);
            p.lastTarget.remove(gone);
            Entity e = byUuid.remove(gone);
            if (e != null) {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
                p.injectedEntities.remove(e);
            }
        }
    }

    private static void applyOneDelta(Prepared p, Entity e, StpPackets.StpEntityDeltaS2C.Entry en) {
        AppliedTarget target = new AppliedTarget(en.x(), en.y(), en.z(), en.bodyYaw(), en.pitch(), en.headYaw(), en.pose(), en.flags());
        // ===== 目标备忘录：与上拍逐位相同的目标直接跳过 =====
        // 残余颤抖的正主：编码量化让「目标 vs 当前」永远差一个步长
        // （float 在大坐标下 ≈1–2mm，超过 1mm 的静止阈值）→ 每 100ms 判一次
        // 「动了」→ lerpSteps 重置 → 实体永远在追一个差毫米级的靶子。
        // 阈值路线对编码精度不免疫；备忘录路线免疫：目标位级没变就不碰，
        // 与 vanilla「静止实体不发移动包」同语义。
        // 漂移保险：位姿离目标 >0.25 格 / >5°（被真实扰动过）才重发纠正——
        // 比量化步长大三个数量级，比「真的被挪走」小一个数量级以上。
        AppliedTarget last = p.lastTarget.get(e.getUUID());
        if (target.equals(last)
                && distSqrTo(e, target) < 0.0625
                && angleClose(e.getYRot(), (float) target.bodyYaw(), 5.0f)
                && angleClose(e.getXRot(), (float) target.pitch(), 5.0f)) {
            if (p.memoSkips++ == 0) {
                StpConfig.debug("delta memo active for {} — repeated targets suppressed", p.dimension.identifier());
            }
            return;
        }
        Vec3 pos = new Vec3(en.x(), en.y(), en.z());
        if (e.position().distanceToSqr(pos) > 4096.0) {
            e.snapTo(pos, en.bodyYaw(), en.pitch());
        } else if (e.position().distanceToSqr(pos) > 1.0e-6
                || !angleClose(e.getYRot(), en.bodyYaw())
                || !angleClose(e.getXRot(), en.pitch())) {
            // 静止短路：位置/朝向都没变就别碰 lerp——每次 moveOrInterpolateTo
            // 都把 lerpSteps 重置为 3，10Hz 无脑重置本身就是抖动源，
            // 静止实体（盔甲架！）恰恰是抖动最显眼的。
            e.moveOrInterpolateTo(pos, en.bodyYaw(), en.pitch());
        }
        // 头部同理：角度没变不设目标。wrap-aware 比较，防 ±180 边界翻摆。
        if (!angleClose(e.getYHeadRot(), en.headYaw())) {
            e.lerpHeadTo(en.headYaw(), 3);
        }
        if (e instanceof RemotePlayer rp) applyPlayerDelta(rp, en);
        p.lastTarget.put(e.getUUID(), target);
    }

    /** 备忘录漂移保险用的距离平方（免 Vec3 分配）。 */
    private static double distSqrTo(Entity e, AppliedTarget t) {
        double dx = e.getX() - t.x(), dy = e.getY() - t.y(), dz = e.getZ() - t.z();
        return dx * dx + dy * dy + dz * dz;
    }

    /** wrap-aware 角度比较：±0.05° 内视为相等（170° 与 -190° 视为同角）。 */
    private static boolean angleClose(float a, float b) {
        return angleClose(a, b, 0.05f);
    }

    /** 容差版：备忘录漂移保险用 5°。 */
    private static boolean angleClose(float a, float b, float toleranceDeg) {
        return Math.abs(Mth.wrapDegrees(b - a)) < toleranceDeg;
    }

    private static void applyPlayerDelta(RemotePlayer rp, StpPackets.StpEntityDeltaS2C.Entry en) {
        Pose[] poses = Pose.values();
        // 同值短路：setPose 会走 refreshDimensions，每条增量无脑设一遍纯属白烧
        if (en.pose() >= 0 && en.pose() < poses.length && rp.getPose() != poses[en.pose()]) {
            rp.setPose(poses[en.pose()]);
        }
        boolean sprint = (en.flags() & StpPackets.StpEntityDeltaS2C.FLAG_SPRINT) != 0;
        if (rp.isSprinting() != sprint) rp.setSprinting(sprint);
    }

    private static Entity findInjected(Prepared p, UUID uuid) {
        for (Entity e : p.injectedEntities) {
            if (uuid.equals(e.getUUID())) return e;
        }
        return null;
    }

    // ============================================================
    // 影世界步进（遍历全池）
    // ============================================================
    /**
     * 每 tick 步进池内全部条目：时间推进 + 实体 tick。刻意<b>不 touch</b>——
     * 步进只证明数据存在，保鲜由「服务端仍在同步」与「门户正在渲染」负责。
     *
     * <p>dayTime 只步进本地快照、不写 levelData / clockManager：26.3 的
     * {@code ClientLevelData} 没有 dayTime 字段（反编译实锤），时间在
     * {@code connection.clockManager()}——per-连接共享、由主世界时间包驱动；
     * 写入会污染主世界，且多维度各自 dayTime 也无法用共享时钟表达。
     * 昼夜表现由自有链承担：dayTimeFor → PortalViewManager.computeSkyFactor。
     *
     * <p>不受交接宽限约束：实体 tick 是轻活（每条目一次 tickEntities），
     * 宽限要挡的是区块写入那种「建空区块 + 解码光照 + 标脏」的单拍数 ms 大户。
     */
    public static void tickShadowWorld() {
        for (Prepared p : POOL.values()) {
            if (p.isExpired(System.currentTimeMillis())) continue;
            if (p.dayTime >= 0) {
                p.dayTime++;
            }
            try {
                p.level.tickEntities();
            } catch (Throwable t) {
                StpConfig.warn("shadow world tick {} failed: {}", p.dimension.identifier(), t.toString());
            }
            try {
                p.level.tickBlockEntities();
            } catch (Throwable t) {
                StpConfig.warn("shadow block entities {} failed: {}", p.dimension.identifier(), t.toString());
            }
            try {
                Set<BlockPos> anchors = PRIORITY_ANCHORS.get(p.dimension);
                if (anchors != null && !anchors.isEmpty()) {
                    for (BlockPos a : anchors) {
                        p.level.animateTick(a.getX(), a.getY(), a.getZ());
                    }
                } else if (p.viewCenterSet) {
                    p.level.animateTick((p.centerChunkX << 4) + 8, 64, (p.centerChunkZ << 4) + 8);
                }
                p.particleEngine.tick();
            } catch (Throwable t) {
                StpConfig.warn("shadow particles {} failed: {}", p.dimension.identifier(), t.toString());
            }
        }
    }

    /** ★ 新增：供 Mixin 调用。如果当前 Level 是预加载池的 Level，则将粒子加到池内的 ParticleEngine 里。 */
    public static boolean tryAddParticleToPool(ClientLevel level, net.minecraft.core.particles.ParticleOptions options, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed) {
        Prepared p = POOL.get(level.dimension());
        if (p != null && p.level == level) {
            p.particleEngine.createParticle(options, x, y, z, xSpeed, ySpeed, zSpeed);
            return true; // 拦截成功，阻止原版加到全局引擎
        }
        return false;
    }

    // ============================================================
    // 主线程 tick（按条目应用，预算分摊）
    // ============================================================
    /** 每 tick：过期清扫 → 交接观察窗 → 宽限让路 → 限量写区块 → 注入实体 → 应用增量 → 泵送光照。 */
    public static void tick() {
        long now = System.currentTimeMillis();
        // ---- 过期清扫必须在早退判定【之前】：30s 过期是池唯一回收器，
        // 排在早退之后 = 流停后队列排空 → tick 每次直接返回 → 过期条目没人收。
        for (Prepared p : POOL.values()) {
            if (p.isExpired(now)) {
                StpConfig.debug("prepared level for {} expired, discarded", p.dimension.identifier());
                disposePrepared(p);
            }
        }
        // ---- 交接观察窗（必须排在早退判定【之前】）----
        // 认领扫已删：cache 重置路径下编译由「服务端重发区块走创建分支 +
        // tracker 重建全脏」驱动，重发脏标记冗余（实证：TP 路径完全健康）。
        // 这里只留撤单：正常穿门（标志已被消费）、respawn 中断、注入点失配
        // 等泄漏场景，观察窗过期统一作废 handedOver 与无缝标志/交接中心。
        ClientLevel ho = handedOver;
        if (ho != null && now - handedOverMs > STP_INTENT_WINDOW_MS) {
            handedOver = null;
            pendingOverlaySkip = false;
            pendingHandoverCenter = 0;
        }
        // ---- 交接宽限窗：主线程整拍让给 vanilla 的首波 section 编译 + 区块洪泛 ----
        // 位置纪律：簿记（过期清扫 / 观察窗撤单）在上方【照常跑完】，宽限只拦
        // 下面「花钱」的应用段——与 CommitGate 同一条纪律：拦花钱的，不拦记账的。
        // 暂停扛得住：到达 ≤ 12/tick（服务端每玩家预算闸），50ms 至多积 12 个包，
        // 离 512 上限远；交接残留直写 handedOver 的路径也只是晚 50ms——
        // vanilla 自己的区块流同时在灌同一片区域，不产生可感知的洞。
        if (inHandoverGrace()) return;
        if (PENDING_COUNT.get() == 0 && PENDING_ENTITIES.isEmpty() && PENDING_DELTAS.isEmpty() && !anyLightPumpDirty()) return;
        int budget = StpConfig.CLIENT_APPLY_PER_TICK;
        if (budget > 0 && PENDING_COUNT.get() > 0) {
            // 锚点优先排序：穿门转头场景锚点 3×3 不排在 289 个包的中段
            List<PendingChunk> batch = new ArrayList<>();
            PendingChunk pc;
            while ((pc = dequeueChunk()) != null) batch.add(pc);
            if (!PRIORITY_ANCHORS.isEmpty()) {
                // List.sort 稳定：距离相同的保持 FIFO 相对序
                batch.sort(Comparator.comparingDouble(StpClientState::priorityDistance));
            }
            // 时间闸：数量上限管平均速率，时间上限管单帧尖峰（区块首次写入 =
            // 建空区块 + 解码光照 + section 标脏，单个可达数 ms）。
            // 至少应用 2 个再查时间，防极端慢块拖死排空。
            long deadline = System.nanoTime() + StpConfig.CLIENT_APPLY_BUDGET_MS * 1_000_000L;
            int applied = 0;
            int i = 0;
            for (; i < batch.size() && applied < budget; i++) {
                if (applied >= 2 && System.nanoTime() >= deadline) break;
                PendingChunk chunk = batch.get(i);
                Prepared target = POOL.get(chunk.dim());
                if (target == null) {
                    // ★ 交接把条目摘了，队列里可能还压着该维度的尾巴（穿门瞬间的
                    // 289 包爆发正是高发场景）。旧逻辑在这里 continue = 静默丢弃
                    // = 交接后脚下/视野里的洞。现在直接写进已交接的 level——
                    // 新 cache 上恰走创建分支，等于替 vanilla 干活。
                    ClientLevel ho2 = handedOver;
                    if (ho2 != null && Minecraft.getInstance().level == ho2 && chunk.dim().equals(ho2.dimension())) {
                        try {
                            ho2.getChunkSource().replaceWithPacketData(chunk.x(), chunk.z(), chunk.data());
                            applyLight(ho2, chunk.light(), chunk.x(), chunk.z());
                            enableChunkLight(ho2, chunk.x(), chunk.z());
                            applied++;
                        } catch (Throwable t) {
                            StpConfig.warn("applying leftover chunk {}/{} to handed-over level failed: {}", chunk.x(), chunk.z(), t.toString());
                        }
                    }
                    continue;
                }
                try {
                    LevelExtractor main = Minecraft.getInstance().levelExtractor;
                    LevelExtractor prev = ((ClientLevelAccessor) target.level).doctor_m$getLevelExtractor();
                    boolean borrowed = prev != main;
                    if (borrowed) ((ClientLevelAccessor) target.level).doctor_m$setLevelExtractor(main);
                    try {
                        target.level.getChunkSource().replaceWithPacketData(chunk.x(), chunk.z(), chunk.data());
                        applyLight(target.level, chunk.light(), chunk.x(), chunk.z());
                        enableChunkLight(target.level, chunk.x(), chunk.z());
                    } finally {
                        if (borrowed) ((ClientLevelAccessor) target.level).doctor_m$setLevelExtractor(prev);
                    }
                    if (borrowed) {
                        // 借窗口内的标脏路由到了主提取器（section 条目创建在那边）；
                        // 归还后给门户提取器补一次，门景重编译才有脏信号。
                        enableChunkLight(target.level, chunk.x(), chunk.z());
                    }
                } catch (Throwable t) {
                    StpConfig.warn("applying chunk {}/{} failed: {}", chunk.x(), chunk.z(), t.toString());
                }
                target.chunkRevision++;
                applied++;
            }
            // 剩余按（排好序的）顺序放回队列
            for (; i < batch.size(); i++) enqueueChunk(batch.get(i));
        }
        // ---- 实体快照：per 维度门控（该维度还有区块积压就先等）----
        Map<ResourceKey<Level>, Integer> outstanding = new HashMap<>();
        if (PENDING_COUNT.get() > 0) {
            for (PendingChunk pc2 : PENDING) outstanding.merge(pc2.dim(), 1, Integer::sum);
        }
        if (!PENDING_ENTITIES.isEmpty()) {
            List<PendingEntities> drained = new ArrayList<>();
            PendingEntities pe;
            while ((pe = PENDING_ENTITIES.poll()) != null) drained.add(pe);
            Map<ResourceKey<Level>, PendingEntities> latest = new LinkedHashMap<>();
            for (PendingEntities p : drained) latest.put(p.dim(), p);
            for (Map.Entry<ResourceKey<Level>, PendingEntities> en : latest.entrySet()) {
                if (outstanding.containsKey(en.getKey())) {
                    PENDING_ENTITIES.offer(en.getValue());
                    continue;
                }
                Prepared target = POOL.get(en.getKey());
                if (target != null) applyEntitySnapshot(target, en.getValue().root());
            }
        }
        PendingDelta delta;
        while ((delta = PENDING_DELTAS.poll()) != null) {
            Prepared target = POOL.get(delta.dim());
            if (target == null) continue;
            try {
                applyEntityDelta(target, delta.payload());
            } catch (Throwable t) {
                StpConfig.warn("applying entity delta failed: {}", t.toString());
            }
        }
        for (Prepared p : POOL.values()) {
            lightPump(p);
        }
    }

    private static boolean anyLightPumpDirty() {
        for (Prepared p : POOL.values()) {
            if (p.lightPumpDirty) return true;
        }
        return false;
    }

    private static void lightPump(Prepared p) {
        p.level.pollLightUpdates();
        LevelLightEngine engine = p.level.getChunkSource().getLightEngine();
        for (int i = 0; i < 64; i++) {
            if (engine.runLightUpdates() <= 0) {
                if (p.lightPumpDirty) {
                    p.lightPumpDirty = false;
                    p.chunkRevision++;
                }
                return;
            }
        }
        p.lightPumpDirty = true;
    }

    private static void enableChunkLight(ClientLevel level, int x, int z) {
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        LevelChunk chunk = level.getChunkSource().getChunk(x, z, false);
        if (chunk == null) return;
        LevelChunkSection[] sections = chunk.getSections();
        ChunkPos chunkPos = new ChunkPos(x, z);
        for (int sectionIndex = 0; sectionIndex < sections.length; ++sectionIndex) {
            int sectionY = level.getSectionYFromSectionIndex(sectionIndex);
            lightEngine.updateSectionStatus(
                    SectionPos.of(chunkPos, sectionY), sections[sectionIndex].hasOnlyAir());
        }
        level.setSectionRangeDirty(x - 1, level.getMinSectionY(), z - 1, x + 1, level.getMaxSectionY(), z + 1);
    }

    private static void applyLight(ClientLevel level, ClientboundLightUpdatePacketData light, int x, int z) {
        if (light == null) return;
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        ChunkPos chunkPos = new ChunkPos(x, z);
        applyLightLayer(lightEngine, LightLayer.SKY, chunkPos, light.skyYMask(), light.emptySkyYMask(), light.skyUpdates());
        applyLightLayer(lightEngine, LightLayer.BLOCK, chunkPos, light.blockYMask(), light.emptyBlockYMask(), light.blockUpdates());
        lightEngine.setLightEnabled(chunkPos, true);
    }

    private static void applyLightLayer(LevelLightEngine engine, LightLayer layer, ChunkPos pos, BitSet filledMask, BitSet emptyMask, List<byte[]> updates) {
        if (filledMask == null || emptyMask == null || updates == null) return;
        int minLightSection = engine.getMinLightSection();
        int index = 0;
        for (int y = filledMask.nextSetBit(0); y >= 0; y = filledMask.nextSetBit(y + 1)) {
            if (index >= updates.size()) break;
            byte[] data = updates.get(index++);
            engine.queueSectionData(layer, SectionPos.of(pos, y + minLightSection), new DataLayer(data.clone()));
        }
        for (int y = emptyMask.nextSetBit(0); y >= 0; y = emptyMask.nextSetBit(y + 1)) {
            engine.queueSectionData(layer, SectionPos.of(pos, y + minLightSection), new DataLayer());
        }
    }

    // ============================================================
    // 换场（供 Mixin 调用）：只摘目标维度一条，池内其余保留
    // ============================================================
    /**
     * 交接门。判定顺序（每条 vanilla 回退路径都必须作废意图 + 撤销无缝标志）：
     * <ol>
     * <li>无条目 → vanilla；</li>
     * <li>已过期 → 弃条目走 vanilla；</li>
     * <li>★ 无 STP 意图（指令 tp / 其他 mod 传送 / 死亡重生）→ <b>弃条目</b>走 vanilla；</li>
     * <li>就绪门槛：一个区块数据都没收到 → 弃条目走 vanilla（裸掉白屏防线）。</li>
     * </ol>
     * 全部走 → 交接：意图一次性消费；跳屏标志已在 handleRespawn HEAD 上膛
     * （见类头时序表），此处不再碰——这里再上膛 = 屏已开完，慢一步的实测根因；
     * cache 重置 + viewCenter 过户由 mixin 交接分支完成；宽限窗在此上膛
     * （{@link #HANDOVER_GRACE_MS}，只挂成功路径——回退路径走 vanilla 加载屏，
     * 本 mod 无重活需要让路）。
     *
     * <p>弃条目前先 closeFor：把门户上下文过户进 level 字段的 extractor 还原、
     * 释放 GPU 资源——close 幂等（retainOnlyLive 可能已收过），重复调用无害。
     */
    public static ClientLevel consumePreparedLevel(ResourceKey<Level> requestedDimension) {
        Prepared p = POOL.get(requestedDimension);
        if (p == null) {
            abandonStpIntent();
            PortalDimRenderContext.closeFor(requestedDimension);
            return null;
        }
        long now = System.currentTimeMillis();
        if (p.isExpired(now)) {
            LOGGER.info("prepared level for {} expired, discarded", p.dimension.identifier());
            PortalDimRenderContext.closeFor(requestedDimension);
            disposePrepared(p);
            abandonStpIntent();
            return null;
        }
        // ===== ★ STP 意图门：交接只对「STP 穿门」有效 =====
        boolean stpIntent = requestedDimension.equals(stpIntentDim) && now - stpIntentMs < STP_INTENT_WINDOW_MS;
        if (!stpIntent) {
            LOGGER.info("respawn to {} without STP intent; discarding prepared level", p.dimension.identifier());
            PortalDimRenderContext.closeFor(requestedDimension);
            disposePrepared(p);
            abandonStpIntent();
            return null;
        }
        // ===== ★ 就绪门槛：一个区块数据都没收到就交接 = 裸掉白屏 =====
        // 条目保留（不 dispose）：下次 prepare 若 sessionId/dimType 不变会复用
        // 这个 ClientLevel，避免重建。chunkCrc 为空只是「还没收到区块」，
        // 不代表条目无效——服务端可能只是慢了一拍。
        if (p.chunkCrc.isEmpty()) {
            LOGGER.warn("prepared level for {} has no chunk data yet; falling back to vanilla loading", p.dimension.identifier());
            PortalDimRenderContext.closeFor(requestedDimension);
            abandonStpIntent();
            return null;
        }
        stpIntentDim = null;
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {}
        }
        p.injectedEntities.clear();
        POOL.remove(requestedDimension, p);
        PortalDimRenderContext.closeFor(requestedDimension);
        handedOver = p.level;
        handedOverMs = now;
        handoverGraceUntilMs = now + HANDOVER_GRACE_MS;
        LOGGER.info("handed over prepared ClientLevel for {} (seamless: overlay skip armed at respawn HEAD, grace {}ms)",
                p.dimension.identifier(), HANDOVER_GRACE_MS);
        return p.level;
    }

    /**
     * ★ 放弃 STP 交接意图。所有 vanilla 回退路径必调。
     * 同步撤销 HEAD 上膛的交接标志：回退路径（含就绪门槛）必须让 vanilla
     * 加载屏正常打开——标志残留会吞掉回退路径自己的加载屏，玩家直面空世界。
     */
    private static void abandonStpIntent() {
        stpIntentDim = null;
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
    }

    // ============================================================
    // 区块应用优先级（门户锚点，渲染端每帧登记）
    // ============================================================
    private static final Map<ResourceKey<Level>, Set<BlockPos>> PRIORITY_ANCHORS = new ConcurrentHashMap<>();

    /** PortalViewManager 每帧调用：登记各对侧维度的门锚点，整表替换（没人看的维度自动清掉）。
     * 同时承担 viewCenter 设定：门的首锚 = 该维度 cache 的权威中心（只设一次，
     * 之后由 onChunkData 兜底 or 已设标志短路；交接时经 pendingHandoverCenter 过户）。 */
    public static void setPriorityAnchors(Map<Identifier, List<BlockPos>> anchorsByDim) {
        PRIORITY_ANCHORS.clear();
        for (Map.Entry<Identifier, List<BlockPos>> e : anchorsByDim.entrySet()) {
            ResourceKey<Level> dim = keyOf(e.getKey());
            PRIORITY_ANCHORS.put(dim, Set.copyOf(e.getValue()));
            Prepared p = POOL.get(dim);
            if (p != null && !p.viewCenterSet && !e.getValue().isEmpty()) {
                BlockPos a = e.getValue().get(0);
                p.centerChunkX = a.getX() >> 4;
                p.centerChunkZ = a.getZ() >> 4;
                p.level.getChunkSource().updateViewCenter(p.centerChunkX, p.centerChunkZ);
                p.viewCenterSet = true;
                StpConfig.debug("viewCenter set to {}/{} (anchor) for {}", p.centerChunkX, p.centerChunkZ, e.getKey());
            }
        }
    }

    /** 排序键：到该维度最近锚点的 chunk 距离平方；未登记维度排最后（组内保持 FIFO 相对序）。 */
    private static double priorityDistance(PendingChunk c) {
        Set<BlockPos> anchors = PRIORITY_ANCHORS.get(c.dim());
        if (anchors == null || anchors.isEmpty()) return Double.MAX_VALUE;
        double best = Double.MAX_VALUE;
        for (BlockPos a : anchors) {
            double dx = (a.getX() >> 4) - c.x();
            double dz = (a.getZ() >> 4) - c.z();
            double d = dx * dx + dz * dz;
            if (d < best) best = d;
        }
        return best;
    }

    // ============================================================
    // 全局清理
    // ============================================================
    public static void clear() {
        for (Prepared p : POOL.values()) {
            disposePrepared(p);
        }
        POOL.clear();
        stpIntentDim = null;
        handedOver = null;
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
        handoverGraceUntilMs = 0;
        PENDING.clear();
        PENDING_COUNT.set(0);
        PENDING_ENTITIES.clear();
        PENDING_DELTAS.clear();
    }
}