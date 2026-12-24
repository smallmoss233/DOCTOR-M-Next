package doctor_m.client.tardis;

import doctor_m.register.DMSounds;
import doctor_m.tardis.entities.RwfTardisEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.sounds.SoundSource;

/** RWF 循环声（骑手视角）：位置每 tick 跟实体，人下船或实体没了自动停。 */
public final class RwfLoopSound extends AbstractTickableSoundInstance {
    private static RwfLoopSound current;

    private final RwfTardisEntity entity;

    private RwfLoopSound(RwfTardisEntity entity) {
        super(DMSounds.FLY, SoundSource.BLOCKS, SoundInstance.createUnseededRandom());
        this.entity = entity;
        this.looping = true;
        this.volume = 0.8F;
        this.pitch = 1.0F;
        this.x = entity.getX();
        this.y = entity.getY();
        this.z = entity.getZ();
    }

    /** 每客户端 tick 调：本地玩家骑的那只变了就换实例，没骑就不放 */
    public static void manage(Minecraft mc) {
        RwfTardisEntity riding = mc.player != null && mc.player.getVehicle() instanceof RwfTardisEntity e ? e : null;
        if (current != null && (current.isStopped() || current.entity != riding)) current.stop();
        if (riding == null) return;
        if (current != null && current.entity == riding) return;
        current = new RwfLoopSound(riding);
        mc.getSoundManager().play(current);
    }

    @Override
    public void tick() {
        if (this.entity.isRemoved()) {
            this.stop();
            return;
        }
        this.x = this.entity.getX();
        this.y = this.entity.getY();
        this.z = this.entity.getZ();
    }
}