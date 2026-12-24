package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端 → 服务端：设置巡航目的地（当前维度 X/Z），开始自动巡航。 */
public record SetAutopilotPayload(int x, int z) implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, SetAutopilotPayload> CODEC =
            StreamCodec.composite(
                    ByteBufCodecs.VAR_INT, SetAutopilotPayload::x,
                    ByteBufCodecs.VAR_INT, SetAutopilotPayload::z,
                    SetAutopilotPayload::new);

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.SET_AUTOPILOT;
    }
}
