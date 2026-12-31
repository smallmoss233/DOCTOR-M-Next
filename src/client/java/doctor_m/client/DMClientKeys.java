package doctor_m.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

import static doctor_m.DOCTOR_M.MOD_ID;

/** RWF 飞行按键（ghostrunner 同款注册）。默认 R 加档 / V 减档，控制设置里可改。 */
public final class DMClientKeys {

    private DMClientKeys() {}

    public static KeyMapping RWF_THROTTLE_UP;
    public static KeyMapping RWF_THROTTLE_DOWN;
    public static KeyMapping RWF_STABILIZER_TOGGLE;
    public static KeyMapping RWF_HANDBRAKE_TIGHTEN;
    public static KeyMapping RWF_HANDBRAKE_LOOSEN;
    public static KeyMapping RWF_AUTOPILOT;
    public static KeyMapping RWF_PHASE;

    public static void register() {
        KeyMapping.Category CATEGORY = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "next"));

        RWF_THROTTLE_UP = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_throttle_up",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_R,
                CATEGORY));

        RWF_THROTTLE_DOWN = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_throttle_down",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_V,
                CATEGORY));

        RWF_STABILIZER_TOGGLE = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_stabilizer_toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_G,
                CATEGORY));

        RWF_HANDBRAKE_TIGHTEN = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_handbrake_tighten",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_B,
                CATEGORY));

        RWF_HANDBRAKE_LOOSEN = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_handbrake_loosen",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_N,
                CATEGORY));

        RWF_AUTOPILOT = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_autopilot",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_C,
                CATEGORY));

        RWF_PHASE = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.doctor_m.rwf_phase",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_Y,
                CATEGORY));
    }
}
