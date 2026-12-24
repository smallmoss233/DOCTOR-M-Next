package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端 → 服务端：半去物质化开关（穿墙）。 */
public record TogglePhasingPayload() implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, TogglePhasingPayload> CODEC =
            StreamCodec.unit(new TogglePhasingPayload());

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.TOGGLE_RWF_PHASE;
    }
}
