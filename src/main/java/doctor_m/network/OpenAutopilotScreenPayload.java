package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 服务端 → 客户端：打开目的地 UI（带骑手当前位置，作 "~" 相对坐标的基准）。 */
public record OpenAutopilotScreenPayload(double x, double z) implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, OpenAutopilotScreenPayload> CODEC =
            StreamCodec.composite(
                    ByteBufCodecs.DOUBLE, OpenAutopilotScreenPayload::x,
                    ByteBufCodecs.DOUBLE, OpenAutopilotScreenPayload::z,
                    OpenAutopilotScreenPayload::new);

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.OPEN_AUTOPILOT_SCREEN;
    }
}
