package doctor_m.tardis.entities;

import net.minecraft.nbt.CompoundTag;

/**
 * 携带 TARDIS 外观 payload 的实体。渲染器按它泛型化后，坠落实体和 RWF 共用一个。
 * payload 键名必须与坠落实体对齐（渲染解析共用）。
 */
public interface TardisExteriorCarrier {
    CompoundTag doctor_m$payload();
}