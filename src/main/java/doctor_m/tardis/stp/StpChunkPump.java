package doctor_m.tardis.stp;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 区块预发送的滴灌泵（多流版）。
 *
 * <p>队列键为 (玩家, 维度)：一个玩家可以同时有多条流在铺（站在两扇门之间）。
 * 预算三层：每流 {@link StpConfig#CHUNK_SEND_PER_TICK}、每玩家
 * {@link StpConfig#PLAYER_SEND_BUDGET_PER_TICK}（= 客户端应用上限，「到达 ≤ 应用」
 * 的结构保证；预算内流间轮转保公平）、全局 {@link StpConfig#GLOBAL_SEND_BUDGET_PER_TICK}
 * 防多人爆带宽。
 *
 * <h2>分档扩圈</h2>
 * 每条流的排队范围以「档位」记录（{@link #tierOf}）：触发时远档，
 * 玩家走近由 {@link StpTrigger} 调 {@link #expandTo} 逐级扩圈，MARKED
 * 去重保证只补新环。{@link #enqueueRadius} 会把排队半径自动入档（取 max），
 * 因此即使有调用方绕过 expandTo 直接排队，档位记录也不会低于实际排队范围。
 * 档位<b>只增不减</b>——缩圈引发票据/卸载 churn，收益小风险大；
 * 流结束（clear / 断线 / 维度互斥）时档位一并清掉。
 *
 * <h2>遍历纪律</h2>
 * tick 对 QUEUES 只做快照遍历，结构性修改（排空移除、离线清扫、维度互斥摘流）
 * 一律落在快照副本或迭代结束之后——HashMap 迭代中 remove 会 CME。
 *
 * <h2>零同步加载纪律</h2>
 * 泵在主线程每 tick 运行：发送前用 getChunkNow 探测，未加载区块转队尾等
 * 暖机票据异步拉起，<b>绝不在此同步 getChunk</b>——同步加载会锁死主线程，
 * 把 vanilla 的异步区块加载收尾全部挤到后面（客户端收不到原版区块的根因之一）。
 * 区块常驻由 {@link StpDeltaStream} 的暖机票据负责（票据半径跟随档位）。
 *
 * <h2>维度互斥</h2>
 * 影子流只对「对侧」成立。玩家进入某维度（走门/指令 tp）后该维度流当场摘除：
 * 继续泵 = 同步加载砸 vanilla 正在加载的同一批区块 + 客户端已弃条目的无效流量。
 */
public final class StpChunkPump {
    private StpChunkPump() {}

    private record StreamKey(UUID player, ResourceKey<Level> dim) {}

    private static final Map<StreamKey, Deque<ChunkPos>> QUEUES = new HashMap<>();
    private static final Map<StreamKey, Set<Long>> MARKED = new HashMap<>();

    /** 每条流上次增量清扫的时刻（ms）。enqueueDirty 只排此后变过的区块；
     * markSwept 在全量重灌后重置。生命周期跟流一致：clear/断线/维度互斥时移除。 */
    private static final Map<StreamKey, Long> LAST_SWEEP = new ConcurrentHashMap<>();

    /** 流 → 当前档位半径（只增不减，见类头）。与 LAST_SWEEP 同生命周期：
     * 排空不摘（流还活着），clear/断线/维度互斥时摘。 */
    private static final Map<StreamKey, Integer> TIER = new HashMap<>();

    /** 每玩家流轮转针（每 tick +1）：固定序下队尾流会被前排吃满预算饿死，
     * 轮转把预算均摊给全部流。 */
    private static final Map<UUID, Integer> PLAYER_ROTATION = new ConcurrentHashMap<>();

    /** 该流当前档位半径；{@code -1} 表示该流从未排队（未分档），
     * 票据侧（StpDeltaStream）对这种流按满半径兜底。 */
    public static int tierOf(UUID playerId, ResourceKey<Level> dim) {
        Integer t = TIER.get(new StreamKey(playerId, dim));
        return t == null ? -1 : t;
    }

    /**
     * 分档扩圈：把该流的排队范围扩到 targetRadius（只补新环，MARKED 去重）。
     * 幂等：目标不高于当前档位时直接返回 false，什么也不做。
     *
     * @return 是否实际扩了。false 表示档位未变——调用方据此跳过后续动作，
     *   站着不动的玩家因此零 churn
     */
    public static boolean expandTo(ServerPlayer player, ServerLevel level,
                                   int centerX, int centerZ, int targetRadius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        if (targetRadius <= TIER.getOrDefault(key, -1)) return false;
        enqueueRadius(player, level, centerX, centerZ, targetRadius); // 内部自动入档
        return true;
    }

    /** 排一个半径内的区块进该玩家的该维度流（不立即发送）。
     * 从内圈到外圈依次排队；已排过的跳过，反复走动不膨胀队列。
     * 排队半径自动入档（取 max）：档位记录永远不会低于实际排队范围。 */
    public static void enqueueRadius(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int radius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        TIER.merge(key, radius, Math::max);
        Deque<ChunkPos> queue = QUEUES.computeIfAbsent(key, k -> new ArrayDeque<>());
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    ChunkPos pos = new ChunkPos(cx + dx, cz + dz);
                    if (mark(key, pos)) {
                        queue.addLast(pos);
                    }
                }
            }
        }
    }

    /** 清空某玩家单条流（离开该维度对应门的触发半径时）。
     * <b>连带清掉档位记录</b>——全量重灌路径必须先取档位再 clear
     * （见 {@code StpShadowSync.syncEntry}）。 */
    public static void clear(UUID playerId, ResourceKey<Level> dim) {
        StreamKey key = new StreamKey(playerId, dim);
        QUEUES.remove(key);
        MARKED.remove(key);
        LAST_SWEEP.remove(key);
        TIER.remove(key);
    }

    /** 清空某玩家全部流（断线）。 */
    public static void clear(UUID playerId) {
        QUEUES.keySet().removeIf(k -> k.player().equals(playerId));
        MARKED.keySet().removeIf(k -> k.player().equals(playerId));
        LAST_SWEEP.keySet().removeIf(k -> k.player().equals(playerId));
        TIER.keySet().removeIf(k -> k.player().equals(playerId));
        PLAYER_ROTATION.remove(playerId);
    }

    /** 该玩家该维度流还剩多少区块（增量流冷加载门控用）。 */
    public static int pending(UUID playerId, ResourceKey<Level> dim) {
        Deque<ChunkPos> q = QUEUES.get(new StreamKey(playerId, dim));
        return q == null ? 0 : q.size();
    }

    /** 每 tick 发送：每流独立预算 + 每玩家总闸 + 全局总闸。 */
    public static void tick(MinecraftServer server) {
        if (QUEUES.isEmpty()) return;
        // 离线玩家清扫：他们的流没人消费，会永久占位并卡住 pending() 门控
        QUEUES.keySet().removeIf(k -> {
            if (server.getPlayerList().getPlayer(k.player()) == null) {
                MARKED.remove(k);
                LAST_SWEEP.remove(k);
                TIER.remove(k);
                PLAYER_ROTATION.remove(k.player());
                return true;
            }
            return false;
        });
        if (QUEUES.isEmpty()) return;
        int globalBudget = StpConfig.GLOBAL_SEND_BUDGET_PER_TICK;
        List<Map.Entry<StreamKey, Deque<ChunkPos>>> snapshot = new ArrayList<>(QUEUES.entrySet());
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            // 该玩家的全部流（从快照挑出）
            List<Map.Entry<StreamKey, Deque<ChunkPos>>> mine = null;
            for (Map.Entry<StreamKey, Deque<ChunkPos>> e : snapshot) {
                if (!e.getKey().player().equals(id)) continue;
                if (mine == null) mine = new ArrayList<>(4);
                mine.add(e);
            }
            if (mine == null) {
                PLAYER_ROTATION.remove(id);
                continue;
            }
            // ===== 维度互斥：玩家已进入该维度 → 当场摘流（见类头）=====
            ResourceKey<Level> playerDim = player.level().dimension();
            mine.removeIf(e -> {
                if (!e.getKey().dim().equals(playerDim)) return false;
                QUEUES.remove(e.getKey());
                MARKED.remove(e.getKey());
                LAST_SWEEP.remove(e.getKey());
                TIER.remove(e.getKey());
                StpConfig.debug("chunk pump: player in {}, stream cleared", StpConfig.name(playerDim.identifier()));
                return true;
            });
            if (mine.isEmpty()) {
                PLAYER_ROTATION.remove(id);
                continue;
            }
            // 预算内流间轮转（起扫位每 tick +1）
            int rotation = PLAYER_ROTATION.merge(id, 1, Integer::sum);
            int playerBudget = StpConfig.PLAYER_SEND_BUDGET_PER_TICK;
            List<StreamKey> drained = null;
            int streamCount = mine.size();
            for (int i = 0; i < streamCount; i++) {
                Map.Entry<StreamKey, Deque<ChunkPos>> e = mine.get(Math.floorMod(rotation + i, streamCount));
                Deque<ChunkPos> queue = e.getValue();
                if (queue.isEmpty()) {
                    if (drained == null) drained = new ArrayList<>(2);
                    drained.add(e.getKey());
                    continue;
                }
                if (playerBudget <= 0 || globalBudget <= 0) continue;
                ServerLevel level = server.getLevel(e.getKey().dim());
                if (level == null) continue;
                int budget = Math.min(StpConfig.CHUNK_SEND_PER_TICK, playerBudget);
                int sent = 0;
                int tries = queue.size();
                // 未加载块转队尾，至多绕一整圈防死循环
                while (sent < budget && globalBudget > 0 && tries-- > 0 && !queue.isEmpty()) {
                    ChunkPos pos = queue.peekFirst();
                    if (level.getChunkSource().getChunkNow(pos.x(), pos.z()) == null) {
                        // 未加载：转队尾，等暖机票据异步拉起（零同步加载纪律）
                        queue.addLast(queue.pollFirst());
                        continue;
                    }
                    queue.pollFirst();
                    byte[] payload = StpManager.encodeChunk(server, level, pos);
                    if (payload != null) {
                        ServerPlayNetworking.send(player, new StpPackets.StpChunkS2C(
                                level.dimension().identifier(), pos.x(), pos.z(), payload));
                    }
                    sent++;
                    globalBudget--;
                }
                playerBudget -= sent;
                if (queue.isEmpty()) {
                    if (drained == null) drained = new ArrayList<>(2);
                    drained.add(e.getKey());
                }
            }
            if (drained != null) {
                for (StreamKey key : drained) {
                    QUEUES.remove(key);
                    MARKED.remove(key);
                    // LAST_SWEEP 与 TIER 都不随排空摘：前者是增量清扫的时间基准，
                    // 后者是流仍然活着的档位——排空后 enqueueDirty / 重灌还要靠它们。
                    // 只在 clear()/断线摘。
                    StpConfig.debug("chunk pump drained {} / {}", player.getGameProfile().name(), key.dim().identifier());
                }
            }
            if (globalBudget <= 0) break; // 总闸关死：剩余玩家留下 tick
        }
    }

    /**
     * 增量重灌：只排「上次清扫后变过」的区块（LevelChunkMixin 打的时间戳）。
     * 稳态网络从整档全量 → 实际变更数（TARDIS 日常 ≈ 0~9 块/轮）。
     *
     * <p>顺带作废脏块的编码缓存：缓存字节必然早于本次变更，不失效就会把
     * 陈旧字节发到客户端、被 CRC 原样丢弃。作废放在 mark() 判断【之前】：
     * 已在队列里的块同样需要新鲜的编码。
     *
     * <p>用 getChunkNow（不强载）：未加载区块跳过——它的客户端数据仍是
     * 离开时的正确快照；真被改过也会被 30s 全量兜底补上。
     *
     * @param radius 扫描半径，应传当前档位（{@link #tierOf}）——
     *   档位外的区块既没加载也没被跟踪，扫了纯浪费
     */
    public static void enqueueDirty(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int radius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        long since = LAST_SWEEP.getOrDefault(key, 0L);
        long now = System.currentTimeMillis();
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        Deque<ChunkPos> queue = QUEUES.computeIfAbsent(key, k -> new ArrayDeque<>());
        int dirty = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = cx + dx;
                int z = cz + dz;
                if (level.getChunkSource().getChunkNow(x, z) instanceof StpDirtyTracked t && t.stp$lastModifiedMs() > since) {
                    StpManager.invalidateChunkCache(level.dimension(), x, z);
                    if (mark(key, new ChunkPos(x, z))) {
                        queue.addLast(new ChunkPos(x, z));
                        dirty++;
                    }
                }
            }
        }
        LAST_SWEEP.put(key, now);
        if (dirty > 0) {
            StpConfig.debug("incremental flood: {} dirty chunks → {}", dirty, StpConfig.name(level.dimension().identifier()));
        }
    }

    /** 全量重灌（clear + enqueueRadius）之后调用：流内一切区块皆新鲜，
     * 增量清扫的 since 从现在起算。 */
    public static void markSwept(UUID playerId, ResourceKey<Level> dim) {
        LAST_SWEEP.put(new StreamKey(playerId, dim), System.currentTimeMillis());
    }

    /** 该维度是否仍有活跃流（有人跟踪）。LevelChunkMixin 的邻块标脏闸门：
     * 世界生成期 setBlockState 每块数万次调用，非跟踪维度必须零开销跳过。 */
    public static boolean hasStreamFor(ResourceKey<Level> dim) {
        for (StreamKey k : QUEUES.keySet()) {
            if (k.dim().equals(dim)) return true;
        }
        return false;
    }

    /** 玩家断线清理。 */
    public static void onPlayerDisconnect(UUID playerId) {
        clear(playerId);
    }

    private static boolean mark(StreamKey key, ChunkPos pos) {
        return MARKED.computeIfAbsent(key, k -> new HashSet<>()).add(pos.pack());
    }
}