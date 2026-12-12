package doctor_m.register;

import doctor_m.item.StattenheimRemoteItem;
import doctor_m.item.TardisSpawnerItem;
import mosslib.core.api.AutoRegister;
import net.minecraft.world.item.Item;

public final class DMItems {

    private DMItems() {}

    public static final Item TARDIS_SPAWNER = AutoRegister.item("doctor_m", "tardis_spawner",
            props -> new TardisSpawnerItem(props.stacksTo(1))
    );

    public static final Item STATTENHEIM_REMOTE = AutoRegister.item("doctor_m", "stattenheim_remote",
            props -> new StattenheimRemoteItem(props.stacksTo(1))
    );

    public static void register() {
        AutoRegister.items(DMItems.class);
    }
}