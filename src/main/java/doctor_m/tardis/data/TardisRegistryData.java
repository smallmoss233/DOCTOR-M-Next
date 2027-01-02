package doctor_m.tardis.data;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

import static doctor_m.DOCTOR_M.MOD_ID;

public class TardisRegistryData extends SavedData {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/tardis-registry");

    private static final Identifier DATA_ID = Identifier.fromNamespaceAndPath(MOD_ID, "tardis_registry");

    private final Map<UUID, TardisData> tardises = new HashMap<>();

    /**
     * 逐条宽容解码：单条损坏只跳过并 ERROR 打日志，不再"一损俱损"整表蒸发。
     * 文件格式不变（ListTag 根），旧文件照常读入；加载成功的条目打一行 INFO，
     * 启动日志里直接能看到每个 TARDIS 加载后的真实内饰。
     */
    private static final Codec<TardisRegistryData> CODEC = new Codec<>() {
        @Override
        public <T> DataResult<Pair<TardisRegistryData, T>> decode(DynamicOps<T> ops, T input) {
            return ops.getStream(input).flatMap(stream -> {
                TardisRegistryData d = new TardisRegistryData();
                stream.forEach(e -> {
                    DataResult<TardisData> r = TardisData.CODEC.parse(ops, e);
                    Optional<TardisData> ok = r.result();
                    if (ok.isPresent()) {
                        d.tardises.put(ok.get().id(), ok.get());
                        LOGGER.info("tardis registry: loaded {} interior={} built={}",
                                ok.get().id(), ok.get().interiorId(), ok.get().interiorBuilt());
                    } else {
                        LOGGER.error("tardis registry: 跳过损坏的 TARDIS 条目: {}",
                                r.error().map(Object::toString).orElse("?"));
                    }
                });
                return DataResult.success(Pair.of(d, ops.empty()));
            });
        }

        @Override
        public <T> DataResult<T> encode(TardisRegistryData d, DynamicOps<T> ops, T prefix) {
            return TardisData.CODEC.listOf().encode(List.copyOf(d.tardises.values()), ops, prefix);
        }
    };

    public static final SavedDataType<TardisRegistryData> TYPE =
            new SavedDataType<>(DATA_ID, TardisRegistryData::new, CODEC, null);

    public TardisRegistryData() {}

    public TardisData get(UUID id) { return tardises.get(id); }
    public Collection<TardisData> all() { return tardises.values(); }
    public int size() { return tardises.size(); }

    public TardisData put(TardisData data) {
        tardises.put(data.id(), data);
        setDirty();
        return data;
    }

    public boolean remove(UUID id) {
        if (tardises.remove(id) != null) {
            setDirty();
            return true;
        }
        return false;
    }
}