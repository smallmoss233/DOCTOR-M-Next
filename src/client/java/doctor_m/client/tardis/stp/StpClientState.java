package doctor_m.client.tardis.stp;

import doctor_m.client.mixin.accessor.ClientLevelAccessor;
import doctor_m.client.mixin.accessor.ClientPacketListenerAccessor;
import doctor_m.client.mixin.accessor.ParticleEngineAccessor;
import doctor_m.client.tardis.portal.PortalDimRenderContext;
import doctor_m.tardis.stp.StpConfig;
import doctor_m.tardis.stp.StpPackets;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.renderer.extract.LevelExtractor;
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
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.component.SwingAnimation;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * STP 客户端预加载池：为需求集合内每个维度维护一份预构建 {@link ClientLevel}。
 *
 * <p><b>池模型</b>：需求集合 = 玩家附近所有门对侧维度的并集 − 玩家所在维度，按维度
 * 键控天然合并。池无容量上限，唯一回收是 30s 保鲜过期——不要重新引入容量驱逐
 * （会与跟踪集互搏产生驱逐/重建乒乓）。
 *
 * <p><b>窗口契约（单维度上限）</b>：每个池维度只保留以权威中心为中心、切比雪夫半径
 * {@code StpConfig.POOL_WINDOW_CHUNKS} 内的区块。权威中心 = 首锚（门对侧位置），
 * 没锚时首块兜底；门挪出窗口 → 视中心跟到门上。出窗的块：入站不解码不入队不 touch，
 * 排队中的落盘前复查，已落盘的每 tick 释放——drop + 光照 setLightEnabled(false) +
 * 摘 CRC（否则重发被永久去重成洞）+ bump revision 让门户重烘。这是 vanilla
 * 「SetChunkCacheCenter + ForgetLevelChunk」语义的客户端复刻：服务端沿 RWF 飞行路径
 * 乱灌时，池内存上限 = 窗口大小，与飞行距离无关。
 * <b>内存吃紧时窗口收缩到门周围 {@link #MEMORY_SQUEEZE_RADIUS} 圈</b>：只保门景与
 * 交接就绪门槛，其余区块等内存回缓后由服务端重灌（出窗块不入 CRC，天然可重收）。
 *
 * <p><b>保鲜时钟</b>：{@code lastTouchMs} 是唯一过期时钟。touch 点 = prepare 重发、
 * 门户 keepAliveFor、该维度窗口内区块 / 实体流数据——prepare 断供时只要实体流还在发条目
 * 就不能死。{@link #tickShadowWorld()} 刻意不 touch。入站数据找不到活条目 → {@link #warnDrop}。
 *
 * <p><b>交接契约</b>：{@link #consumePreparedLevel} 只在「STP 穿门意图」上膛时交出
 * prepared level。意图由 prepare 的 enterNow 上膛，交接即消费（一次性）；指令 tp /
 * 其他 mod 传送 / 死亡重生碰到池条目 → 弃条目走 vanilla。时序：handleRespawn HEAD
 * 上膛跳屏标志（vanilla 前半段就开加载屏，晚一步就失败）→ new ClientLevel 过五关
 * （意图/条目/过期/就绪）→ startWaitingForNewLevel 吞屏 → RETURN 作废未消费标志
 * （防挂窗期误吞玩家主动 UI）。
 *
 * <p><b>交接宽限窗</b>：交接后 {@link #HANDOVER_GRACE_MS} 内本 mod 主线程重活让路
 * （区块写入泵 + 门户离屏刷新），让给 vanilla 首波 section 编译。与 CommitGate 同一条
 * 纪律：拦花钱的，不拦记账的。
 *
 * <p><b>条目创建路由</b>：LevelExtractor 的 section 条目只在区块创建瞬间经
 * {@code level.levelExtractor} 字段通知创建；门户渲染期间该字段 = extractor2，条目
 * 建错地方 → 交接后画面空白。tick() 的 apply 循环在 replaceWithPacketData 创建瞬间
 * 把字段临时借给主提取器，创建完立刻还原。
 *
 * <p><b>实体快照生命周期</b>：注入实体记在各自 Prepared 上，换血是 UUID 差分而非
 * 全量重建——UUID/乘客名单未变的根实体原样保留（全量重建会把 NBT 里不存在的
 * lerp 状态归零 → 实体抽搐）。增量流带目标备忘录（{@link Prepared#lastTarget}），
 * 与上拍逐位相同的目标跳过——治编码量化颤抖；事件位（SWING/HURT/DEAD）豁免备忘录。
 */
public final class StpClientState {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/STP"); // 仅供 ProblemReporter.ScopedCollector 用

    private StpClientState() {}

    // ---- 固定常量：评审过的既定值，不是配置项 ----

    /** STP 交接意图有效期：防陈旧意图误放行无关 respawn。 */
    private static final long STP_INTENT_WINDOW_MS = 10_000L;

    /** 交接宽限窗：交接后让 vanilla 首波 section 编译先跑，与 CommitGate 同一条纪律（拦花钱的，不拦记账的）。 */
    private static final long HANDOVER_GRACE_MS = 50L;

    /** prepared level 的 chunkRadius 余量：窗口 + 2 圈（雾/读取余量）。门后雾缩到这档属预期。 */
    private static final int CHUNK_RADIUS_MARGIN = 2;

    /** Prepared.keepRadius 的占位默认值：build 后立刻被 min(chunkRadius, POOL_WINDOW_CHUNKS) 覆盖。 */
    private static final int DEFAULT_KEEP_RADIUS = 8;

    /** 快照实体 ID 空间起点：与真实实体 ID 不碰撞。 */
    private static final int SNAPSHOT_ENTITY_ID_BASE = 1 << 30;

    /** 快照换血：漂移超过 16 格 = 增量流断了很久，认快照位置。 */
    private static final double SNAPSHOT_TELEPORT_DIST_SQ = 16.0 * 16.0;

    /** 增量应用：位移超过 64 格直接 snapTo，否则走插值。 */
    private static final double SNAP_DIST_SQ = 64.0 * 64.0;

    /** 增量应用：位移小于此值视为没动，跳过 moveOrInterpolateTo。 */
    private static final double POS_UNCHANGED_EPSILON_SQ = 1.0e-6;

    /** 备忘录命中条件：位置容差 0.25 格（平方）+ 角度容差 5°。 */
    private static final double MEMO_POS_TOL_SQ = 0.25 * 0.25;
    private static final float MEMO_ANGLE_TOL_DEG = 5.0f;

    /** 角度相等判定默认容差。 */
    private static final float ANGLE_EPSILON_DEG = 0.05f;

    /** 头部朝向插值步数（vanilla lerpHeadTo 同款）。 */
    private static final int HEAD_LERP_STEPS = 3;

    /** pendingDelta 泄漏上限。 */
    private static final int PENDING_DELTA_CAP = 512;

    /** 光照泵每 tick 最多跑的迭代数。 */
    private static final int LIGHT_PUMP_BUDGET = 64;

    /** 应用段：至少应用这么多区块才查时间预算。 */
    private static final int MIN_APPLY_BEFORE_DEADLINE = 2;

    /** 丢包告警节流：同一维度 5s 一条。 */
    private static final long DROP_WARN_INTERVAL_MS = 5_000L;

    /** 出窗块告警节流：同一维度 10s 一条。 */
    private static final long FAR_WARN_INTERVAL_MS = 10_000L;

    /** 内存吃紧时的收块半径（区块）：门所在块 + 邻块。保住交接就绪门槛（chunkCrc 非空）。 */
    private static final int MEMORY_SQUEEZE_RADIUS = 1;

    /** 实体快照队列上限：超限丢最旧，防快照洪峰堆积。 */
    private static final int PENDING_ENTITIES_CAP = 8;

    /** 内存告警节流：全局 10s 一条。 */
    private static volatile long lastMemoryWarnMs;

    /** animateTick 兜底中心 Y（世界坐标）。 */
    private static final int AMBIENT_TICK_FALLBACK_Y = 64;

    // ---- Prepared：池内单条目 ----

    private static final class Prepared {
        final UUID sessionId;
        final ResourceKey<Level> dimension;
        final ResourceKey<DimensionType> dimensionType;
        final ClientLevel level;
        final ClientLevel.ClientLevelData levelData;

        /** 对侧 dayTime 快照；-1 = 未同步。每 tick 本地 +1，prepare 重发作真值覆盖。 */
        volatile long dayTime = -1;
        volatile long lastTouchMs;

        /** 区块版本号：区块写入/光照排空/出窗释放时自增，驱动门户重烘。实体换血不 bump。 */
        volatile int chunkRevision;

        /** 光照引擎有积压时置位；排空翻回 false 并 bump 一次 revision。 */
        volatile boolean lightPumpDirty;

        /** 区块内容指纹（重灌去重）。onChunkData 可能在网络线程，须并发容器。出窗释放时同步摘除。 */
        final Map<Long, Integer> chunkCrc = new ConcurrentHashMap<>();

        /** 当前真正落在这块 level 里的区块 key（主线程独占）。窗口释放的事实来源。 */
        final Set<Long> liveChunks = new HashSet<>();

        /** 保留窗口半径（区块数，切比雪夫）。min(level 的 chunkRadius, StpConfig.POOL_WINDOW_CHUNKS)。 */
        int keepRadius = DEFAULT_KEEP_RADIUS;

        /** 注入的快照实体。主线程增删。 */
        final List<Entity> injectedEntities = new ArrayList<>();

        /** 天气强度快照（0=晴）。 */
        volatile float rainStrength;

        /** 雷强度快照：S2C payload 暂未携带，恒 0（要闪电再加字段）。 */
        volatile float thunderStrength;

        /** 权威视中心（区块坐标）。首锚 = 门对侧；没锚时首块兜底。门挪出窗口时跟着挪。 */
        volatile boolean viewCenterSet;
        volatile int centerChunkX, centerChunkZ;

        /** 快照落地前积压的增量，落地后回放。 */
        final Map<UUID, StpPackets.StpEntityDeltaS2C.Entry> pendingDelta = new LinkedHashMap<>();

        /** 增量目标备忘录。主线程独占。 */
        final Map<UUID, AppliedTarget> lastTarget = new HashMap<>();
        int memoSkips;

        /** 独立粒子引擎：隔离预载维度粒子。 */
        public final ParticleEngine particleEngine;

        Prepared(UUID sessionId, ResourceKey<Level> dimension, ResourceKey<DimensionType> dimensionType, ClientLevel level, ClientLevel.ClientLevelData levelData) {
            this.sessionId = sessionId;
            this.dimension = dimension;
            this.dimensionType = dimensionType;
            this.level = level;
            this.levelData = levelData;
            this.lastTouchMs = System.currentTimeMillis();
            this.particleEngine = new ParticleEngine(level, ((ParticleEngineAccessor) Minecraft.getInstance().particleEngine).getResourceManager());
        }

        void touch() {
            this.lastTouchMs = System.currentTimeMillis();
        }

        boolean isExpired(long nowMs) {
            return nowMs - lastTouchMs > StpConfig.PREPARE_TIMEOUT_MS;
        }
    }

    /** 26.3 无 ChunkPos.asLong 静态入口，本地等价实现（负数安全）。 */
    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    private static int keyX(long key) {
        return (int) (key >>> 32);
    }

    private static int keyZ(long key) {
        return (int) key;
    }

    private static boolean inWindow(int x, int z, int cx, int cz, int r) {
        return Math.max(Math.abs(x - cx), Math.abs(z - cz)) <= r;
    }

    private static boolean inWindow(long key, int cx, int cz, int r) {
        return inWindow(keyX(key), keyZ(key), cx, cz, r);
    }

    // ---- 内存感知收块 ----

    /** 真实可用堆 = 已分配内空闲 + 尚未向 JVM 要的额度（max−total）。
     *  只看 freeMemory 会把 GC 前的正常低谷误判成内存紧张。 */
    private static long availableHeap() {
        Runtime rt = Runtime.getRuntime();
        return rt.freeMemory() + (rt.maxMemory() - rt.totalMemory());
    }

    /** 入队内存闸：可用堆低于 max(128MB, maxMemory/16) 视为「可能紧张」。 */
    private static long intakeMemoryFloor() {
        return Math.max(128L << 20, Runtime.getRuntime().maxMemory() / 16);
    }

    /** 持续压力判定：读数连续 5s 低于闸值才算真紧。单次低谷是 GC 节律，
     *  靠它防抖——闸门抖动的代价就是收块窗口反复横跳、池永远铺不满。 */
    private static volatile long lowMemorySinceMs;

    private static boolean lowMemoryForIntake() {
        if (availableHeap() >= intakeMemoryFloor()) {
            lowMemorySinceMs = 0L;
            return false;
        }
        long now = System.currentTimeMillis();
        if (lowMemorySinceMs == 0L) lowMemorySinceMs = now;
        return now - lowMemorySinceMs >= 5_000L;
    }

    /** 收块半径：只节流「新 intake」。已落盘区块永不被内存收缩驱逐——
     *  驱逐会摘 CRC，服务端要等 30s 全量洪泛才重发，铺窗进度直接清零。 */
    private static int intakeRadius(Prepared p) {
        if (lowMemoryForIntake()) {
            warnMemorySqueezed();
            return Math.min(p.keepRadius, MEMORY_SQUEEZE_RADIUS);
        }
        return p.keepRadius;
    }

    /** 收块准入：首块前不设闸（首块即中心）；之后按（可能收缩的）intake 半径。 */
    private static boolean admitted(Prepared p, int x, int z) {
        if (!p.viewCenterSet) return true;
        return inWindow(x, z, p.centerChunkX, p.centerChunkZ, intakeRadius(p));
    }

    private static void warnMemorySqueezed() {
        long now = System.currentTimeMillis();
        if (now - lastMemoryWarnMs < 10_000L) return;
        lastMemoryWarnMs = now;
        StpConfig.warn("client heap low (available {}MB, sustained 5s); throttling pool intake to door chunks (radius {})",
                availableHeap() >> 20, MEMORY_SQUEEZE_RADIUS);
    }

    // ---- 池与交接意图 ----

    private static final Map<ResourceKey<Level>, Prepared> POOL = new ConcurrentHashMap<>();

    /** 交接门只认它，不认「池里有没有条目」（否则劫持非 STP 传送）。 */
    private static volatile ResourceKey<Level> stpIntentDim;
    private static volatile long stpIntentMs;

    /** 已交接的 level：观察窗锚点 + 队列残留区块的直写目标。 */
    private static volatile ClientLevel handedOver;
    private static volatile long handedOverMs;
    private static volatile long handoverGraceUntilMs;

    public static boolean inHandoverGrace() {
        return System.currentTimeMillis() < handoverGraceUntilMs;
    }

    /** 跳屏标志：handleRespawn HEAD 上膛、startWaitingForNewLevel 内消费。三层防泄漏。 */
    private static volatile boolean pendingOverlaySkip;

    /** 预载 viewCenter（chunkKey 打包，0 = 未设）：交接瞬间打进重置后的新 cache。 */
    private static volatile long pendingHandoverCenter;

    public static boolean consumeOverlaySkip() {
        boolean v = pendingOverlaySkip;
        pendingOverlaySkip = false;
        return v;
    }

    public static long consumeHandoverCenter() {
        long v = pendingHandoverCenter;
        pendingHandoverCenter = 0;
        return v;
    }

    /** handleRespawn HEAD：新鲜意图 → 提前上膛跳屏标志 + viewCenter（必须早于 vanilla 开屏）。 */
    public static void armOverlayForPendingHandover() {
        ResourceKey<Level> dim = stpIntentDim;
        if (dim == null || System.currentTimeMillis() - stpIntentMs >= STP_INTENT_WINDOW_MS) return;
        pendingOverlaySkip = true;
        Prepared p = POOL.get(dim);
        if (p != null && p.viewCenterSet) {
            pendingHandoverCenter = chunkKey(p.centerChunkX, p.centerChunkZ);
        }
    }

    /** handleRespawn 退出点：标志无人消费 → 立即作废，防挂窗期误吞玩家 UI。 */
    public static void discardUnconsumedOverlaySkip() {
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
    }

    private static ResourceKey<Level> keyOf(Identifier dimensionId) {
        return ResourceKey.create(Registries.DIMENSION, dimensionId);
    }

    // ---- 门户渲染查询口（按维度，杜绝错画别门）----

    public static ClientLevel portalLevelFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? null : p.level;
    }

    public static long dayTimeFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? -1 : p.dayTime;
    }

    /** 门户天气回填用：对侧维度快照里的雨强度；没快照就是 0（晴天）。 */
    public static float rainStrengthFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? 0.0F : p.rainStrength;
    }

    /** 门户天气回填用：对侧维度快照里的雷强度；没快照就是 0。 */
    public static float thunderStrengthFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        return p == null ? 0.0F : p.thunderStrength;
    }

    public static void keepAliveFor(Identifier dimensionId) {
        Prepared p = POOL.get(keyOf(dimensionId));
        if (p != null) p.touch();
    }

    public static ParticleEngine poolParticleEngineFor(ClientLevel level) {
        Prepared p = POOL.get(level.dimension());
        return p != null && p.level == level ? p.particleEngine : null;
    }

    // ---- prepare 包（按维度路由进池）----

    public static void onPrepare(StpPackets.StpPrepareS2C payload) {
        ResourceKey<Level> dim = keyOf(payload.dimensionId());
        Prepared current = POOL.get(dim);

        boolean reusable = current != null
                && !current.isExpired(System.currentTimeMillis())
                && payload.sessionId().equals(current.sessionId)
                && payload.dimensionTypeId().equals(current.dimensionType.identifier());

        if (reusable) {
            current.dayTime = payload.dayTime();
            current.rainStrength = payload.rainStrength();
            current.touch();
        } else {
            if (current != null) disposePrepared(current);
            purgePendingChunks(dim); // 换代：清掉排队中的旧区块，防灌进新池
            if (!build(payload, dim)) {
                if (payload.enterNow()) abandonStpIntent(); // build 失败不留半上膛状态
                return;
            }
        }

        if (payload.enterNow()) {
            stpIntentDim = POOL.containsKey(dim) ? dim : null;
            stpIntentMs = System.currentTimeMillis();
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
        int serverChunkRadius = ((ClientPacketListenerAccessor) conn).doctor_m$getServerChunkRadius();
        int simDist = ((ClientPacketListenerAccessor) conn).doctor_m$getServerSimulationDistance();

        // prepared 影世界的 chunkRadius 不跟主世界视距：池窗口由 keepRadius
        // （POOL_WINDOW_CHUNKS）独立决定，视距 16 时 prepared level 白背一圈半径派生结构。
        // 两个 ClientLevel 并存是本 mod 常态，这里是基线 commit 的免费折扣。
        // 门后雾若读 level 半径会缩到窗口 + CHUNK_RADIUS_MARGIN 档——窗口本来就只有 8，属预期。
        int chunkRadius = Math.min(serverChunkRadius, StpConfig.POOL_WINDOW_CHUNKS + CHUNK_RADIUS_MARGIN);

        try {
            // extractor 实参传主提取器：门户上下文会临时换掉、close 时还回
            ClientLevel level = new ClientLevel(conn, levelData, dim, holderOpt.get(), chunkRadius, simDist, mc.levelExtractor, false, payload.biomeZoomSeed(), payload.seaLevel());
            Prepared p = new Prepared(payload.sessionId(), dim, dimTypeKey, level, levelData);
            p.dayTime = payload.dayTime();
            p.rainStrength = payload.rainStrength();
            p.keepRadius = Math.max(1, Math.min(chunkRadius, StpConfig.POOL_WINDOW_CHUNKS));
            POOL.put(dim, p); // 关键调用点：池条目创建（一个维度一条）
            StpConfig.debug("prebuilt ClientLevel for {} (chunkRadius={}, simDist={}, keepRadius={})",
                    payload.dimensionId(), chunkRadius, simDist, p.keepRadius);
            return true;
        } catch (Throwable t) {
            StpConfig.warn("prebuilding ClientLevel for {} failed", payload.dimensionId(), t);
            return false;
        }
    }

    /**
     * 条目整体丢弃。顺序有讲究：
     * <ol>
     * <li>先摘池引用，防止 closeFor 期间并发再入；</li>
     * <li>实体摘除 → 簿记清空 → native 释放（ctx 的 LevelRenderer/extractor）；</li>
     * <li><b>最后</b>逐块 drop + setLightEnabled(false) 再清 liveChunks——
     * 清早了循环空转，一块都放不掉（补丁叠加留下的顺序错，已修）。</li>
     * </ol>
     */
    private static void disposePrepared(Prepared p) {
        POOL.remove(p.dimension, p);
        if (p.particleEngine != null) p.particleEngine.clearParticles();
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {
                // 清理路径：失败无后续影响，条目即将整体丢弃
            }
        }
        p.injectedEntities.clear();
        p.lastTarget.clear();
        p.pendingDelta.clear();
        p.chunkCrc.clear();

        // native 释放主战场：ctx 的 LevelRenderer/extractor
        //（26.3 反编译确认：ClientLevel 本身无 close、无 native——chunkSource/
        // entityStorage 全是堆，extractor 由外部持有；摘掉引用后整图随 GC 回收）
        PortalDimRenderContext.closeFor(p.dimension);

        // 堆侧提前释放（卫生，非必需）：逐块走 vanilla unload 同款语义
        // ——drop + setLightEnabled(false) + 实体停 tick，与 evictChunk 同一套已验证 API
        ClientChunkCache cache = p.level.getChunkSource();
        for (long key : new ArrayList<>(p.liveChunks)) {
            int x = keyX(key), z = keyZ(key);
            ChunkPos pos = new ChunkPos(x, z);
            try {
                cache.drop(pos);
            } catch (Throwable t) {
                StpConfig.warn("dropping chunk {}/{} from {} during dispose failed", x, z, p.dimension.identifier(), t);
            }
            try {
                cache.getLightEngine().setLightEnabled(pos, false);
            } catch (Throwable t) {
                StpConfig.warn("releasing light for chunk {}/{} in {} during dispose failed", x, z, p.dimension.identifier(), t);
            }
        }
        p.liveChunks.clear();
    }

    public static boolean isPoolLevel(ClientLevel level) {
        Prepared p = POOL.get(level.dimension());
        return p != null && p.level == level;
    }

    /** ParticleEngine.add 改道口。@return true = 已改道 */
    public static boolean redirectParticleToPool(ClientLevel particleLevel, Particle particle) {
        if (particleLevel == null || particle == null) return false;
        Prepared p = POOL.get(particleLevel.dimension());
        if (p != null && p.level == particleLevel && p.particleEngine != null) {
            p.particleEngine.add(particle);
            return true;
        }
        return false;
    }

    // ---- 区块数据（按维度路由）----

    private record PendingChunk(int x, int z, ResourceKey<Level> dim, ClientboundLevelChunkPacketData data, ClientboundLightUpdatePacketData light) {}

    private static final ConcurrentLinkedQueue<PendingChunk> PENDING = new ConcurrentLinkedQueue<>();

    /** O(1) 计数器：CLQ.size() 是 O(n) 遍历。软上限语义，微小漂移可接受。 */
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

    /** 换代重建前清掉该维度排队中的旧区块（同步维护计数器）。 */
    private static void purgePendingChunks(ResourceKey<Level> dim) {
        int removed = 0;
        for (Iterator<PendingChunk> it = PENDING.iterator(); it.hasNext(); ) {
            if (it.next().dim().equals(dim)) {
                it.remove();
                removed++;
            }
        }
        if (removed > 0) PENDING_COUNT.addAndGet(-removed);
    }

    public static void onChunkData(StpPackets.StpChunkS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) {
            warnDrop("chunk", payload.dimensionId(), target != null);
            return;
        }

        // 出窗闸：服务端沿 RWF 飞行路径灌的远处块在这里就不进内存——不解码、不入队、不 touch。
        // 内存吃紧时窗口同步收缩（admitted 内部判定），只放行门周围一小圈。
        // 良性数据竞争（网络线程读 volatile center / int 半径），同 viewCenter 兜底的既有纪律。
        if (!admitted(target, payload.chunkX(), payload.chunkZ())) {
            warnFarChunk(target, payload.chunkX(), payload.chunkZ());
            return;
        }
        target.touch();

        Minecraft mc = Minecraft.getInstance();
        ClientPacketListener conn = mc.getConnection();
        if (conn == null) return;

        try {
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(
                    Unpooled.wrappedBuffer(payload.packetData()), conn.registryAccess());
            ClientboundLevelChunkWithLightPacket pkt = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);

            // viewCenter 兜底：首块即中心。已知良性数据竞争（网络线程写 int），不为它加同步
            if (!target.viewCenterSet) {
                target.centerChunkX = pkt.x();
                target.centerChunkZ = pkt.z();
                target.level.getChunkSource().updateViewCenter(pkt.x(), pkt.z());
                target.viewCenterSet = true;
            }

            Long key = chunkKey(pkt.x(), pkt.z());
            int crc = chunkFingerprint(payload.packetData());
            Integer prev = target.chunkCrc.get(key);
            if (prev != null && prev == crc) return; // 重灌未变区块在此拦截

            // 溢出丢包必须同步撤销指纹，否则同内容重发被永久去重（门里永久空洞）。
            // 内存吃紧时队列上限同步收缩，入站压力跟着降。
            int queueLimit = lowMemoryForIntake()
                    ? Math.max(16, StpConfig.CLIENT_QUEUE_LIMIT / 4)
                    : StpConfig.CLIENT_QUEUE_LIMIT;
            while (PENDING_COUNT.get() >= queueLimit) {
                PendingChunk dropped = dequeueChunk();
                if (dropped == null) break;
                Prepared dp = POOL.get(dropped.dim());
                if (dp != null) dp.chunkCrc.remove(chunkKey(dropped.x(), dropped.z()));
            }

            target.chunkCrc.put(key, crc);
            enqueueChunk(new PendingChunk(pkt.x(), pkt.z(), target.dimension, pkt.chunkData(), pkt.lightData()));
        } catch (Throwable t) {
            StpConfig.warn("decoding chunk {}/{} failed", payload.chunkX(), payload.chunkZ(), t);
        }
    }

    private static int chunkFingerprint(byte[] packetData) {
        CRC32 crc = new CRC32();
        crc.update(packetData, 0, packetData.length);
        return (int) crc.getValue();
    }

    /** 释放一个出窗区块：chunk + 光照 DataLayer + 指纹。重发时能重新进窗，不会永久成洞。 */
    private static void evictChunk(Prepared p, long key) {
        int x = keyX(key), z = keyZ(key);
        p.liveChunks.remove(key);
        p.chunkCrc.remove(key);
        try {
            // 26.3 实锤：ClientChunkCache.drop 收 ChunkPos
            p.level.getChunkSource().drop(new ChunkPos(x, z));
        } catch (Throwable t) {
            StpConfig.warn("dropping chunk {}/{} from {} failed", x, z, p.dimension.identifier(), t);
        }
        try {
            // vanilla 的 Forget 路径：setLightEnabled(false) 让光照引擎真正释放该列 section 的 DataLayer
            p.level.getChunkSource().getLightEngine().setLightEnabled(new ChunkPos(x, z), false);
        } catch (Throwable t) {
            StpConfig.warn("releasing light for chunk {}/{} in {} failed", x, z, p.dimension.identifier(), t);
        }
    }

    /**
     * 窗口扫描：把 liveChunks 里出窗的块释放掉。每 tick 跑（在 tick 的早退判定之前），
     * 限 {@code POOL_EVICT_PER_TICK} 个/tick 防帧尖峰；超过预算的下 tick 继续。
     * 内存吃紧时按收缩后的半径扫——远块主动让位给门景。
     */
    private static void sweepWindows() {
        int budget = Math.max(1, StpConfig.POOL_EVICT_PER_TICK);
        for (Prepared p : POOL.values()) {
            if (p.liveChunks.isEmpty() || !p.viewCenterSet) continue;
            int cx = p.centerChunkX, cz = p.centerChunkZ;
            int r = p.keepRadius;
            ArrayList<Long> out = null;
            for (Long key : p.liveChunks) {
                if (inWindow(key, cx, cz, r)) continue;
                if (out == null) out = new ArrayList<>();
                out.add(key);
                if (out.size() >= budget) break;
            }
            if (out == null) continue;
            for (Long key : out) evictChunk(p, key);
            p.chunkRevision++; // 门户重烘一次即可，不按块计
        }
    }

    // ---- 实体快照（按维度路由）----

    private record PendingEntities(ResourceKey<Level> dim, CompoundTag root) {}

    private static final ConcurrentLinkedQueue<PendingEntities> PENDING_ENTITIES = new ConcurrentLinkedQueue();

    /** 快照实体 ID 空间：{@link #SNAPSHOT_ENTITY_ID_BASE} 起步，与真实实体 ID 不碰撞。 */
    private static final AtomicInteger SNAPSHOT_ENTITY_IDS = new AtomicInteger(SNAPSHOT_ENTITY_ID_BASE);

    public static void onEntitySnapshot(StpPackets.StpEntitiesS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) {
            warnDrop("entity snapshot", payload.dimensionId(), target != null);
            return;
        }
        target.touch();
        try {
            CompoundTag root = NbtIo.readCompressed(
                    new ByteArrayInputStream(payload.nbtData()), NbtAccounter.unlimitedHeap());
            while (PENDING_ENTITIES.size() >= PENDING_ENTITIES_CAP) {
                PENDING_ENTITIES.poll(); // 超限丢最旧，防快照洪峰堆积
            }
            PENDING_ENTITIES.add(new PendingEntities(target.dimension, root));
        } catch (Throwable t) {
            StpConfig.warn("decoding entity snapshot failed", t);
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
                        StpConfig.warn("creating snapshot player failed", t);
                    }
                }
            }
        } catch (Throwable t) {
            StpConfig.warn("entity snapshot BUILD failed, keeping {} entities", p.injectedEntities.size(), t);
            return;
        }
        if (loaded.isEmpty() && declared > 0) {
            StpConfig.warn("entity snapshot for {} decoded {} but built 0; keeping {} existing",
                    p.dimension.identifier(), declared, p.injectedEntities.size());
            return;
        }

        // UUID 差分换血：能留的留，护住插值/姿态状态
        Map<UUID, Entity> oldRoots = new HashMap<>();
        for (Entity old : p.injectedEntities) {
            if (!old.isPassenger()) oldRoots.put(old.getUUID(), old);
        }
        Set<UUID> newRootIds = new HashSet<>();
        for (Entity e : loaded) {
            if (!e.isPassenger()) newRootIds.add(e.getUUID());
        }
        List<Entity> newRegistry = new ArrayList<>();
        // IdentityHashSet：loadEntitiesRecursive 的返回列表可能已含乘客，防重复注册
        Set<Entity> registered = Collections.newSetFromMap(new IdentityHashMap<>());
        int added = 0, removed = 0, keptCount = 0;

        // 1. 移除：快照里已消失的根（连乘客一起摘）
        for (Entity oldRoot : oldRoots.values()) {
            if (!newRootIds.contains(oldRoot.getUUID())) {
                removeSubtree(p, oldRoot);
                removed++;
            }
        }
        // 2. 保留 or 注册（只遍历根；乘客随根的递归注册走）
        for (Entity e : loaded) {
            if (e.isPassenger()) continue;
            Entity kept = oldRoots.get(e.getUUID());
            if (kept != null) {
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
                    // 漏流保险：漂移 >16 格说明增量流断了很久，认快照位置
                    if (kept.position().distanceToSqr(e.position()) > SNAPSHOT_TELEPORT_DIST_SQ) {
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
            // 3. 新增 / 乘客变更后重建
            if (registerWithPassengers(p.level, newRegistry, e, registered)) added++;
        }
        p.injectedEntities.clear();
        p.injectedEntities.addAll(newRegistry);
        if (added == 0 && !loaded.isEmpty() && oldRoots.isEmpty()) {
            StpConfig.warn("snapshot swap {}: built {} but injected 0 — addEntity path suspect",
                    p.dimension.identifier(), loaded.size());
        }
        // 换血不 bump revision：实体是活体层，不进网格（bump = 33³ mesh + VBO 重传纯浪费）

        // 回放快照落地前积压的增量
        if (!p.pendingDelta.isEmpty()) {
            for (StpPackets.StpEntityDeltaS2C.Entry en : p.pendingDelta.values()) {
                Entity e = findInjected(p, en.uuid());
                if (e != null) applyOneDelta(p, e, en);
            }
            p.pendingDelta.clear();
        }
    }

    private static void removeSubtree(Prepared p, Entity root) {
        for (Entity passenger : root.getPassengers()) {
            removeSubtree(p, passenger);
        }
        p.lastTarget.remove(root.getUUID());
        try {
            p.level.removeEntity(root.getId(), Entity.RemovalReason.DISCARDED);
        } catch (Throwable ignored) {
            // 清理路径：失败无后续影响
        }
    }

    /** ValueInputList 无 size()（26.3 实锤）：迭代计数。 */
    private static int countChildren(Iterable<ValueInput> list) {
        int n = 0;
        for (ValueInput ignored : list) n++;
        return n;
    }

    /** 递归注册实体与乘客。@return true = 本次新注册；false = 去重跳过 */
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

    // ---- 实体增量流（按维度路由）----

    private record PendingDelta(ResourceKey<Level> dim, StpPackets.StpEntityDeltaS2C payload) {}

    private static final ConcurrentLinkedQueue<PendingDelta> PENDING_DELTAS = new ConcurrentLinkedQueue();

    /** v2 事件位掩码：带事件的条目豁免备忘录。 */
    private static final byte EVENT_BITS = (byte) (StpPackets.StpEntityDeltaS2C.FLAG_SWING
            | StpPackets.StpEntityDeltaS2C.FLAG_HURT | StpPackets.StpEntityDeltaS2C.FLAG_DEAD);

    /** 全 double：accessor 返回 float 时 widening 幂等，record.equals 即「服务端这拍没动」。 */
    private record AppliedTarget(double x, double y, double z, double bodyYaw, double pitch, double headYaw, int pose, int flags) {}

    public static void onEntityDelta(StpPackets.StpEntityDeltaS2C payload) {
        Prepared target = POOL.get(keyOf(payload.dimensionId()));
        if (target == null || target.isExpired(System.currentTimeMillis())) {
            warnDrop("entity delta", payload.dimensionId(), target != null);
            return;
        }
        target.touch();
        PENDING_DELTAS.add(new PendingDelta(target.dimension, payload));
    }

    /** 一次 uuid 索引替代逐条线性扫。 */
    private static void applyEntityDelta(Prepared p, StpPackets.StpEntityDeltaS2C payload) {
        Map<UUID, Entity> byUuid = new HashMap<>();
        for (Entity e : p.injectedEntities) byUuid.put(e.getUUID(), e);
        for (StpPackets.StpEntityDeltaS2C.Entry en : payload.entries()) {
            Entity e = byUuid.get(en.uuid());
            if (e == null) {
                // 快照还没注入 → 缓存而不是丢弃（丢弃 = 永远停在快照位置）
                p.pendingDelta.put(en.uuid(), en);
                continue;
            }
            applyOneDelta(p, e, en);
        }
        if (p.pendingDelta.size() > PENDING_DELTA_CAP) p.pendingDelta.clear(); // 防泄漏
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
        byte flags = en.flags();
        // v2 事件位：永远先应用，备忘录拦不住它们
        if ((flags & StpPackets.StpEntityDeltaS2C.FLAG_DEAD) != 0 && e instanceof LivingEntity le && le.getHealth() > 0.0F) {
            le.setPose(Pose.DYING);
            le.setHealth(0.0F);
        }
        if ((flags & StpPackets.StpEntityDeltaS2C.FLAG_HURT) != 0 && e instanceof LivingEntity le) {
            le.animateHurt(0.0F);
        }
        if ((flags & StpPackets.StpEntityDeltaS2C.FLAG_SWING) != 0 && e instanceof LivingEntity le && le.getHealth() > 0.0F) {
            le.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
        }
        AppliedTarget target = new AppliedTarget(en.x(), en.y(), en.z(), en.bodyYaw(), en.pitch(), en.headYaw(), en.pose(), en.flags());
        boolean hasEvent = (flags & EVENT_BITS) != 0;
        AppliedTarget last = p.lastTarget.get(e.getUUID());
        if (!hasEvent && target.equals(last) && distSqrTo(e, target) < MEMO_POS_TOL_SQ
                && angleClose(e.getYRot(), (float) target.bodyYaw(), MEMO_ANGLE_TOL_DEG)
                && angleClose(e.getXRot(), (float) target.pitch(), MEMO_ANGLE_TOL_DEG)) {
            p.memoSkips++;
            return;
        }
        Vec3 pos = new Vec3(en.x(), en.y(), en.z());
        if (e.position().distanceToSqr(pos) > SNAP_DIST_SQ) {
            e.snapTo(pos, en.bodyYaw(), en.pitch());
        } else if (e.position().distanceToSqr(pos) > POS_UNCHANGED_EPSILON_SQ
                || !angleClose(e.getYRot(), en.bodyYaw()) || !angleClose(e.getXRot(), en.pitch())) {
            e.moveOrInterpolateTo(pos, en.bodyYaw(), en.pitch());
        }
        if (!angleClose(e.getYHeadRot(), en.headYaw())) {
            e.lerpHeadTo(en.headYaw(), HEAD_LERP_STEPS);
        }
        if (e instanceof RemotePlayer rp) applyPlayerDelta(rp, en);
        p.lastTarget.put(e.getUUID(), target);
    }

    private static double distSqrTo(Entity e, AppliedTarget t) {
        double dx = e.getX() - t.x(), dy = e.getY() - t.y(), dz = e.getZ() - t.z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static boolean angleClose(float a, float b) {
        return angleClose(a, b, ANGLE_EPSILON_DEG);
    }

    /** 容差版：±toleranceDeg 内视为相等（170° 与 -190° 同角）；备忘录漂移保险用 {@link #MEMO_ANGLE_TOL_DEG}。 */
    private static boolean angleClose(float a, float b, float toleranceDeg) {
        return Math.abs(Mth.wrapDegrees(b - a)) < toleranceDeg;
    }

    private static void applyPlayerDelta(RemotePlayer rp, StpPackets.StpEntityDeltaS2C.Entry en) {
        Pose[] poses = Pose.values(); // setPose 走 refreshDimensions，同值短路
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

    // ---- 影世界步进（遍历全池）----

    /** 每 tick：时间推进 + 实体 tick（挥拳/红闪/倒地动画在这里推进）。刻意不 touch。 */
    public static void tickShadowWorld() {
        Minecraft mc = Minecraft.getInstance();
        // 时钟回填：雨幕纹理偏移（WeatherEffectRenderer.createRainColumnInstance 的 ticks 参数）和
        // 云位移（CloudRenderer.prepare 的 gameTime 参数）都读 level.getGameTime()，prepared level
        // 不推进就是「滑一小段弹回原位」。gameTime 全维度共享，直接跟主 level。
        // 26.3 实锤：setter 叫 setTimeFromServer，只写 clientLevelData.gameTime、不碰 clockManager——
        // 时钟挂在 connection 上全 level 共享，主 level 的 tick() 已在推它，prepared 绝不能调 tick()/tickTime()。
        long gameTime = mc.level != null ? mc.level.getGameTime() : -1L;
        for (Prepared p : POOL.values()) {
            if (p.isExpired(System.currentTimeMillis())) continue;
            // 26.3 的 ClientLevel 没有 dayTime 存储：dayTime 只住在这里 → GlobalSettingsUniform，不再往 level 里灌
            if (p.dayTime >= 0) p.dayTime++;
            // 先推时钟再 tick 实体：实体 tick 里的动画读 gameTime。
            // 顺手补 vanilla ClientLevel.tick() 末尾的记账：环境属性缓存按 tick 失效
            //（SKY_COLOR / SKY_LIGHT_FACTOR / AMBIENT_PARTICLES 是 time-based 缓存层，
            // 不失效就停在第一次算的值——光照贴图提取器读的正是这些）
            try {
                if (gameTime >= 0L) p.level.setTimeFromServer(gameTime);
                p.level.environmentAttributes().invalidateTickCache();
            } catch (Throwable t) {
                StpConfig.warn("shadow clock {} failed", p.dimension.identifier(), t);
            }
            try {
                p.level.tickEntities();
            } catch (Throwable t) {
                StpConfig.warn("shadow world tick {} failed", p.dimension.identifier(), t);
            }
            try {
                p.level.tickBlockEntities();
            } catch (Throwable t) {
                StpConfig.warn("shadow block entities {} failed", p.dimension.identifier(), t);
            }
            try {
                Set<BlockPos> anchors = PRIORITY_ANCHORS.get(p.dimension);
                if (anchors != null && !anchors.isEmpty()) {
                    for (BlockPos a : anchors) p.level.animateTick(a.getX(), a.getY(), a.getZ());
                } else if (p.viewCenterSet) {
                    p.level.animateTick((p.centerChunkX << 4) + 8, AMBIENT_TICK_FALLBACK_Y, (p.centerChunkZ << 4) + 8);
                }
                p.particleEngine.tick();
            } catch (Throwable t) {
                StpConfig.warn("shadow particles {} failed", p.dimension.identifier(), t);
            }
        }
    }

    /** ClientLevel.addParticle 改道口。@return true = 已改道 */
    public static boolean tryAddParticleToPool(ClientLevel level, net.minecraft.core.particles.ParticleOptions options, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed) {
        Prepared p = POOL.get(level.dimension());
        if (p != null && p.level == level) {
            p.particleEngine.createParticle(options, x, y, z, xSpeed, ySpeed, zSpeed);
            return true;
        }
        return false;
    }

    // ---- 主线程 tick（按条目应用，预算分摊）----

    public static void tick() {
        long now = System.currentTimeMillis();

        // 过期清扫必须在早退判定之前：30s 过期是池唯一回收器
        for (Prepared p : POOL.values()) {
            if (p.isExpired(now)) disposePrepared(p);
        }

        // 交接观察窗撤单：观察窗过期统一作废 handedOver 与无缝标志
        ClientLevel ho = handedOver;
        if (ho != null && now - handedOverMs > STP_INTENT_WINDOW_MS) {
            handedOver = null;
            pendingOverlaySkip = false;
            pendingHandoverCenter = 0;
        }

        // 出窗释放也必须在早退判定之前：中心挪了但队列空时也要收内存。记账类工作，宽限窗不拦
        sweepWindows();

        // 宽限窗只拦「花钱」的应用段，簿记已在上方跑完
        if (inHandoverGrace()) return;

        if (PENDING_COUNT.get() == 0 && PENDING_ENTITIES.isEmpty() && PENDING_DELTAS.isEmpty() && !anyLightPumpDirty()) return;

        int budget = StpConfig.CLIENT_APPLY_PER_TICK;
        if (budget > 0 && PENDING_COUNT.get() > 0) {
            List<PendingChunk> batch = new ArrayList<>();
            PendingChunk pc;
            while ((pc = dequeueChunk()) != null) batch.add(pc);
            if (!PRIORITY_ANCHORS.isEmpty()) {
                batch.sort(Comparator.comparingDouble(StpClientState::priorityDistance)); // 稳定排序保 FIFO
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(StpConfig.CLIENT_APPLY_BUDGET_MS);
            int applied = 0;
            int i = 0;
            for (; i < batch.size() && applied < budget; i++) {
                if (applied >= MIN_APPLY_BEFORE_DEADLINE && System.nanoTime() >= deadline) break; // 至少应用几个再查时间
                PendingChunk chunk = batch.get(i);
                Prepared target = POOL.get(chunk.dim());
                if (target == null) {
                    // 交接把条目摘了，队列里还有该维度尾巴 → 直写已交接的 level
                    ClientLevel ho2 = handedOver;
                    if (ho2 != null && Minecraft.getInstance().level == ho2 && chunk.dim().equals(ho2.dimension())) {
                        try {
                            ho2.getChunkSource().replaceWithPacketData(chunk.x(), chunk.z(), chunk.data());
                            applyLight(ho2, chunk.light(), chunk.x(), chunk.z());
                            enableChunkLight(ho2, chunk.x(), chunk.z());
                            applied++;
                        } catch (Throwable t) {
                            StpConfig.warn("applying leftover chunk {}/{} to handed-over level failed", chunk.x(), chunk.z(), t);
                        }
                    }
                    continue;
                }
                if (!admitted(target, chunk.x(), chunk.z())) {
                    // 排队期间中心挪了或内存收缩：不落盘，指纹同步撤销（服务端重发可再进窗）
                    target.chunkCrc.remove(chunkKey(chunk.x(), chunk.z()));
                    continue;
                }
                try {
                    // 创建瞬间把 extractor 字段借给主提取器（条目创建路由，见类头）
                    LevelExtractor main = Minecraft.getInstance().levelExtractor;
                    LevelExtractor prev = ((ClientLevelAccessor) target.level).doctor_m$getLevelExtractor();
                    boolean borrowed = prev != main;
                    if (borrowed) ((ClientLevelAccessor) target.level).doctor_m$setLevelExtractor(main);
                    try {
                        target.level.getChunkSource().replaceWithPacketData(chunk.x(), chunk.z(), chunk.data());
                        applyLight(target.level, chunk.light(), chunk.x(), chunk.z());
                        enableChunkLight(target.level, chunk.x(), chunk.z());
                        target.liveChunks.add(chunkKey(chunk.x(), chunk.z()));
                    } finally {
                        if (borrowed) ((ClientLevelAccessor) target.level).doctor_m$setLevelExtractor(prev);
                    }
                    if (borrowed) {
                        // 借窗口内的标脏路由到了主提取器；归还后给门户提取器补一次
                        enableChunkLight(target.level, chunk.x(), chunk.z());
                    }
                } catch (Throwable t) {
                    StpConfig.warn("applying chunk {}/{} failed", chunk.x(), chunk.z(), t);
                }
                target.chunkRevision++;
                applied++;
            }
            for (; i < batch.size(); i++) enqueueChunk(batch.get(i));
        }

        // 实体快照：per 维度门控（该维度还有区块积压就先等）
        Map<ResourceKey<Level>, Integer> outstanding = new HashMap<>();
        if (PENDING_COUNT.get() > 0) {
            for (PendingChunk pc2 : PENDING) outstanding.merge(pc2.dim(), 1, Integer::sum);
        }
        if (!PENDING_ENTITIES.isEmpty()) {
            List<PendingEntities> drained = new ArrayList<>();
            PendingEntities pe;
            while ((pe = PENDING_ENTITIES.poll()) != null) drained.add(pe);
            Map<ResourceKey<Level>, PendingEntities> latest = new LinkedHashMap<>();
            for (PendingEntities p2 : drained) latest.put(p2.dim(), p2); // 同维度只留最新一份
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
                StpConfig.warn("applying entity delta failed", t);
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
        for (int i = 0; i < LIGHT_PUMP_BUDGET; i++) {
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

    // ---- 换场（供 Mixin 调用）：只摘目标维度一条，池内其余保留 ----

    /**
     * 交接门。判定顺序（每条 vanilla 回退路径都作废意图 + 撤销无缝标志）：
     * 无条目 → vanilla；已过期 → 弃条目；无 STP 意图（指令 tp / 其他 mod 传送 /
     * 死亡重生）→ 弃条目；零区块数据 → 弃意图但条目保留（下次 prepare 可复用）。
     * 全过 → 交接：意图一次性消费，宽限窗上膛（只挂成功路径）。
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
            PortalDimRenderContext.closeFor(requestedDimension);
            disposePrepared(p);
            abandonStpIntent();
            return null;
        }
        boolean stpIntent = requestedDimension.equals(stpIntentDim) && now - stpIntentMs < STP_INTENT_WINDOW_MS;
        if (!stpIntent) {
            PortalDimRenderContext.closeFor(requestedDimension);
            disposePrepared(p);
            abandonStpIntent();
            return null;
        }
        // 就绪门槛：零区块数据就交接 = 裸掉白屏（窗口内门附近的块在，crc 就非空）
        if (p.chunkCrc.isEmpty()) {
            StpConfig.warn("prepared level for {} has no chunk data yet; falling back to vanilla loading", p.dimension.identifier());
            PortalDimRenderContext.closeFor(requestedDimension);
            abandonStpIntent();
            return null;
        }
        stpIntentDim = null;
        for (Entity e : p.injectedEntities) {
            try {
                p.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            } catch (Throwable ignored) {
                // 清理路径：实体随交接 level 存活/丢弃，摘除失败无后续影响
            }
        }
        p.injectedEntities.clear();
        POOL.remove(requestedDimension, p);
        PortalDimRenderContext.closeFor(requestedDimension);
        handedOver = p.level;
        handedOverMs = now;
        handoverGraceUntilMs = now + HANDOVER_GRACE_MS;
        // 关键调用点：无缝交接成功（全类唯一必留的成功日志）
        StpConfig.debug("handed over prepared ClientLevel for {} (seamless)", p.dimension.identifier());
        return p.level;
    }

    /** 放弃 STP 交接意图。所有 vanilla 回退路径必调。 */
    private static void abandonStpIntent() {
        stpIntentDim = null;
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
    }

    // ---- 区块应用优先级 + 视中心权威来源（门户锚点，渲染端每帧登记）----

    private static final Map<ResourceKey<Level>, Set<BlockPos>> PRIORITY_ANCHORS = new ConcurrentHashMap<>();

    /**
     * PortalViewManager 每帧调用：整表替换。首锚 = 该维度 cache 的权威中心。
     * 没中心 → 设中心；门挪出当前窗口 → 视中心跟到门上（tick 的 sweepWindows 随后释放老窗口的块）。
     */
    public static void setPriorityAnchors(Map<Identifier, List<BlockPos>> anchorsByDim) {
        PRIORITY_ANCHORS.clear();
        for (Map.Entry<Identifier, List<BlockPos>> e : anchorsByDim.entrySet()) {
            ResourceKey<Level> dim = keyOf(e.getKey());
            PRIORITY_ANCHORS.put(dim, Set.copyOf(e.getValue()));
            if (e.getValue().isEmpty()) continue;
            Prepared p = POOL.get(dim);
            if (p == null) continue;
            BlockPos a = e.getValue().get(0);
            int ax = a.getX() >> 4;
            int az = a.getZ() >> 4;
            if (!p.viewCenterSet) {
                p.centerChunkX = ax;
                p.centerChunkZ = az;
                p.level.getChunkSource().updateViewCenter(ax, az);
                p.viewCenterSet = true;
            } else if (!inWindow(ax, az, p.centerChunkX, p.centerChunkZ, p.keepRadius)) {
                // 门已不在窗口里（RWF 飞远 / TARDIS 换了落点）：中心跟到门上
                p.centerChunkX = ax;
                p.centerChunkZ = az;
                p.level.getChunkSource().updateViewCenter(ax, az);
                p.chunkRevision++;
            }
        }
    }

    /** 排序键：到最近锚点的 chunk 距离平方；未登记维度排最后（组内保 FIFO）。 */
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

    // ---- 全局清理 ----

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

    // ---- 丢包告警 ----

    /** 丢包告警节流：同一维度 {@link #DROP_WARN_INTERVAL_MS} 一条。 */
    private static final Map<ResourceKey<Level>, Long> DROP_WARN_MS = new ConcurrentHashMap<>();

    /** 出窗块告警节流：同一维度 {@link #FAR_WARN_INTERVAL_MS} 一条。服务端沿飞行路径乱灌时靠它定位。 */
    private static final Map<ResourceKey<Level>, Long> FAR_WARN_MS = new ConcurrentHashMap<>();

    /** 入站数据找不到活条目时的告警（静默丢 = 「日志干净」的假清白来源之一）。 */
    private static void warnDrop(String what, Identifier dimId, boolean expired) {
        ResourceKey<Level> dim = keyOf(dimId);
        long now = System.currentTimeMillis();
        Long prev = DROP_WARN_MS.get(dim);
        if (prev != null && now - prev < DROP_WARN_INTERVAL_MS) return;
        DROP_WARN_MS.put(dim, now);
        StpConfig.warn("dropping {} for {} (pool entry {}); door data will go stale",
                what, dimId, expired ? "expired" : "missing");
    }

    private static void warnFarChunk(Prepared p, int x, int z) {
        long now = System.currentTimeMillis();
        Long prev = FAR_WARN_MS.get(p.dimension);
        if (prev != null && now - prev < FAR_WARN_INTERVAL_MS) return;
        FAR_WARN_MS.put(p.dimension, now);
        StpConfig.warn("ignoring out-of-window chunk {}/{} for {} (center {}/{}, window {}); " +
                        "server is streaming far from the door",
                x, z, p.dimension.identifier(), p.centerChunkX, p.centerChunkZ, p.keepRadius);
    }
}