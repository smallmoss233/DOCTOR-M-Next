package doctor_m.tardis.dimension;

import doctor_m.tardis.stp.StpShadowSync;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import mosslib.core.dimension.DynamicDimensionManager;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * doctor_m 的动态维度门面：TARDIS 的命名策略、维度模板、管理器实例。
 * mosslib 只管"动态维度"这个机制，TARDIS 长什么样在这里说了算。
 */
public final class TardisDimensions {

    private TardisDimensions() {}

    /**
     * 清单文件 ID。<b>值必须保持不变</b>：老存档的 TARDIS 清单就存在这个
     * 文件名下，改了它现有服务器会"失忆"（维度数据还在磁盘，但启动时
     * 不再恢复，只剩 getOrCreate 懒恢复兜底）。
     */
    public static final Identifier REGISTRY_ID = Identifier.fromNamespaceAndPath("doctor_m", "dynamic_dimensions");

    /** TARDIS 维度类型。 */
    public static final ResourceKey<DimensionType> TARDIS_TYPE = ResourceKey.create(Registries.DIMENSION_TYPE, Identifier.fromNamespaceAndPath("doctor_m", "tardis"));

    /** TARDIS 群系——空 spawners，不刷怪。 */
    public static final ResourceKey<Biome> TARDIS_BIOME = ResourceKey.create(Registries.BIOME, Identifier.fromNamespaceAndPath("doctor_m", "tardis"));

    /** doctor_m 专属管理器：清单落 doctor_m 命名空间，模板 = TARDIS 平面世界。 */
    public static final DynamicDimensionManager MANAGER = new DynamicDimensionManager(REGISTRY_ID, TardisDimensions::buildStem)
            .inUse((server, key) -> {
                // 复用现成逆解析：查 namespace + "tardis/" 前缀，比手写版严
                UUID id = TardisManager.tardisIdFromDimension(key);
                if (id == null) return false;
                // 玩家身处的维度绝不卸载——玩家在里面开 RWF 时最怕这个
                if (server.getPlayerList().getPlayers().stream()
                        .anyMatch(pl -> pl.level().dimension().equals(key))) return true;
                // 关门保活：门后有人看着（对侧跟踪集）就不许闲置卸载
                if (StpShadowSync.isDimensionWatched(key)) return true;
                TardisData data = TardisManager.get(server, id);
                return data != null && (data.state().isFlightPhase() || data.isInteriorChanging());
            });

    /**
     * 供 mod init 显式调用：触发本类静态初始化。
     * MANAGER 的构造器自注册 SERVER_STARTED / END_SERVER_TICK，
     * 不能依赖「恰好有人先摸到本类」。
     */
    public static void init() {}

    /** 从 UUID 派生维度 ID。 */
    public static Identifier dimensionIdFor(UUID id) {
        if (id == null) {
            throw new IllegalArgumentException("tardisId must not be null");
        }
        return Identifier.fromNamespaceAndPath("doctor_m", "tardis/" + id);
    }

    /** TARDIS 维度模板：平面世界 + TARDIS 群系。 */
    private static LevelStem buildStem(MinecraftServer server) {
        var registries = server.registryAccess();
        Holder<DimensionType> dimType = registries
                .lookupOrThrow(Registries.DIMENSION_TYPE)
                .getOrThrow(TARDIS_TYPE);
        Holder<Biome> tardisBiome = registries
                .lookupOrThrow(Registries.BIOME)
                .getOrThrow(TARDIS_BIOME);
        FlatLevelGeneratorSettings settings = new FlatLevelGeneratorSettings(
                Optional.empty(),
                tardisBiome,
                List.of()
        );
        return new LevelStem(dimType, new FlatLevelSource(settings));
    }
}