package doctor_m.register;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.block.entity.TardisDoorBlockEntity;
import mosslib.core.api.AutoRegister;
import net.minecraft.world.level.block.entity.BlockEntityType;

import java.util.Set;

import static doctor_m.DOCTOR_M.MOD_ID;

public final class DMBlockEntities {

    private DMBlockEntities() {}

    public static final BlockEntityType<TardisDoorBlockEntity> TARDIS_DOOR =
            AutoRegister.blockEntity(MOD_ID, "tardis_door",
                    new BlockEntityType<>(
                            TardisDoorBlockEntity::new,
                            Set.of(DMBlocks.TARDIS_EXTERIOR, DMBlocks.TARDIS_INTERIOR_DOOR)
                    ));

    public static final BlockEntityType<TardisConsoleBlockEntity> TARDIS_CONSOLE =
            AutoRegister.blockEntity(MOD_ID, "tardis_console",
                    new BlockEntityType<>(
                            TardisConsoleBlockEntity::new,
                            Set.of(DMBlocks.TARDIS_CONSOLE)
                    ));

    public static void register() {
        AutoRegister.blockEntities(DMBlockEntities.class);
    }
}