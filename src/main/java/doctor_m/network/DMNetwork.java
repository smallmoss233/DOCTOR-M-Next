package doctor_m.network;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisStatusBroadcaster;
import doctor_m.tardis.entities.RwfTardisEntity;
import doctor_m.tardis.flight.RwfManager;
import mosslib.core.api.PayloadRegistrar;
import mosslib.core.api.ServerHandlers;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.block.entity.BlockEntity;

import static doctor_m.DOCTOR_M.MOD_ID;

public final class DMNetwork {
    private DMNetwork() {}

    private static final PayloadRegistrar REG = new PayloadRegistrar(MOD_ID);

    public static final CustomPacketPayload.Type<DMPayloads.SetTardisAppearance> SET_APPEARANCE = REG.c2s("set_appearance", DMPayloads.SetTardisAppearance.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.SetTardisInterior> SET_INTERIOR = REG.c2s("set_interior", DMPayloads.SetTardisInterior.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.SyncConsoleControls> SYNC_CONSOLE_CONTROLS = REG.c2s("sync_console_controls", DMPayloads.SyncConsoleControls.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.SetRwfThrottle> SET_RWF_THROTTLE = REG.c2s("set_rwf_throttle", DMPayloads.SetRwfThrottle.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.SetRwfHandbrake> SET_RWF_HANDBRAKE = REG.c2s("set_rwf_handbrake", DMPayloads.SetRwfHandbrake.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.ToggleRwfStabilizer> TOGGLE_RWF_STABILIZER = REG.c2s("toggle_rwf_stabilizer", DMPayloads.ToggleRwfStabilizer.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.TogglePhasing> TOGGLE_RWF_PHASE = REG.c2s("toggle_rwf_phase", DMPayloads.TogglePhasing.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.AutopilotKey> AUTOPILOT_KEY = REG.c2s("autopilot_key", DMPayloads.AutopilotKey.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.SetAutopilot> SET_AUTOPILOT = REG.c2s("set_autopilot", DMPayloads.SetAutopilot.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.OpenAppearanceScreen> OPEN_APPEARANCE_SCREEN = REG.s2c("open_appearance_screen", DMPayloads.OpenAppearanceScreen.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.OpenInteriorScreen> OPEN_INTERIOR_SCREEN = REG.s2c("open_interior_screen", DMPayloads.OpenInteriorScreen.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.OpenControlScreen> OPEN_CONTROL_SCREEN = REG.s2c("open_control_screen", DMPayloads.OpenControlScreen.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.OpenAutopilotScreen> OPEN_AUTOPILOT_SCREEN = REG.s2c("open_autopilot_screen", DMPayloads.OpenAutopilotScreen.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.SyncTardisStatus> SYNC_TARDIS_STATUS = REG.s2c("sync_tardis_status", DMPayloads.SyncTardisStatus.CODEC);
    public static final CustomPacketPayload.Type<DMPayloads.WatchTardisStatus> WATCH_TARDIS_STATUS = REG.c2s("watch_tardis_status", DMPayloads.WatchTardisStatus.CODEC);

    /** 在 common 初始化器里调用一次。 */
    public static void register() {
        REG.commit();

        ServerHandlers.handle(SET_APPEARANCE, DMNetwork::handleSetAppearance);
        ServerHandlers.handle(SET_INTERIOR, DMNetwork::handleSetInterior);
        ServerHandlers.handle(SYNC_CONSOLE_CONTROLS, DMNetwork::handleSyncConsoleControls);
        ServerHandlers.handle(SET_RWF_THROTTLE, DMNetwork::handleRwfThrottle);
        ServerHandlers.handle(SET_RWF_HANDBRAKE, DMNetwork::handleRwfHandbrake);
        ServerHandlers.handle(TOGGLE_RWF_STABILIZER, DMNetwork::handleRwfStabilizerToggle);
        ServerHandlers.handle(TOGGLE_RWF_PHASE, DMNetwork::handleTogglePhasing);
        ServerHandlers.handle(AUTOPILOT_KEY, DMNetwork::handleAutopilotKey);
        ServerHandlers.handle(SET_AUTOPILOT, DMNetwork::handleSetAutopilot);
        ServerHandlers.handle(WATCH_TARDIS_STATUS, DMNetwork::handleWatchTardisStatus);   // ★
    }

    /** 主页开关心跳：true = 开始推送实时状态，false = 停止。 */
    private static void handleWatchTardisStatus(DMPayloads.WatchTardisStatus p, ServerPlayer player) {
        TardisStatusBroadcaster.setWatching(player.getUUID(), p.tardisId(), p.watching());
    }

    private static void handleSetInterior(DMPayloads.SetTardisInterior p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        TardisData data = TardisManager.get(server, p.tardisId());
        if (data == null) return;
        if (!isOwnerOrOp(player, data)) return;
        if (!TardisManager.requestInteriorChange(server, data, p.interiorId())) {
            player.sendSystemMessage(Component.translatable("message.doctor_m.tardis.interior.change_denied")
                    .withStyle(ChatFormatting.RED));
        }
    }

    private static void handleSetAppearance(DMPayloads.SetTardisAppearance p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        TardisData data = TardisManager.get(server, p.tardisId());
        if (data == null) return;
        if (!isOwnerOrOp(player, data)) return;
        // 外观注册表是客户端资源包内容，专用服务器上可能为空：
        // 有注册表就校验一次，没有则放行（渲染只在客户端，服务端不需要该资源）。
        if (!TardisAppearanceRegistry.all().isEmpty() && TardisAppearanceRegistry.get(p.appearanceId()) == null) {
            return;
        }
        data.setAppearanceId(p.appearanceId());
        TardisManager.getRegistry(server).setDirty();
        TardisManager.syncDoorAppearance(server, data);
    }

    private static void handleSyncConsoleControls(DMPayloads.SyncConsoleControls p, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        BlockEntity be = level.getBlockEntity(p.consolePos());
        if (be instanceof TardisConsoleBlockEntity console) {
            console.applyClientControls(p.entries());
        }
    }

    /** 只认骑在 RWF 上的玩家；加档被稳定器拦下时发封顶提示。 */
    private static void handleRwfThrottle(DMPayloads.SetRwfThrottle p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return;
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return;
        int before = data.throttle();
        int after = RwfManager.adjustThrottle(server, data, p.delta());
        if (after != before) {
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.throttle_tier", after));
        } else if (p.delta() > 0 && RwfManager.isStabilizerCapped(data)) {
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.throttle_capped", after));
        }
    }

    private static void handleRwfStabilizerToggle(DMPayloads.ToggleRwfStabilizer p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return;
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return;
        // 提示（含巡航中关闭的二次确认）由 RwfManager 统一发
        RwfManager.toggleStabilizer(entity, player, server, data);
    }

    /** 松手刹被稳定器锁住时，复用手刹自己的金色提示。 */
    private static void handleRwfHandbrake(DMPayloads.SetRwfHandbrake p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return;
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return;
        int before = data.handbrake();
        int after = RwfManager.adjustHandbrake(server, data, p.delta());
        if (after != before) {
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.handbrake_tier", after, 1 << (3 - after)));
        } else if (p.delta() < 0 && RwfManager.isHandbrakeLocked(data)) {
            player.sendOverlayMessage(Component.translatable("message.doctor_m.stabilizer.handbrake_locked")
                    .withStyle(ChatFormatting.GOLD));
        }
    }

    /** 开着 → 取消巡航；没开 → 打开目的地 UI。 */
    private static void handleAutopilotKey(DMPayloads.AutopilotKey p, ServerPlayer player) {
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return;
        if (entity.isAutopilotActive()) {
            RwfManager.cancelAutopilot(entity, player, "message.doctor_m.rwf.autopilot.cancelled");
            return;
        }
        ServerPlayNetworking.send(player, new DMPayloads.OpenAutopilotScreen(entity.getX(), entity.getZ()));
    }

    /** UI 开着时下了坐骑则忽略；世界边界外不接。 */
    private static void handleSetAutopilot(DMPayloads.SetAutopilot p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return;
        if (player.level() instanceof ServerLevel sl && !sl.getWorldBorder().isWithinBounds(p.x(), p.z())) {
            player.sendSystemMessage(Component.translatable("message.doctor_m.rwf.autopilot.out_of_border")
                    .withStyle(ChatFormatting.RED));
            return;
        }
        RwfManager.beginAutopilot(server, entity, player, p.x(), p.z());
    }

    private static void handleTogglePhasing(DMPayloads.TogglePhasing p, ServerPlayer player) {
        if (player.getVehicle() instanceof RwfTardisEntity entity) {
            RwfManager.togglePhasing(entity, player);
        }
    }

    private static boolean isOwnerOrOp(ServerPlayer player, TardisData data) {
        return player.getUUID().equals(data.owner()) || player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }
}