package doctor_m.client.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ClientPacketListener.class)
public interface ClientPacketListenerAccessor {

    @Accessor("serverChunkRadius")
    int doctor_m$getServerChunkRadius();

    @Accessor("levelLoadTracker")
    LevelLoadTracker doctor_m$getLevelLoadTracker();

    @Accessor("serverSimulationDistance")
    int doctor_m$getServerSimulationDistance();
}