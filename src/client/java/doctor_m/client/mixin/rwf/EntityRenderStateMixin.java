package doctor_m.client.mixin.rwf;

import doctor_m.client.tardis.RwfRenderStateDuck;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(EntityRenderState.class)
public abstract class EntityRenderStateMixin implements RwfRenderStateDuck {
    @Unique
    private boolean doctor_m$skipRwfPilot;

    @Override
    public boolean doctor_m$skipRwf() {
        return doctor_m$skipRwfPilot;
    }

    @Override
    public void doctor_m$setSkipRwf(boolean skip) {
        doctor_m$skipRwfPilot = skip;
    }
}
