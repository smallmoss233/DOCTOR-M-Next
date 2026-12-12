package doctor_m.tardis.console.control.behavior;

import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.data.TardisData;

/** 控件档位的全局约束（咽喉钳子）。唯一调用点：TardisManager#setControlTier。 */
public final class ControlConstraints {
    private ControlConstraints() {}

    public static int clamp(TardisData data, String typeId, int tier) {
        if (!StabilizerBehavior.isActive(data)) return tier;
        if (ControlTypes.THROTTLE.id().equals(typeId)) {
            return Math.min(tier, ThrottleBehavior.STABILIZER_CAP); // 油门封顶
        }
        if (ControlTypes.HANDBRAKE.id().equals(typeId)) {
            return Math.max(tier, data.tier(typeId));               // 手刹只许紧不许松
        }
        return tier;
    }
}
