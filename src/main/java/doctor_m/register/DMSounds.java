package doctor_m.register;

import mosslib.core.api.AutoRegister;
import net.minecraft.sounds.SoundEvent;

import static doctor_m.DOCTOR_M.MOD_ID;

public final class DMSounds {

    private DMSounds() {}

    /** 起飞（消失）音效。 */
    public static final SoundEvent DEMAT = AutoRegister.sound(MOD_ID, "tardis.demat");

    /** 降落（出现）音效。 */
    public static final SoundEvent MAT = AutoRegister.sound(MOD_ID, "tardis.mat");

    /** 飞行循环音效。 */
    public static final SoundEvent FLY = AutoRegister.sound(MOD_ID, "tardis.fly");

    /** 塔迪斯坠落音效。 */
    public static final SoundEvent FALL = AutoRegister.sound(MOD_ID, "tardis.fall");

    /** 塔迪斯拒绝起飞音效。 */
    public static final SoundEvent TAKEOFF = AutoRegister.sound(MOD_ID, "tardis.takeoff");

    /** 回廊钟音效。 */
    public static final SoundEvent CLOISTER = AutoRegister.sound(MOD_ID, "tardis.cloister");

    public static void register() {
        AutoRegister.sounds(DMSounds.class);
    }
}