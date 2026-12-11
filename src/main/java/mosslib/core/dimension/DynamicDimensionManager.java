package mosslib.core.dimension;

import com.mojang.logging.LogUtils;
import mosslib.mixin.MinecraftServerAccessor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.ServerLevelData;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * 动态维度的创建 / 卸载 / 闲置回收 / 持久化清单。
 *
 * <p><b>实例类</b>：每个使用方模组一个实例——自己的清单文件 + 自己的模板工厂。
 * <b>构造即自注册</b>生命周期（SERVER_STARTED → loadAll，END_SERVER_TICK → tick），
 * 使用方零接线——忘接线是本库的历史 bug 物种，能被忘掉的钩子不做成公开 API。
 *
 * <p>性能形状（面向 10+ 维度）：每 tick 热路径只有一次取模；每 30s 一轮扫描，
 * 每维度 1 次 map 查找 + 1 次 isEmpty，零分配；空维度 5 分钟后卸载，
 * 常驻成本只与活跃维度数相关。
 */
public final class DynamicDimensionManager {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 闲置判定窗口：无玩家且无外部保留理由，持续这么久就卸载。 */
    private static final long IDLE_TICKS = 20L * 60L * 5L; // 5 分钟

    /** 扫描节拍：每 600 tick（30s）一轮。热路径每 tick 只有一次取模。 */
    private static final long SWEEP_INTERVAL_TICKS = 600L;

    /** 使用方的清单文件 ID（如 doctor_m:dynamic_dimensions）。 */
    private final Identifier dataId;

    /** 维度模板工厂：使用方决定维度类型 / 群系 / 生成器。 */
    private final Function<MinecraftServer, LevelStem> stemFactory;

    /** 清单 key 的内存镜像：扫描只遍历它——零分配、不碰 SavedData。
     * 由写路径维护（getOrCreate / delete），与持久化清单同步。 */
    private final Set<ResourceKey<Level>> known = new HashSet<>();

    /** 维度 → 首次观察到"无玩家"的 tick。只存空维度——有人的维度不占条目。 */
    private final Map<ResourceKey<Level>, Long> idleSince = new HashMap<>();

    /** 在用谓词：true = 有外部理由保留（飞行中 / 换内饰中 / 将来的隔门观察）。
     * 带 server 参数：使用方要查自己的注册表才能回答。
     * 只对闲置满 5 分钟的候选维度提问——查询成本完全不敏感。 */
    private BiPredicate<MinecraftServer, ResourceKey<Level>> inUse = (server, key) -> false;

