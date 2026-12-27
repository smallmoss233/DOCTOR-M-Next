package doctor_m.network;

import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 服务端 → 客户端：打开控制台主页面（外观 / 内饰 / 自动巡航）。
 *
 * <p>由控制台电脑控件点击触发：服务端从控制台 BE 读取 tardisId、
 * 当前外观，连同可用内饰列表与玩家当前坐标一起发下去，客户端据此
 * 打开 {@code TardisControlScreen} 的主页。
 */
public record OpenControlScreenPayload(
        UUID tardisId,
        @Nullable Identifier appearanceId,
        List<Identifier> availableInteriors,
        double x,
        double z
) implements CustomPacketPayload {

    public static final StreamCodec<RegistryFriendlyByteBuf, OpenControlScreenPayload> CODEC =
            new StreamCodec<>() {
                @Override
                public OpenControlScreenPayload decode(RegistryFriendlyByteBuf buf) {
                    UUID tardisId = UUIDUtil.STREAM_CODEC.decode(buf);
                    Identifier appearanceId = Identifier.STREAM_CODEC.decode(buf);
                    int n = buf.readVarInt();
                    List<Identifier> interiors = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) {
                        interiors.add(Identifier.STREAM_CODEC.decode(buf));
                    }
                    double x = buf.readDouble();
                    double z = buf.readDouble();
                    return new OpenControlScreenPayload(tardisId, appearanceId, interiors, x, z);
                }

                @Override
                public void encode(RegistryFriendlyByteBuf buf, OpenControlScreenPayload v) {
                    UUIDUtil.STREAM_CODEC.encode(buf, v.tardisId);
                    Identifier.STREAM_CODEC.encode(buf, v.appearanceId);
                    buf.writeVarInt(v.availableInteriors.size());
                    for (Identifier id : v.availableInteriors) {
                        Identifier.STREAM_CODEC.encode(buf, id);
                    }
                    buf.writeDouble(v.x);
                    buf.writeDouble(v.z);
                }
            };

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return DMNetwork.OPEN_CONTROL_SCREEN;
    }
}
