package doctor_m.client.tardis;

import doctor_m.tardis.console.control.ConsoleControlEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;

/** 客户端判定：玩家是否身处坠毁维修中的 TARDIS 舱内。数据源 = 控件实体的 synced crashed 位。 */
public final class TardisClientCrashState {
    private TardisClientCrashState() {}

    private static ClientLevel cachedLevel;
    private static boolean cachedResult;
    private static int cacheTicks;

    public static boolean isInCrashedTardis(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null) return false;
        if (level != cachedLevel) { cachedLevel = level; cacheTicks = 0; }
        if (cacheTicks <= 0) {
            cachedResult = scan(level);
            cacheTicks = 10;   // 每 10 帧扫一次，舱内实体一只手数得过来
        }
        cacheTicks--;
        return cachedResult;
    }

    private static boolean scan(ClientLevel level) {
        for (Entity e : level.entitiesForRendering()) {
            if (e instanceof ConsoleControlEntity cce && cce.isCrashed()) return true;
        }
        return false;
    }
}