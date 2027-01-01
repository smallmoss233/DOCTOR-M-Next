package doctor_m.register;

import doctor_m.tardis.entities.ConsoleControlEntity;
import doctor_m.tardis.entities.FallingTardisExteriorEntity;
import doctor_m.tardis.entities.RwfTardisEntity;
import mosslib.core.api.AutoRegister;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

import static doctor_m.DOCTOR_M.MOD_ID;

/** 实体类型注册。字段经 {@link AutoRegister#entity} 声明，由 {@link #register()} 统一触发注册。 */
public final class DMEntityTypes {

    private DMEntityTypes() {}

    /** 控件实体：不渲染、不可推、不可伤。0.1f 仅为初始尺寸，运行时由 applyBounds 按布局改写。 */
    public static final EntityType<ConsoleControlEntity> CONSOLE_CONTROL = AutoRegister.entity(MOD_ID, "console_control", EntityType.Builder
            .<ConsoleControlEntity>of(
                    (type, level) -> new ConsoleControlEntity(type, level),
                    MobCategory.MISC)
            .sized(0.1f, 0.1f)
            .noSummon()
            .fireImmune()
            .build(ResourceKey.create(
                    Registries.ENTITY_TYPE, Identifier.fromNamespaceAndPath(MOD_ID, "console_control"))));

    /**
     * 坠落外壳的同步 payload 序列化器（26.3 vanilla 表里没有 CompoundTag）。
     * 必须在主类 onInitialize 里调 FabricEntityDataRegistry.register，放 static 块会被 Fabric 拒绝。
     */
    public static final EntityDataSerializer<CompoundTag> TARDIS_PAYLOAD_SERIALIZER =
            EntityDataSerializer.forValueType(ByteBufCodecs.COMPOUND_TAG);

    /** 坠落中的 TARDIS 外壳。2 格高碰撞箱（1 格缝会卡住）；fireImmune 防岩浆烧没——无死亡回调，烧没即丢入口。 */
    public static final EntityType<FallingTardisExteriorEntity> FALLING_TARDIS = AutoRegister.entity(
            MOD_ID, "falling_tardis", EntityType.Builder
                    .<FallingTardisExteriorEntity>of(FallingTardisExteriorEntity::new, MobCategory.MISC)
                    .sized(0.98f, 1.96f)
                    .noSummon()
                    .fireImmune()
                    .build(ResourceKey.create(Registries.ENTITY_TYPE, Identifier.fromNamespaceAndPath(MOD_ID, "falling_tardis"))));

    public static final EntityType<RwfTardisEntity> RWF_TARDIS = AutoRegister.entity(
            MOD_ID, "rwf_tardis", EntityType.Builder.<RwfTardisEntity>of(RwfTardisEntity::new, MobCategory.MISC)
                    .sized(0.98f, 1.96f)
                    .noSummon()
                    .fireImmune()
                    .clientTrackingRange(256)
                    .updateInterval(3)
                    .build(ResourceKey.create(Registries.ENTITY_TYPE, Identifier.fromNamespaceAndPath(MOD_ID, "rwf_tardis"))));

    /** 注册全部实体类型。 */
    public static void register() {
        AutoRegister.entities(DMEntityTypes.class);
    }
}