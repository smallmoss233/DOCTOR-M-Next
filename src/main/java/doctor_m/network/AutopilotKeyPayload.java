package doctor_m.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** 客户端 → 服务端：按自动巡航键（服务端分流：没开 → 回 UI；开着 → 取消）。 */
public record AutopilotKeyPayload() implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, AutopilotKeyPayload> CODEC =
            StreamCodec.unit(new AutopilotKeyPayload());

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.AUTOPILOT_KEY;
    }
}