    public DynamicDimensionManager(Identifier dataId, Function<MinecraftServer, LevelStem> stemFactory) {
        this.dataId = dataId;
        this.stemFactory = stemFactory;
        // 构造即接管自己的生命周期，使用方零接线。
        // 约束：必须在 mod init 阶段构造（静态字段初始化天然满足）。
        // 理由：忘接线是本库的历史 bug 物种（noteIdleStart 从未被调用，
        // 闲置卸载从未生效），能被忘掉的钩子一律不做成公开 API。
        ServerLifecycleEvents.SERVER_STARTED.register(this::loadAll);
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    /** 注入"在用"谓词（可选，链式）。见 {@link #tick} 的保留逻辑。 */
    public DynamicDimensionManager inUse(BiPredicate<MinecraftServer, ResourceKey<Level>> predicate) {
        this.inUse = predicate;
        return this;
    }

    // ================================================================
    // 持久化清单
    // ================================================================

    private DimensionRegistryData getRegistryData(MinecraftServer server) {
        return server.overworld().getDataStorage()
                .computeIfAbsent(DimensionRegistryData.type(dataId));
    }

    /** 服务器启动时调用（构造器已自动注册）。读取清单，逐个恢复维度实例。 */
    public void loadAll(MinecraftServer server) {
        reset(); // 静态单例跨世界存活：新服务器生命周期从这里开始
        DimensionRegistryData registry = getRegistryData(server);
        // 清掉历史脏数据（如 "ns/xxx/null"），否则会真的去创建这些维度
        registry.cleanup();
        for (ResourceKey<Level> key : registry.all()) {
            if (getOrCreate(server, key) == null) {
                LOGGER.warn("[MossLib] Failed to restore dimension {}", key.identifier());
            }
        }
    }

    /**
     * 闲置扫描（构造器自动注册到 END_SERVER_TICK）。
     *
     * <p>不依赖外部打点（历史教训：noteIdleStart 从来没人调用过，
     * idleSince 永远为空，卸载从未生效）。扫描 + 卸载在同一次调用里
     * 顺序执行于服务器主线程，中间不可能有玩家切入，无竞态。
     *
     * <p>inUse 命中则保留原时间戳：谓词翻负后下一轮（≤30s）即卸，不重新计时。
     */
    public void tick(MinecraftServer server) {
        long now = server.getTickCount();
        if (now % SWEEP_INTERVAL_TICKS != 0) return; // 绝大多数 tick 在这里返回
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;

        // 1. 刷新闲置计时：每维度 1 次 map 查找 + 1 次 isEmpty
        for (ResourceKey<Level> key : known) {
            ServerLevel level = acc.mosslib$getLevels().get(key);
            if (level == null) continue; // 已卸载，跳过
            if (level.players().isEmpty()) {
                idleSince.putIfAbsent(key, now); // 没人 → 开始/继续计时
            } else {
                idleSince.remove(key); // 有人在 → 不闲置
            }
        }

        // 2. 到期且无外部保留理由的卸载（removeIf 原地删除，零拷贝）
        idleSince.entrySet().removeIf(e -> {
            if (now - e.getValue() < IDLE_TICKS) return false;
            if (askInUse(server, e.getKey())) return false; // ★ 经防御包装提问
            unload(server, e.getKey());
            return true;
        });
    }

    /** 库执行使用方回调必须防御：谓词崩溃 ≠ 服务器崩溃。失败方向 = 保留维度
     * （多占一份内存可恢复，崩服不可恢复）。 */
    private boolean askInUse(MinecraftServer server, ResourceKey<Level> key) {
        try {
            return inUse.test(server, key);
        } catch (Throwable t) {
            LOGGER.warn("[MossLib] inUse predicate crashed for {}, keeping dimension", key.identifier(), t);
            return true;
        }
    }

    // ================================================================
    // 公开 API
    // ================================================================

    public ServerLevel getOrCreate(MinecraftServer server, ResourceKey<Level> key) {
        // /null 脏 key 防御补全：registry.add 会拒绝它，known 却照单全收——
        // 防御和内存镜像分家的历史洞。这里统一早退，两个集合都不进。
        if (key.identifier().getPath().endsWith("/null")) {
            LOGGER.warn("[MossLib] Rejecting malformed dimension key {}", key.identifier());
            return null;
        }
        getRegistryData(server).add(key);
        known.add(key);    // ★ 不喂 known = 对闲置回收隐形（历史 bug 同款）
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        ServerLevel existing = acc.mosslib$getLevels().get(key);
        if (existing != null) return existing;
        ServerLevel level = create(server, key);
        if (level == null) return null;
        acc.mosslib$getLevels().put(key, level);
        LOGGER.info("[MossLib] Created dynamic dimension {}", key.identifier());
        // 常驻仪表：再出幽灵维度时开 debug 日志直接看创建方是谁
        LOGGER.debug("[MossLib] dimension {} creation site:", key.identifier(), new Throwable("creation site"));
        return level;
    }

    /**
     * 卸载维度（玩家传回主世界 + close）。
     *
     * <p>保持<b>静态</b>：不碰清单、不碰实例状态，是纯机制——
     * {@code DimensionDebug.unloadAll} 这类跨使用方的工具还需要它。
     * 从 map 移除但保留清单记录，下次进入时自动恢复。
     */
    public static void unload(MinecraftServer server, ResourceKey<Level> key) {
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        ServerLevel level = acc.mosslib$getLevels().get(key);
        if (level == null) return;
        ServerLevel overworld = server.overworld();
        BlockPos spawn = server.getRespawnData().pos();
        for (ServerPlayer player : new ArrayList<>(level.players())) {
            player.teleportTo(overworld, spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5,
                    Set.of(), player.getYRot(), player.getXRot(), false);
        }
        acc.mosslib$getLevels().remove(key);
        try {
            level.close();
        } catch (IOException e) {
            LOGGER.error("[MossLib] Failed to close dynamic dimension {}", key.identifier(), e);
        }
        LOGGER.info("[MossLib] Unloaded dynamic dimension {}", key.identifier());
    }

    /**
     * 彻底删除维度——卸载 + 清持久化清单 + 删存档目录。
     * 与 {@link #unload} 的区别：unload 只从内存移除，存档保留。
     *
     * @return true 表示成功（或磁盘本来就没有数据）
     */
    public boolean delete(MinecraftServer server, ResourceKey<Level> key) {
        unload(server, key); // 幂等，map 里没有就跳过
        getRegistryData(server).remove(key);
        known.remove(key);
        idleSince.remove(key); // 否则 inUse 命中时条目永生
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        Path path = acc.mosslib$getStorageSource().getDimensionPath(key);
        if (!Files.exists(path)) {
            LOGGER.info("[MossLib] No disk data for {}", key.identifier());
            return true;
        }
        try {
            deleteRecursive(path);
            LOGGER.info("[MossLib] Deleted dimension data at {}", path);
            return true;
        } catch (IOException e) {
            LOGGER.error("[MossLib] Failed to delete dimension data at {}", path, e);
            return false;
        }
    }

    // ================================================================
    // 内部实现
    // ================================================================

    private ServerLevel create(MinecraftServer server, ResourceKey<Level> key) {
        MinecraftServerAccessor acc = (MinecraftServerAccessor) server;
        LevelStem stem = stemFactory.apply(server); // ★ 维度长相由使用方决定
        ServerLevelData levelData = new DerivedLevelData(
                server.getWorldData(), server.getWorldData().overworldData());
        long seed = server.getWorldGenSettings().options().seed();
        long biomeZoomSeed = BiomeManager.obfuscateSeed(seed);
        try {
            return new ServerLevel(
                    server, acc.mosslib$getExecutor(), acc.mosslib$getStorageSource(),
                    levelData, key, stem, false, biomeZoomSeed, List.of(), false);
        } catch (Exception e) {
            LOGGER.error("[MossLib] Failed to create dynamic dimension {}", key.identifier(), e);
            return null;
        }
    }

    /** 清空实例状态。只由 {@link #loadAll} 调用——刻意不公开：
     * 能被忘掉的钩子一律不做成公开 API。 */
    private void reset() {
        known.clear();
        idleSince.clear();
    }

    /** 递归删除目录。所有删除尝试完再报告错误。 */
    private static void deleteRecursive(Path path) throws IOException {
        List<Path> paths;
        try (var stream = Files.walk(path)) {
            paths = stream.sorted(Comparator.reverseOrder()).toList();
        }
        IOException lastError = null;
        for (Path p : paths) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                lastError = e;
                LOGGER.warn("[MossLib] Failed to delete {}", p, e);
            }
        }
        if (lastError != null) throw lastError;
    }
}