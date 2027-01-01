package doctor_m.tardis.stp;

import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.dimension.TardisDimensions;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * STP 服务端：决定「发什么」。发送节流在 {@link StpChunkPump}，触发时机在
 * {@link StpTrigger}；影世界维持（对每个「玩家 × 对侧维度」组合周期重推
 * prepare/区块/实体快照）在 {@link StpShadowSync}。
 *
 * <p>本类的方法天然按维度键控：requestPreload 一次只服务一台 TARDIS 的对侧
 * 维度，多门并存时 trigger 逐台调用；编码缓存键含维度，同一维度的编码结果
 * 多玩家共享。
 *
 * <p>排队半径分档：两个 request 入口在触发时刻只入队远档
 * （{@code tierRadius(PRELOAD_DISTANCE, 满档)}），玩家走近后的扩圈由
 * {@link StpTrigger} 按真实距离驱动。prepare 包里声明的半径仍是满档——声明
 * （客户端理解为「本会话最终铺到的范围」）与实际到达（档位控制）解耦，见
 * {@link #sendPrepare}。
 */
public final class StpManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/STP");

    private StpManager() {}

    // 区块编码缓存
    // 编码一个区块（方块序列化 + 光照包构造）是 STP 最贵的操作。按 (维度, 坐标)
    // 缓存：多玩家共享一份编码；≤TTL 的陈旧对预载快照可接受。
    private record ChunkCacheKey(ResourceKey<Level> dim, ChunkPos pos) {}
    private record CachedChunk(byte[] data, long atMs) {}
    private static final Map<ChunkCacheKey, CachedChunk> CHUNK_CACHE = new ConcurrentHashMap<>();

    /** TTL 必须大于增量重灌周期 6s（40t×3）：否则每轮重灌必然全量 miss，缓存形同虚设。
     * 取 7s 隔轮命中（命中不续期）；代价是区块改动反映到门后的最坏延迟 ~12s。
     * 30s 全量洪泛必然全量 miss（TTL 7s < 30s），按设计整档重编码。 */
    private static final long CHUNK_CACHE_TTL_MS = 7_000L;

    /** 容量按「多条流并存」留量：世界侧满档 81（半径 4 的 9×9）＋内饰 25，
     * 再叠并发第二条流与多玩家共享条目。分档后常态驻留只有远档 25/流，
     * 触顶 clear() 引发的重编码面进一步缩小——1024 只会更宽裕。 */
    private static final int CHUNK_CACHE_MAX = 1024;

    /** 缓存写入计数：每 64 次写入清一次过期条目，稳态内存不再贴着上限驻留。 */
    private static int cachePutCounter;

    // 实体快照

    /** 实体快照收集半径（格）。与门户烘焙半径 16 对齐；y 全高度收集
     * （调用点只有 x/z，实体 NBT 小，不值得分层裁剪）。
     * 注意：16 格 ⊂ 远档 2 区块（32×32），实体快照永远落在最低档范围内，
     * 不需要随档位门控。 */
    private static final double ENTITY_SNAPSHOT_RADIUS = 16;

    // 进 TARDIS

    /**
     * 玩家在外门附近时调用：登记影世界跟踪 + 发 prepare + 排内饰区块 + 请求实体快照。
     *
     * <p>排队走分档入口 {@link StpChunkPump#expandTo}：触发时刻按
     * {@code tierRadius(PRELOAD_DISTANCE, …)} 落在远档。内饰满档 2 与远档
     * 相等（{@link StpConfig#tierRadius} 三档全塌缩），所以这里实际等价满档；
     * 仍统一经 expandTo 走，保持「排队半径决策只有一个入口」——
     * TARDIS_PRELOAD_RADIUS 日后调大时无需改这里。
     */
    public static void requestPreload(MinecraftServer server, ServerPlayer player, TardisData data) {
        // 防复活守卫：陈旧 TardisData（已注销 TARDIS）直接拒绝——
        // 下面那行 MANAGER.getOrCreate 绕过 TardisManager 注册表，是独立的复活入口
        if (TardisManager.get(server, data.id()) == null) return;

        UUID playerId = player.getUUID();
        if (!StpServerState.addPreloaded(playerId, data.id())) return;

        // 影世界：登记持续同步（周期 prepare/区块/实体重推），使门后内饰活起来。
        // 多门：每台 TARDIS 一条跟踪条目，互不覆盖。
        StpShadowSync.trackTardis(playerId, data.id(), data.interiorPos());

        ResourceKey<Level> key = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(data.id()));
        ServerLevel level = TardisDimensions.MANAGER.getOrCreate(server, key);

        sendPrepare(server, player, interiorSession(data.id()), key, false, StpConfig.TARDIS_PRELOAD_RADIUS);

        if (level != null && data.interiorPos() != null) {
            BlockPos interior = data.interiorPos();
            // 触发时刻远档入队（见方法注释：内饰档位塌缩，等价满档）
            StpChunkPump.expandTo(player, level, interior.getX(), interior.getZ(),
                    StpConfig.tierRadius(StpConfig.PRELOAD_DISTANCE, StpConfig.TARDIS_PRELOAD_RADIUS));
            requestEntitySnapshot(server, level, interior.getX(), interior.getZ(), player);
        }
    }

    public static void releasePreload(MinecraftServer server, ServerPlayer player, TardisData data) {
        StpServerState.removePreloaded(player.getUUID(), data.id());
        StpShadowSync.untrackTardis(player.getUUID(), data.id());
        LAST_WORLD_REQUEST.remove(player.getUUID()); // 释放即重置运动闸门，下次接近按首见处理
        MOTION_PLAYERS.remove(player.getUUID());
        LAST_SNAPSHOT_MS.remove(player.getUUID());
        ResourceKey<Level> dimKey = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(data.id()));
        StpChunkPump.clear(player.getUUID(), dimKey);
        PENDING_SNAPSHOTS.removeIf(p -> p.player == player && p.dim().equals(dimKey));
    }

    public static void notifyEntering(ServerPlayer player, UUID sessionId, ResourceKey<Level> targetDim) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        sendPrepare(server, player, sessionId, targetDim, true, 0);
    }

    // ---- 内饰换代：让客户端池整体作废重建 ----

    /** 内饰代数：每次换内饰 +1，会话 id 随之变化 → 客户端 onPrepare 判不可复用，弃旧建新。 */
    private static final Map<UUID, Integer> INTERIOR_GEN = new ConcurrentHashMap<>();

    /** 内饰维度的会话 id。未换过内饰 = tardisId（兼容旧存档与旧客户端）。 */
    public static UUID interiorSession(UUID tardisId) {
        int gen = INTERIOR_GEN.getOrDefault(tardisId, 0);
        return gen == 0 ? tardisId
                : new UUID(tardisId.getMostSignificantBits(),
                tardisId.getLeastSignificantBits() ^ (gen * 0x9E3779B97F4A7C15L));
    }

    /**
     * 内饰重建完成后调用：作废该维度编码缓存与所有玩家的泵流，换会话 id 重推 prepare
     * （客户端据此弃掉整份旧池数据），并立即全量铺块 + 强制实体快照。
     */
    public static void onInteriorChanged(MinecraftServer server, TardisData data) {
        UUID tardisId = data.id();
        INTERIOR_GEN.merge(tardisId, 1, Integer::sum);
        ResourceKey<Level> dim = ResourceKey.create(
                Registries.DIMENSION, TardisDimensions.dimensionIdFor(tardisId));
        CHUNK_CACHE.keySet().removeIf(k -> k.dim().equals(dim));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!StpServerState.getPreloaded(player.getUUID()).contains(tardisId)) continue;
            StpChunkPump.clear(player.getUUID(), dim);
            if (data.interiorPos() == null) continue;
            StpShadowSync.trackTardis(player.getUUID(), tardisId, data.interiorPos());
            ServerLevel level = server.getLevel(dim);
            if (level == null) continue;
            sendPrepare(server, player, interiorSession(tardisId), dim, false, StpConfig.TARDIS_PRELOAD_RADIUS);
            StpChunkPump.enqueueRadius(player, level, data.interiorPos().getX(), data.interiorPos().getZ(),
                    StpConfig.TARDIS_PRELOAD_RADIUS);
            requestEntitySnapshot(server, level, data.interiorPos().getX(), data.interiorPos().getZ(), player, true);
        }
    }

    /** 穿门瞬间的内饰 prepare：会话 id 必须与池条目一致，否则客户端会弃池重建（黑屏回退）。 */
    public static void notifyEnteringInterior(ServerPlayer player, TardisData data) {
        notifyEntering(player, interiorSession(data.id()),
                ResourceKey.create(Registries.DIMENSION, TardisDimensions.dimensionIdFor(data.id())));
    }

    // 实体快照泵：END_SERVER_TICK

    /** 快照时钟：每 server tick +1，dueTick 的基准。 */
    private static int snapshotClock = 0;

    /**
     * 待发实体快照泵。两条阶段：
     * <ul>
     * <li><b>暖机</b>（dueTick &lt; 0）：分批同步 getChunk 把实体所在区块提前
     * 拉活，避免快照收集时一次性同步加载。暖机受<b>全服</b>预算
     * {@link PendingSnapshot#WARMUP_TOTAL_PER_TICK} 约束。</li>
     * <li><b>快照</b>（dueTick ≥ 0）：到期后收集发送。</li>
     * </ul>
     */
    static void endServerTick(MinecraftServer server) {
        snapshotClock++;
        if (PENDING_SNAPSHOTS.isEmpty()) return;

        // 暖机预算是「全服每 tick」不是「每条每 tick」：多门同时触发时
        // 叠成 N×4 次同步 getChunk/tick——首接近最强尖峰源。
        int warmupBudget = PendingSnapshot.WARMUP_TOTAL_PER_TICK;
        for (Iterator<PendingSnapshot> it = PENDING_SNAPSHOTS.iterator(); it.hasNext(); ) {
            PendingSnapshot p = it.next();

            // 断线（或重连换实例）直接丢弃，不发死人包
            if (server.getPlayerList().getPlayer(p.player.getUUID()) != p.player) {
                it.remove();
                continue;
            }

            // 阶段一：暖机（预算闸只管这里）
            if (p.dueTick < 0) {
                if (warmupBudget <= 0) continue;
                int n = Math.min(warmupBudget, PendingSnapshot.WARMUP_PER_TICK);
                try {
                    if (p.advance(n)) {
                        p.dueTick = snapshotClock + 2; // 铺完 +2 tick 再收集
                    }
                    warmupBudget -= n;
                } catch (Throwable t) {
                    StpConfig.warn("snapshot chunk warmup failed: {}", t.toString());
                    it.remove();
                }
                continue;
            }

            // 阶段二：到期收集
            if (p.dueTick > snapshotClock) continue;
            it.remove();
            try {
                sendEntitySnapshot(p.player, p.level, p.centerX, p.centerZ);
            } catch (Throwable t) {
                StpConfig.warn("delayed entity snapshot failed: {}", t.toString());
            }
        }
    }

    // 出 TARDIS

    // ---- 主世界预载的运动闸门 ----

    /** 巡航中补流节流：上次换心 2s 内又换心 = 在飞，只补小圈。 */
    private static final long MOTION_RESEND_MS = 2_000L;

    /**
     * 巡航中补流半径（区块）。保持 1（3×3）：飞行中中心每 5 tick 换一次，
     * 泵每 tick 只发 4 块/流，3×3 约 2~3 tick 铺满刚好跟上换心节奏；
     * 调大在高航速下永远铺不满，门后反而更空。想加宽门景先提
     * {@link StpConfig#CHUNK_SEND_PER_TICK}，再动这里。
     */
    private static final int MOTION_RADIUS = 1;

    /** 上次主世界预载请求：RWF 巡航时 exteriorPos 每 tick 都变，用它识别「在飞」。 */
    private record WorldRequest(ResourceKey<Level> dim, int x, int z, long atMs) {}

    /** atMs = 该玩家该维度「中心上次变化」的时刻（停稳判定靠它，不是上次调用时刻）。 */
    private static final Map<UUID, WorldRequest> LAST_WORLD_REQUEST = new ConcurrentHashMap<>();

    /** 正在飞行中的玩家：delta 流据此跳过实体扫描（同步 getChunk 是加载源）。 */
    private static final Set<UUID> MOTION_PLAYERS = ConcurrentHashMap.newKeySet();

    public static boolean isInMotion(UUID playerId) {
        // 未跟踪 = 已离场/断线，陈旧标记自愈
        return MOTION_PLAYERS.contains(playerId) && StpShadowSync.isTracked(playerId);
    }

    /**
     * 玩家在 TARDIS 里靠近内门时调用：预载主世界落点周围区块 + 实体快照。
     *
     * <p>运动闸门：RWF 巡航时 {@code centerX/centerZ} 每 tick 都变，追着灌 = 沿航迹
     * 烧 encode + 客户端池吃内存。在飞（上次换心在 {@link #MOTION_RESEND_MS} 内且中心又变了）：
     * 作废围着旧中心的待编码队列，只补 {@link #MOTION_RADIUS} 小圈，不发 prepare/实体快照
     * （ShadowSync 周期重推已够保活；飞行中的快照 = 暖机同步加载烧主线程）。
     * 停稳/新落点才走满档流程。{@link StpTrigger} 无需改——巡航中它的重复调用在这里变得很便宜。
     */
    public static void requestPreloadWorld(MinecraftServer server, ServerPlayer player, ResourceKey<Level> worldDim, int centerX, int centerZ) {
        // 需求集合 − 玩家所在维度：自己脚下的维度永远不进池
        if (worldDim.equals(player.level().dimension())) return;

        UUID playerId = player.getUUID();
        long now = System.currentTimeMillis();
        WorldRequest prev = LAST_WORLD_REQUEST.get(playerId);
        boolean moved = prev == null || !prev.dim().equals(worldDim) || prev.x() != centerX || prev.z() != centerZ;
        boolean inFlight = prev != null && prev.dim().equals(worldDim) && moved && now - prev.atMs() < MOTION_RESEND_MS;

        // 锚点跟踪永远更新：影世界/增量/票据都以它为中心
        StpShadowSync.trackWorld(playerId, worldDim, centerX, centerZ);
        LAST_WORLD_REQUEST.put(playerId, new WorldRequest(worldDim, centerX, centerZ, moved ? now : prev.atMs()));

        if (inFlight) {
            MOTION_PLAYERS.add(playerId);
            ServerLevel level = server.getLevel(worldDim);
            if (level == null) return;
            // 作废围着旧中心的待编码队列，只补小圈
            StpChunkPump.clear(playerId, worldDim);
            StpChunkPump.expandTo(player, level, centerX, centerZ, MOTION_RADIUS);
            return;
        }

        MOTION_PLAYERS.remove(playerId);
        // 停稳或新落点：满档流程（expandTo 幂等；快照有节流）
        sendPrepare(server, player, playerId, worldDim, false, StpConfig.WORLD_PRELOAD_RADIUS);
        ServerLevel level = server.getLevel(worldDim);
        if (level == null) return;
        StpChunkPump.expandTo(player, level, centerX, centerZ,
                StpConfig.tierRadius(StpConfig.PRELOAD_DISTANCE, StpConfig.WORLD_PRELOAD_RADIUS));
        requestEntitySnapshot(server, level, centerX, centerZ, player);
    }

    public static void notifyEnteringWorld(ServerPlayer player, ResourceKey<Level> worldDim) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        sendPrepare(server, player, player.getUUID(), worldDim, true, 0);
    }

    // 通用发送

    /**
     * 四个入口共用的 prepare 发送点（StpShadowSync 影世界周期重推共用）。
     * dayTime 取目标维度的 tick 快照；rainStrength 取 getRainLevel(1.0F) 原值
     * （自带 ~30s 淡入淡出，prepare 周期重发 = 天气免费搭车）。
     *
     * <p>{@code preloadRadiusChunks} 是<b>声明半径</b>，不是发送承诺：初次
     * prepare 传满档（客户端据此知道本会话最终铺到的范围），周期重推与
     * notifyEntering 传 0（不带半径语义）。服务端实际发送量由泵的档位决定，
     * 与本参数无关——分档扩圈因此不需要动这个包的字段。
     */
    static void sendPrepare(MinecraftServer server, ServerPlayer player, UUID sessionId, ResourceKey<Level> targetDim, boolean enterNow, int preloadRadiusChunks) {
        // 需求集合 − 玩家所在维度：预载流永远不朝玩家自己脚下的维度发
        if (!enterNow && targetDim.equals(player.level().dimension())) return;

        UUID tardisId = TardisManager.tardisIdFromDimension(targetDim);
        if (tardisId != null && TardisManager.get(server, tardisId) == null) {
            return; // 已注销：不为死引用重建/推流
        }

        ServerLevel target = server.getLevel(targetDim);
        if (target == null) {
            target = TardisDimensions.MANAGER.getOrCreate(server, targetDim);
            if (target == null) return;
        }

        ResourceKey<DimensionType> dimTypeKey = target.dimensionTypeRegistration().unwrapKey().orElse(null);
        if (dimTypeKey == null) return;

        ServerPlayNetworking.send(player, new StpPackets.StpPrepareS2C(
                sessionId,
                targetDim.identifier(),
                dimTypeKey.identifier(),
                BiomeManager.obfuscateSeed(target.getSeed()),
                target.getSeaLevel(),
                enterNow,
                preloadRadiusChunks,
                target.getOverworldClockTime(),
                target.getRainLevel(1.0F)
        ));
    }

    /**
     * 收集门周围 {@link #ENTITY_SNAPSHOT_RADIUS} 格内的实体，NBT 快照发送。
     *
     * <p>覆盖区块的强制加载已前移到 {@link PendingSnapshot#advance}（每 tick 限量
     * 推进）。本方法内保留的同范围 getChunk 是保险：此时区块已被游标铺全，
     * 都是 µs 级查表；万一有漏（异常路径），宁慢勿空。
     *
     * <p>排除：玩家观察者本身、spectator、死者、乘客（骑乘关系由所骑根实体
     * 完整保存）。空列表也发：客户端据此清空旧实体。必须在 sendPrepare 之后
     * 调用（客户端先建好 prepared level 再收实体，同 channel 顺序送达）。
     */
    private static void sendEntitySnapshot(ServerPlayer player, ServerLevel level, int centerX, int centerZ) {
        if (level.dimension().equals(player.level().dimension())) return;

        double r = ENTITY_SNAPSHOT_RADIUS;
        int minCX = (centerX - (int) r) >> 4;
        int maxCX = (centerX + (int) r) >> 4;
        int minCZ = (centerZ - (int) r) >> 4;
        int maxCZ = (centerZ + (int) r) >> 4;
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                level.getChunk(cx, cz);
            }
        }

        AABB box = new AABB(centerX - r, level.getMinY(), centerZ - r, centerX + r, level.getMaxY(), centerZ + r);
        List<Entity> collected = new ArrayList<>();
        for (Entity e : level.getEntities((Entity) null, box)) {
            if (e.isSpectator() || !e.isAlive() || e.isPassenger()) continue;
            collected.add(e);
        }

        byte[] data;
        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(LOGGER)) {
            TagValueOutput out = TagValueOutput.createWithContext(reporter, level.registryAccess());
            var list = out.childrenList("Entities");
            var players = out.childrenList("Players");
            for (Entity e : collected) {
                if (e instanceof ServerPlayer sp) {
                    var child = players.addChild();
                    if (sp.save(child)) {
                        child.putLong("DM_UUID_MOST", sp.getUUID().getMostSignificantBits());
                        child.putLong("DM_UUID_LEAST", sp.getUUID().getLeastSignificantBits());
                    } else {
                        players.discardLast();
                    }
                } else if (!e.save(list.addChild())) {
                    list.discardLast(); // save 拒绝（移除中等），vanilla Passengers 同款处理
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            NbtIo.writeCompressed(out.buildResult(), bos);
            data = bos.toByteArray();
        } catch (Throwable t) {
            StpConfig.warn("entity snapshot encode failed for {}: {}",
                    StpConfig.name(level.dimension().identifier()), t.toString());
            return;
        }

        ServerPlayNetworking.send(player, new StpPackets.StpEntitiesS2C(
                level.dimension().identifier(), data));
        StpConfig.debug("entity snapshot: {} entities, {} bytes → {}",
                collected.size(), data.length, StpConfig.name(level.dimension().identifier()));
    }

    public static void sendChunk(MinecraftServer server, ServerPlayer player, ServerLevel level, ChunkPos pos) {
        if (level.dimension().equals(player.level().dimension())) return; // 交接后该维度归 vanilla 流

        byte[] data = encodeChunk(server, level, pos);
        if (data == null) return;
        ServerPlayNetworking.send(player, new StpPackets.StpChunkS2C(
                level.dimension().identifier(), pos.x(), pos.z(), data));
    }

    // 延迟实体快照（反竞态 + 预热游标）

    /**
     * 待发送的延迟快照。自维护队列、到期点选在 END_SERVER_TICK：它晚于当 tick
     * 的 level.tick，实体管理器的装载队列必然已推进完毕。
     *
     * <p>区块预热游标化：请求点不一次性强载 9 个区块（3×3，单拍尖峰），每 tick
     * 经 {@link #advance} 推进至多 {@link #WARMUP_PER_TICK} 个，铺完后 +2 tick
     * 再收集——客户端本来就按「区块排空」门控快照应用，晚几 tick 收集零损失。
     */
    private static final class PendingSnapshot {

        /** 每 tick 至多强载的区块数，与 {@link StpConfig#CHUNK_SEND_PER_TICK} 对齐。 */
        static final int WARMUP_PER_TICK = 4;

        /** 全服每 tick 暖机总预算（跨全部待发快照分摊）。单条上限仍为
         * WARMUP_PER_TICK；总闸防多门并发把同步 getChunk 堆成单拍尖峰。
         * 单门时 min(8, 4) = 4。 */
        static final int WARMUP_TOTAL_PER_TICK = 8;

        final ServerPlayer player;
        final ServerLevel level;
        final int centerX, centerZ;
        final int minCX, maxCX, minCZ, maxCZ;
        int cx, cz;
        /** -1 = 还在铺区块；≥0 = 铺完后 +2 tick 的收集到期点。 */
        int dueTick = -1;

        PendingSnapshot(ServerPlayer player, ServerLevel level, int centerX, int centerZ) {
            this.player = player;
            this.level = level;
            this.centerX = centerX;
            this.centerZ = centerZ;
            double r = ENTITY_SNAPSHOT_RADIUS;
            this.minCX = (centerX - (int) r) >> 4;
            this.maxCX = (centerX + (int) r) >> 4;
            this.minCZ = (centerZ - (int) r) >> 4;
            this.maxCZ = (centerZ + (int) r) >> 4;
            this.cx = minCX;
            this.cz = minCZ;
        }

        ResourceKey<Level> dim() {
            return level.dimension();
        }

        /** 推进游标并强制加载，每 tick 至多 maxLoads 个；true = 范围铺完。
         * 已加载区块的 getChunk 是 µs 级查表，计入预算只是多花几 tick，无损。 */
        boolean advance(int maxLoads) {
            for (int n = 0; n < maxLoads; n++) {
                level.getChunk(cx, cz);
                if (++cx > maxCX) {
                    cx = minCX;
                    if (++cz > maxCZ) return true;
                }
            }
            return false;
        }
    }

    private static final List<PendingSnapshot> PENDING_SNAPSHOTS = new ArrayList<>();

    static {
        StpShadowSync.register(); // 影世界维持器：与本回调共用 END_SERVER_TICK 时机
        StpDeltaStream.register(); // 实体增量流（10Hz 位置/姿态）：同线程注册
        ServerTickEvents.END_SERVER_TICK.register(StpManager::endServerTick);
    }

    /** 实体快照最小间隔（每「玩家 × 维度」）。 */
    private static final long SNAPSHOT_MIN_INTERVAL_MS = 5_000L;
    private static final Map<UUID, Map<ResourceKey<Level>, Long>> LAST_SNAPSHOT_MS = new ConcurrentHashMap<>();

    /**
     * 收集入口：登记延迟快照，区块预热由 tick 回调限量推进。
     *
     * <p>实体数据与区块分开存盘，getChunk 只同步加载方块部分，区块内实体走
     * 实体管理器的异步装载队列、由它的 tick 推进——同 tick 立即查询会在
     * 队列排空前命中空索引（「方块总在、坐垫概率性消失」的根因）。延迟让
     * 队列排空后再收集。
     *
     * <p>去重 = 每「玩家 × 维度」至多一份待发快照 + 5s 最小间隔：新锚点直接顶替
     * 旧快照（原键含坐标，飞行换锚时每次新坐标都是「新快照」，去重形同虚设）；
     * 10s 周期重推不受节流影响。
     */
    static void requestEntitySnapshot(MinecraftServer server, ServerLevel level, int centerX, int centerZ, ServerPlayer player) {
        requestEntitySnapshot(server, level, centerX, centerZ, player, false);
    }

    /** force=true 绕过 5s 节流（换代重建后立即要一份新快照）。 */
    static void requestEntitySnapshot(MinecraftServer server, ServerLevel level, int centerX, int centerZ,
                                      ServerPlayer player, boolean force) {
        UUID playerId = player.getUUID();
        long now = System.currentTimeMillis();
        Map<ResourceKey<Level>, Long> perDim = LAST_SNAPSHOT_MS.computeIfAbsent(playerId, k -> new ConcurrentHashMap<>());
        Long last = perDim.get(level.dimension());
        if (!force && last != null && now - last < SNAPSHOT_MIN_INTERVAL_MS) return;

        // 同维度旧快照作废：新锚点的才有意义
        PENDING_SNAPSHOTS.removeIf(p -> p.player == player && p.dim().equals(level.dimension()));
        perDim.put(level.dimension(), now);
        PENDING_SNAPSHOTS.add(new PendingSnapshot(player, level, centerX, centerZ));
    }

    /** 增量重灌作废脏块缓存（见 StpChunkPump.enqueueDirty）：缓存字节早于
     * 区块变更，不清就会把陈旧字节发到客户端、被 CRC 原样丢弃。 */
    public static void invalidateChunkCache(ResourceKey<Level> dim, int x, int z) {
        CHUNK_CACHE.remove(new ChunkCacheKey(dim, new ChunkPos(x, z)));
    }

    /**
     * 序列化单个区块为字节数组（原版 ClientboundLevelChunkWithLightPacket），
     * 带 TTL 编码缓存。失败/未加载返回 null，调用方跳过该区块。
     *
     * <p>零同步加载纪律：本方法在主线程每 tick 被泵调用，同步 getChunk 会
     * 锁死主线程、把 vanilla 异步区块加载的收尾全部挤到后面。未加载直接
     * 跳过——泵侧已先 getChunkNow 探测，这里是双保险（C2S 请求路径同走）。
     */
    public static byte[] encodeChunk(MinecraftServer server, ServerLevel level, ChunkPos pos) {
        long now = System.currentTimeMillis();
        ChunkCacheKey key = new ChunkCacheKey(level.dimension(), pos);
        CachedChunk cached = CHUNK_CACHE.get(key);
        if (cached != null && now - cached.atMs <= CHUNK_CACHE_TTL_MS) {
            return cached.data;
        }

        try {
            LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x(), pos.z());
            if (chunk == null) return null; // 未加载：等暖机票据拉起，下轮再发

            ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null);
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), server.registryAccess());
            byte[] data;
            try {
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buf, pkt);
                data = ByteBufUtil.getBytes(buf);
            } finally {
                buf.release();
            }

            if (CHUNK_CACHE.size() >= CHUNK_CACHE_MAX) {
                CHUNK_CACHE.values().removeIf(c -> now - c.atMs > CHUNK_CACHE_TTL_MS);
                if (CHUNK_CACHE.size() >= CHUNK_CACHE_MAX) CHUNK_CACHE.clear();
            }
            CHUNK_CACHE.put(key, new CachedChunk(data, now));
            if ((++cachePutCounter & 63) == 0) { // 每 64 次写入清一次过期，稳态不贴上限
                CHUNK_CACHE.values().removeIf(c -> now - c.atMs > CHUNK_CACHE_TTL_MS);
            }
            return data;
        } catch (Throwable t) {
            StpConfig.warn("encodeChunk {}/{} failed: {}", pos.x(), pos.z(), t.toString());
            return null;
        }
    }
}