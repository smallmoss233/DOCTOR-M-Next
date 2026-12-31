package doctor_m.register;

import doctor_m.item.StattenheimRemoteItem;
import doctor_m.item.TardisSpawnerItem;
import mosslib.core.api.AutoRegister;
import net.minecraft.world.item.Item;

import static doctor_m.DOCTOR_M.MOD_ID;

public final class DMItems {

    private DMItems() {}

    public static final Item TARDIS_SPAWNER = AutoRegister.item(MOD_ID, "tardis_spawner",
            props -> new TardisSpawnerItem(props.stacksTo(1))
    );

    public static final Item STATTENHEIM_REMOTE = AutoRegister.item(MOD_ID, "stattenheim_remote",
            props -> new StattenheimRemoteItem(props.stacksTo(1))
    );

    public static void register() {
        AutoRegister.items(DMItems.class);
    }
}