package doctor_m.client.mixin.accessor;

import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** ClientPacketListener 内部字段：预载建 level 用服务端视距/模拟距离；tracker 供交接链路查询。 */
@Mixin(ClientPacketListener.class)
public interface ClientPacketListenerAccessor {

    @Accessor("serverChunkRadius")
    int doctor_m$getServerChunkRadius();

    @Accessor("serverSimulationDistance")
    int doctor_m$getServerSimulationDistance();
}