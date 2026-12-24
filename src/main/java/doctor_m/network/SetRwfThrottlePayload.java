package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端 → 服务端：RWF 飞行中调油门档位。delta = ±1，服务端自钳稳定器封顶。 */
public record SetRwfThrottlePayload(int delta) implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, SetRwfThrottlePayload> CODEC =
            StreamCodec.composite(
                    ByteBufCodecs.VAR_INT, SetRwfThrottlePayload::delta,
                    SetRwfThrottlePayload::new);

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.SET_RWF_THROTTLE;
    }
}