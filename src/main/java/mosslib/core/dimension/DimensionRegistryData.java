package mosslib.core.dimension;

import com.mojang.serialization.Codec;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 动态维度清单。持久化记录所有"曾经创建过"的维度 key。
 *
 * <p>卸载维度不会清除记录——下次进入时仍能恢复。
 * 只有显式"删除"命令才会从清单移除。
 *
 * <p>库<b>不持有</b>数据文件 ID：使用方通过 {@link #type(Identifier)}
 * 用自己的命名空间创建类型实例。库与任何使用方零耦合。
 *
 * <p><b>Codec 格式冻结</b>：裸 Identifier 列表。老存档的清单就是这个形状，
 * 任何格式改动（包 fieldOf 之类）都会让现有服务器"失忆"。
 */
public class DimensionRegistryData extends SavedData {

    /** 类型实例缓存：数据文件 ID → SavedDataType。使用方 init 时取一次。 */
    private static final Map<Identifier, SavedDataType<DimensionRegistryData>> TYPES = new ConcurrentHashMap<>();

    private final Set<Identifier> dimensionIds = new HashSet<>();

    /** {@link #all()} 的缓存：清单只在 add/remove/cleanup 时变化，
     *  重复调用零分配。写路径统一失效。 */
    private Set<ResourceKey<Level>> keyCache;

    // ================================================================
    // Codec / Type
    // ================================================================

    private static final Codec<DimensionRegistryData> CODEC = Identifier.CODEC.listOf().xmap(
            list -> {
                DimensionRegistryData data = new DimensionRegistryData();
                data.dimensionIds.addAll(list);
                return data;
            },
            data -> List.copyOf(data.dimensionIds)
    );

    public DimensionRegistryData() {}

    /** 取（或建）某个命名空间下的清单类型。dataId 用<b>使用方的</b>命名空间。 */
    public static SavedDataType<DimensionRegistryData> type(Identifier dataId) {
        return TYPES.computeIfAbsent(dataId,
                id -> new SavedDataType<>(id, DimensionRegistryData::new, CODEC, null));
    }

    // ================================================================
    // 操作（全部 O(1)，命中缓存时零系统开销）
    // ================================================================

    /** 记录一个维度 key。已存在则无操作（不置脏、不失效缓存）。 */
    public void add(ResourceKey<Level> key) {
        Identifier id = key.identifier();
        // 拒绝 "ns/parent/null" 之类的脏数据（通用防御，不针对任何使用方）
        if (id.getPath().endsWith("/null")) return;
        if (dimensionIds.add(id)) {
            keyCache = null;
            setDirty();
        }
    }

    /** 清理脏数据（服务器启动时调用一次）。 */
    public void cleanup() {
        if (dimensionIds.removeIf(id -> id.getPath().endsWith("/null"))) {
            keyCache = null;
            setDirty();
        }
    }

    /** 移除记录（删除维度时用）。 */
    public void remove(ResourceKey<Level> key) {
        if (dimensionIds.remove(key.identifier())) {
            keyCache = null;
            setDirty();
        }
    }

    /** 返回所有已记录的维度 key（不可变视图，重复调用零分配）。 */
    public Set<ResourceKey<Level>> all() {
        Set<ResourceKey<Level>> result = keyCache;
        if (result == null) {
            Set<ResourceKey<Level>> built = new HashSet<>(Math.max(4, dimensionIds.size() * 2));
            for (Identifier id : dimensionIds) {
                built.add(ResourceKey.create(Registries.DIMENSION, id));
            }
            result = Collections.unmodifiableSet(built);
            keyCache = result;
        }
        return result;
    }

    public int size() {
        return dimensionIds.size();
    }
}