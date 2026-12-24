package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端 → 服务端：RWF 飞行中调手刹档位。delta = +1 拉紧 / −1 松开。 */
public record SetRwfHandbrakePayload(int delta) implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, SetRwfHandbrakePayload> CODEC =
            StreamCodec.composite(
                    ByteBufCodecs.VAR_INT, SetRwfHandbrakePayload::delta,
                    SetRwfHandbrakePayload::new);

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.SET_RWF_HANDBRAKE;
    }
}
