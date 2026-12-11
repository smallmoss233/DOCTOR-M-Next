package doctor_m.client.tardis.portal;

import doctor_m.client.stp.StpClientState;
import doctor_m.stp.StpConfig;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

/**
 * BOTI画面内世界游戏侧驱动器：每客户端 tick 步进预构建维度的时间与实体。
 *
 * <p>职责极薄——真正的逻辑在 {@link StpClientState#tickShadowWorld()}（Prepared
 * 是私有内部状态，只有它能动）。本类只负责把 Fabric 客户端 tick 挂进来。
 *
 * <p>接线：在客户端初始化处（注册 STP 网络包处理器的同一个类）调用一次
 * {@code ShadowWorldTicker.register();}。幂等。
 */
public final class PortalWorldTicker {
    private static boolean registered;
    private PortalWorldTicker() {}

    public static void register() {
        if (registered) return;
        registered = true;
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            try {
                StpClientState.tickShadowWorld();
            } catch (Throwable t) {
                StpConfig.warn("shadow ticker crashed: {}", t.toString());
            }
        });
    }
}