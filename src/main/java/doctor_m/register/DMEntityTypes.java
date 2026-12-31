package doctor_m.register;

import doctor_m.tardis.console.control.ConsoleControlEntity;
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

/**
 * DM3 的实体类型注册。
 *
 * <p>通过 {@link AutoRegister#entity} 声明式登记，避免手写
 * {@code Registry.register(...)} 样板。调用 {@link AutoRegister#entities} 完成实际注册。
 */
public final class DMEntityTypes {

    private DMEntityTypes() {}

    // =========================================================
    // TARDIS 控制台控件
    // =========================================================

    /**
     * 控件实体：不渲染、不可推、不可伤，仅作为"骨骼锚点"服务交互。
     *
     * <p>{@code sized(0.1f, 0.1f)} 只是<b>初始尺寸</b>——运行时
     * {@link ConsoleControlEntity#applyBounds} 会把碰撞箱改成布局算出的 AABB。
     */
    public static final EntityType<ConsoleControlEntity> CONSOLE_CONTROL = AutoRegister.entity(MOD_ID, "console_control", EntityType.Builder
            .<ConsoleControlEntity>of(
                    (type, level) -> new ConsoleControlEntity(type, level),
                    MobCategory.MISC)
            .sized(0.1f, 0.1f)
            .noSummon() // 不允许 /summon
            .fireImmune() // 不受火焰伤害
            .build(ResourceKey.create(
                    Registries.ENTITY_TYPE,
                    Identifier.fromNamespaceAndPath(MOD_ID, "console_control"))));

    // =========================================================
    // 实体外壳（坠落用）
    // =========================================================

    /**
     * 坠落外壳的同步 payload 序列化器（26.3 的 vanilla 表里没有 CompoundTag，自造）。
     *
     * <p>{@code forValueType} = 恒等拷贝：我们的 payload 每次 set 都是新对象，正好匹配。
     *
     * <p>★ 注册必须在主类 {@code onInitialize} 里调
     * {@code FabricEntityDataRegistry.register(TARDIS_PAYLOAD_SERIALIZER)}——
     * 两端在 mod init 同时机跑同一段代码，serializer id 才不会错位。
     * 放实体类的 static 块里会被 Fabric 直接拒（就是上次那个 IllegalStateException）。
     */
    public static final EntityDataSerializer<CompoundTag> TARDIS_PAYLOAD_SERIALIZER =
            EntityDataSerializer.forValueType(ByteBufCodecs.COMPOUND_TAG);

    /**
     * 坠落中的 TARDIS 外壳（上下半 + BE 数据一起飞）。
     *
     * <p>{@code sized(0.98f, 1.96f)} 是 2 格高碰撞箱——刻意的：
     * 1 格高的缝挤不进去、会卡在缝上，这才是 2 格警箱该有的物理。
     *
     * <p>{@code fireImmune()} 是岩浆保险：外壳掉进岩浆不能被烧没
     * （我们没写死亡回调，烧没 = 丢整个 TARDIS 入口）。
     */
    public static final EntityType<FallingTardisExteriorEntity> FALLING_TARDIS = AutoRegister.entity(
            MOD_ID, "falling_tardis",
            EntityType.Builder
                    .<FallingTardisExteriorEntity>of(FallingTardisExteriorEntity::new, MobCategory.MISC)
                    .sized(0.98f, 1.96f) // 2 格高：1 格缝挤不进去，会卡在缝上
                    .noSummon()
                    .fireImmune() // 岩浆保险：烧没 = 丢整个 TARDIS 入口
                    .build(ResourceKey.create(Registries.ENTITY_TYPE, Identifier.fromNamespaceAndPath(MOD_ID, "falling_tardis"))));

    // =========================================================
    // RWF实体
    // =========================================================

    public static final EntityType<RwfTardisEntity> RWF_TARDIS = AutoRegister.entity(
            MOD_ID, "rwf_tardis",
            EntityType.Builder.<RwfTardisEntity>of(RwfTardisEntity::new, MobCategory.MISC)
                    .sized(0.98f, 1.96f)
                    .noSummon()
                    .fireImmune()
                    .clientTrackingRange(256)
                    .updateInterval(3)
                    .build(ResourceKey.create(Registries.ENTITY_TYPE,
                            Identifier.fromNamespaceAndPath(MOD_ID, "rwf_tardis"))));

    // =========================================================
    // 注册入口
    // =========================================================

    /**
     * 在主类 {@code onInitialize} 里调用一次。
     *
     * <p>它做两件事：
     * <ol>
     *   <li>把 {@link #CONSOLE_CONTROL} 等字段注册到 {@code BuiltInRegistries.ENTITY_TYPE}</li>
     *   <li>调用 {@code registerAttributes()}（如果类里定义了该方法）</li>
     * </ol>
     */
    public static void register() {
        AutoRegister.entities(DMEntityTypes.class);
    }
}