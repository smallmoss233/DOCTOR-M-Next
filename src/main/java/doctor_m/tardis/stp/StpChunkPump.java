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
 * 区块预发送的滴灌泵（多流版）。队列键为 (玩家, 维度)。
 * 预算三层：每流 {@link StpConfig#CHUNK_SEND_PER_TICK}、每玩家
 * {@link StpConfig#PLAYER_SEND_BUDGET_PER_TICK}（= 客户端应用上限，「到达 ≤ 应用」
 * 的结构保证）、全局 {@link StpConfig#GLOBAL_SEND_BUDGET_PER_TICK}。
 *
 * <p>分档扩圈：流范围以档位记录（{@link #tierOf}），玩家走近由 StpTrigger 调
 * {@link #expandTo} 逐级扩，MARKED 去重只补新环。档位只增不减——缩圈引发
 * 票据/卸载 churn，收益小风险大；流结束时一并清掉。
 *
 * <p>遍历纪律：tick 对 QUEUES 只做快照遍历，结构性修改一律落在快照建好之后
 * （HashMap 迭代中 remove 会 CME）。
 *
 * <p>零同步加载纪律：发送前用 getChunkNow 探测，未加载区块转队尾等暖机票据
 * 异步拉起，绝不在此同步 getChunk——那会锁死主线程，把 vanilla 异步区块加载
 * 收尾全部挤到后面。区块常驻由 StpDeltaStream 的暖机票据负责。
 *
 * <p>维度互斥：影子流只对「对侧」成立。玩家进入某维度后该维度流当场摘除
 * （继续泵 = 同步加载砸 vanilla 正在加载的同一批区块 + 无效流量）。
 */
public final class StpChunkPump {

    private StpChunkPump() {}

    private record StreamKey(UUID player, ResourceKey<Level> dim) {}

    private static final Map<StreamKey, Deque<ChunkPos>> QUEUES = new HashMap<>();
    private static final Map<StreamKey, Set<Long>> MARKED = new HashMap<>();
    /** 每条流上次增量清扫时刻（ms）。enqueueDirty 只排此后变过的区块。 */
    private static final Map<StreamKey, Long> LAST_SWEEP = new ConcurrentHashMap<>();
    /** 流 → 当前档位半径（只增不减）。排空不摘，clear/断线/维度互斥时摘。 */
    private static final Map<StreamKey, Integer> TIER = new HashMap<>();
    /** 每玩家流轮转针：固定序下队尾流会被前排吃满预算饿死。 */
    private static final Map<UUID, Integer> PLAYER_ROTATION = new ConcurrentHashMap<>();
    /**
     * 有活跃流的维度索引，供 {@link #hasStreamFor} O(1) 查询。
     * LevelChunkMixin 的邻块标脏闸门在世界生成热路径上（setBlockState 每块数万次），
     * 非跟踪维度必须零开销跳过；且该查询可能来自非主线程——不能遍历 HashMap。
     * 写入只发生在主线程的流增删点。
     */
    private static final Set<ResourceKey<Level>> ACTIVE_DIMS = ConcurrentHashMap.newKeySet();

    /** 该流当前档位半径；-1 = 从未排队，票据侧按满半径兜底。 */
    public static int tierOf(UUID playerId, ResourceKey<Level> dim) {
        Integer t = TIER.get(new StreamKey(playerId, dim));
        return t == null ? -1 : t;
    }

    /** 分档扩圈。幂等：目标不高于当前档位直接返回——站着不动的玩家零 churn。 */
    public static boolean expandTo(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int targetRadius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        if (targetRadius <= TIER.getOrDefault(key, -1)) return false;
        enqueueRadius(player, level, centerX, centerZ, targetRadius);
        return true;
    }

    /** 取流队列，不存在则建流并登记活跃维度（所有入队路径的唯一建流点）。 */
    private static Deque<ChunkPos> queueFor(StreamKey key) {
        return QUEUES.computeIfAbsent(key, k -> {
            ACTIVE_DIMS.add(key.dim());
            return new ArrayDeque<>();
        });
    }

    /** 排一个半径内的区块（从内圈到外圈，MARKED 去重）。排队半径自动入档（取 max）。 */
    public static void enqueueRadius(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int radius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        TIER.merge(key, radius, Math::max);
        Deque<ChunkPos> queue = queueFor(key);
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    ChunkPos pos = new ChunkPos(cx + dx, cz + dz);
                    if (mark(key, pos)) queue.addLast(pos);
                }
            }
        }
    }

    /** 清空单条流，连带档位记录（全量重灌路径必须先取档位再 clear）。 */
    public static void clear(UUID playerId, ResourceKey<Level> dim) {
        removeStream(new StreamKey(playerId, dim));
    }

    /** 清空某玩家全部流（断线）。 */
    public static void clear(UUID playerId) {
        QUEUES.keySet().removeIf(k -> k.player().equals(playerId));
        MARKED.keySet().removeIf(k -> k.player().equals(playerId));
        LAST_SWEEP.keySet().removeIf(k -> k.player().equals(playerId));
        TIER.keySet().removeIf(k -> k.player().equals(playerId));
        PLAYER_ROTATION.remove(playerId);
        rebuildActiveDims();
    }

    /** 该玩家该维度流还剩多少区块（增量流冷加载门控用）。 */
    public static int pending(UUID playerId, ResourceKey<Level> dim) {
        Deque<ChunkPos> q = QUEUES.get(new StreamKey(playerId, dim));
        return q == null ? 0 : q.size();
    }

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
        if (QUEUES.isEmpty()) {
            rebuildActiveDims();
            return;
        }

        // 一次遍历按玩家归组，替代原来的 O(玩家 × 总流数) 反复扫描
        Map<UUID, List<Map.Entry<StreamKey, Deque<ChunkPos>>>> byPlayer = new HashMap<>();
        for (Map.Entry<StreamKey, Deque<ChunkPos>> e : QUEUES.entrySet()) {
            byPlayer.computeIfAbsent(e.getKey().player(), k -> new ArrayList<>(4)).add(e);
        }

        int globalBudget = StpConfig.GLOBAL_SEND_BUDGET_PER_TICK;

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            List<Map.Entry<StreamKey, Deque<ChunkPos>>> mine = byPlayer.get(id);
            if (mine == null) {
                PLAYER_ROTATION.remove(id);
                continue;
            }

            // 维度互斥：玩家已进入该维度 → 当场摘流
            ResourceKey<Level> playerDim = player.level().dimension();
            mine.removeIf(e -> {
                if (!e.getKey().dim().equals(playerDim)) return false;
                removeStream(e.getKey());
                return true;
            });
            if (mine.isEmpty()) {
                PLAYER_ROTATION.remove(id);
                continue;
            }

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
                int tries = queue.size(); // 未加载块转队尾，至多绕一整圈防死循环

                while (sent < budget && globalBudget > 0 && tries-- > 0 && !queue.isEmpty()) {
                    ChunkPos pos = queue.peekFirst();
                    if (level.getChunkSource().getChunkNow(pos.x(), pos.z()) == null) {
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
                    // LAST_SWEEP 与 TIER 不随排空摘：前者是增量清扫的时间基准，
                    // 后者是流仍然活着的档位。只在 clear()/断线摘。
                }
                rebuildActiveDims();
            }

            if (globalBudget <= 0) break;
        }
    }

    /** 单流摘除（维度互斥 / clear 单流）。同步维护 ACTIVE_DIMS。 */
    private static void removeStream(StreamKey key) {
        QUEUES.remove(key);
        MARKED.remove(key);
        LAST_SWEEP.remove(key);
        TIER.remove(key);
        boolean stillActive = false;
        for (StreamKey k : QUEUES.keySet()) {
            if (k.dim().equals(key.dim())) {
                stillActive = true;
                break;
            }
        }
        if (!stillActive) ACTIVE_DIMS.remove(key.dim());
    }

    /** 批量摘流后重建维度索引（低频路径，O(总流数) 可接受）。 */
    private static void rebuildActiveDims() {
        ACTIVE_DIMS.clear();
        for (StreamKey k : QUEUES.keySet()) ACTIVE_DIMS.add(k.dim());
    }

    /**
     * 增量重灌：只排「上次清扫后变过」的区块。稳态网络从整档全量 → 实际变更数。
     * 顺带作废脏块的编码缓存，且作废在 mark() 之前（队列里的块同样需要新鲜编码）。
     * 未加载区块跳过（getChunkNow 不强载），真被改过由 30s 全量兜底补上。
     *
     * @param radius 应传当前档位（{@link #tierOf}），档位外的区块扫了纯浪费
     */
    public static void enqueueDirty(ServerPlayer player, ServerLevel level, int centerX, int centerZ, int radius) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        long since = LAST_SWEEP.getOrDefault(key, 0L);
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        Deque<ChunkPos> queue = queueFor(key);
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = cx + dx;
                int z = cz + dz;
                if (level.getChunkSource().getChunkNow(x, z) instanceof StpDirtyTracked t && t.stp$lastModifiedMs() > since) {
                    StpManager.invalidateChunkCache(level.dimension(), x, z);
                    ChunkPos pos = new ChunkPos(x, z);
                    if (mark(key, pos)) queue.addLast(pos);
                }
            }
        }
        LAST_SWEEP.put(key, System.currentTimeMillis());
    }

    /**
     * 定向插队：单个区块立刻进流队首，绕过 6s 周期重灌。
     * 供门开关等即视变化使用（{@link StpShadowSync#pushDoorChunkNow}）。
     *
     * <p>先作废编码缓存（否则会把变化前的旧 payload 发出去）；不查 MARKED
     * 直接入队——已标记的块可能"已发送但流未排空"，客户端手里是旧数据，
     * 必须重发。重复发送由客户端 CRC 去重兜底。只在主线程调用。
     */
    public static void enqueueUrgent(ServerPlayer player, ServerLevel level, ChunkPos pos) {
        StreamKey key = new StreamKey(player.getUUID(), level.dimension());
        StpManager.invalidateChunkCache(level.dimension(), pos.x(), pos.z());
        queueFor(key).addFirst(pos);
        mark(key, pos);
    }

    /** 全量重灌之后调用：流内一切区块皆新鲜，增量清扫从现在起算。 */
    public static void markSwept(UUID playerId, ResourceKey<Level> dim) {
        LAST_SWEEP.put(new StreamKey(playerId, dim), System.currentTimeMillis());
    }

    /** 该维度是否仍有活跃流。热路径查询，O(1)。 */
    public static boolean hasStreamFor(ResourceKey<Level> dim) {
        return ACTIVE_DIMS.contains(dim);
    }

    public static void onPlayerDisconnect(UUID playerId) {
        clear(playerId);
    }

    private static boolean mark(StreamKey key, ChunkPos pos) {
        return MARKED.computeIfAbsent(key, k -> new HashSet<>()).add(pos.pack());
    }
}