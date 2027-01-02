package doctor_m.client.tardis.console;

import doctor_m.DOCTOR_M;
import doctor_m.tardis.console.TardisConsoleAppearance;
import doctor_m.tardis.console.TardisConsoleRegistry;
import mosslib.core.bedrock.BedrockCache;
import net.minecraft.resources.Identifier;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ConsoleWarmup {
    private ConsoleWarmup() {}

    /** 预热所有已注册控制台外观的几何 + 动画资源。命中缓存零成本，可无条件调用。 */
    public static void warm() {
        Set<Identifier> geoms = new HashSet<>();
        Set<Identifier> anims = new HashSet<>();
        for (TardisConsoleAppearance ca : TardisConsoleRegistry.all().values()) {   // ← .values()
            if (ca.geometry() != null) geoms.add(ca.geometry());
            if (ca.animation() != null) anims.add(ca.animation());
        }
        BedrockCache.preload(geoms, anims);
    }

    /** 诊断：验证每个外观的 idle / takeoff clip 真实存在，问题打日志。 */
    public static void verify() {
        for (TardisConsoleAppearance ca : TardisConsoleRegistry.all().values()) {   // ← .values()
            List<String> problems = BedrockCache.warmUp(
                    ca.geometry(), ca.animation(),
                    ca.idleAnimation(), ca.takeoffAnimation());
            if (!problems.isEmpty()) {
                DOCTOR_M.LOGGER.warn("console appearance {} resource problems: {}", ca.id(), problems);
            }
        }
    }
}