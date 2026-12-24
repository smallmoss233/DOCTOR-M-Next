package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端 → 服务端：RWF 飞行中开关稳定器。无字段，服务端读当前状态取反。 */
public record ToggleRwfStabilizerPayload() implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, ToggleRwfStabilizerPayload> CODEC =
            StreamCodec.unit(new ToggleRwfStabilizerPayload());

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.TOGGLE_RWF_STABILIZER;
    }
}
