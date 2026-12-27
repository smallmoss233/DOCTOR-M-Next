package doctor_m.client.network;

import doctor_m.client.gui.TardisControlScreen;
import doctor_m.network.*;
import mosslib.api.ClientHandlers;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;

public final class DMClientNetwork {
    private DMClientNetwork() {}

    public static void register() {
        // 外观 UI（只带外观数据 → 直达外观页，返回即关屏）
        ClientHandlers.handle(DMNetwork.OPEN_APPEARANCE_SCREEN, payload -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) return;
            mc.gui.setScreen(TardisControlScreen.forAppearance(payload.tardisId(), payload.appearanceId()));
        });

        // 内饰 UI
        ClientHandlers.handle(DMNetwork.OPEN_INTERIOR_SCREEN, payload -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) return;
            mc.gui.setScreen(TardisControlScreen.forInterior(
                    payload.tardisId(), payload.currentInterior(), payload.availableInteriors()));
        });

        // 自动巡航 UI（服务端只让骑在 RWF 上的人开，客户端不重复校验）
        ClientHandlers.handle(DMNetwork.OPEN_AUTOPILOT_SCREEN, payload -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) return;
            mc.gui.setScreen(TardisControlScreen.forAutopilot(payload.x(), payload.z()));
        });

        // 控制台主页 UI（电脑控件点击 → 服务端发下 tardisId / 外观 / 内饰列表 / 坐标）
        ClientHandlers.handle(DMNetwork.OPEN_CONTROL_SCREEN, payload -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) return;
            mc.gui.setScreen(TardisControlScreen.forControl(
                    payload.tardisId(), payload.appearanceId(),
                    payload.availableInteriors(), payload.x(), payload.z()));
        });
    }

    /** RWF 调档请求（delta = ±1）：服务端只认骑在 RWF 上的玩家，稳定器封顶在服务端钳。 */
    public static void sendRwfThrottle(int delta) {
        ClientPlayNetworking.send(new SetRwfThrottlePayload(delta));
    }
    /** RWF 稳定器开关请求（无字段，服务端取反）。 */
    public static void sendRwfStabilizerToggle() {
        ClientPlayNetworking.send(new ToggleRwfStabilizerPayload());
    }
    /** RWF 调手刹请求（delta = +1 拉紧 / −1 松开）。 */
    public static void sendRwfHandbrake(int delta) {
        ClientPlayNetworking.send(new SetRwfHandbrakePayload(delta));
    }
    /** 按自动巡航键（服务端分流：没开 → 回 UI；开着 → 取消）。 */
    public static void sendAutopilotKey() {
        ClientPlayNetworking.send(new AutopilotKeyPayload());
    }
    /** 提交巡航目的地。 */
    public static void sendSetAutopilot(int x, int z) {
        ClientPlayNetworking.send(new SetAutopilotPayload(x, z));
    }
    /** 半去物质化开关。 */
    public static void sendTogglePhasing() {
        ClientPlayNetworking.send(new TogglePhasingPayload());
    }
}