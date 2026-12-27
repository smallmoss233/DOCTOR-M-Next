package doctor_m.network;

import doctor_m.block.entity.TardisConsoleBlockEntity;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.data.TardisData;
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

public final class DMNetwork {

    private DMNetwork() {}

    private static final PayloadRegistrar REG = new PayloadRegistrar("doctor_m");

    /** UI 里点"应用" → C2S 提交。 */
    public static final CustomPacketPayload.Type<SetTardisAppearancePayload> SET_APPEARANCE = REG.c2s("set_appearance", SetTardisAppearancePayload.CODEC);

    /** 服务端指令 → S2C 打开 UI。 */
    public static final CustomPacketPayload.Type<OpenAppearanceScreenPayload> OPEN_APPEARANCE_SCREEN = REG.s2c("open_appearance_screen", OpenAppearanceScreenPayload.CODEC);

    /** 客户端 → 服务端：上报控制台控件的世界 AABB。 */
    public static final CustomPacketPayload.Type<SyncConsoleControlsPayload> SYNC_CONSOLE_CONTROLS = REG.c2s("sync_console_controls", SyncConsoleControlsPayload.CODEC);

    /** 客户端 → 服务端：RWF 飞行中调油门档位（delta = ±1，服务端自钳稳定器封顶）。 */
    public static final CustomPacketPayload.Type<SetRwfThrottlePayload> SET_RWF_THROTTLE = REG.c2s("set_rwf_throttle", SetRwfThrottlePayload.CODEC);

    /** ★ 客户端 → 服务端：RWF 飞行中开关稳定器（无字段，服务端读当前状态取反）。 */
    public static final CustomPacketPayload.Type<ToggleRwfStabilizerPayload> TOGGLE_RWF_STABILIZER = REG.c2s("toggle_rwf_stabilizer", ToggleRwfStabilizerPayload.CODEC);

    /** 客户端 → 服务端：RWF 飞行中调手刹档位（delta = +1 拉紧 / −1 松开；稳定器开着只许紧）。 */
    public static final CustomPacketPayload.Type<SetRwfHandbrakePayload> SET_RWF_HANDBRAKE = REG.c2s("set_rwf_handbrake", SetRwfHandbrakePayload.CODEC);

    /** 客户端 → 服务端：按自动巡航键（没开 → 回 UI；开着 → 取消）。 */
    public static final CustomPacketPayload.Type<AutopilotKeyPayload> AUTOPILOT_KEY = REG.c2s("autopilot_key", AutopilotKeyPayload.CODEC);

    /** 客户端 → 服务端：设置巡航目的地，开始自动巡航。 */
    public static final CustomPacketPayload.Type<SetAutopilotPayload> SET_AUTOPILOT = REG.c2s("set_autopilot", SetAutopilotPayload.CODEC);

    /** 服务端 → 客户端：打开控制台主页面（外观 / 内饰 / 自动巡航）。 */
    public static final CustomPacketPayload.Type<OpenControlScreenPayload> OPEN_CONTROL_SCREEN = REG.s2c("open_control_screen", OpenControlScreenPayload.CODEC);

    /** 服务端 → 客户端：打开目的地 UI。 */
    public static final CustomPacketPayload.Type<OpenAutopilotScreenPayload> OPEN_AUTOPILOT_SCREEN = REG.s2c("open_autopilot_screen", OpenAutopilotScreenPayload.CODEC);

    /** 客户端 → 服务端：半去物质化开关（穿墙）。 */
    public static final CustomPacketPayload.Type<TogglePhasingPayload> TOGGLE_RWF_PHASE = REG.c2s("toggle_rwf_phase", TogglePhasingPayload.CODEC);

    /** 在 common 初始化器里调用一次。 */
    public static void register() {
        REG.commit();

        ServerHandlers.handle(SET_APPEARANCE, DMNetwork::handleSetAppearance);
        ServerHandlers.handle(SYNC_CONSOLE_CONTROLS, DMNetwork::handleSyncConsoleControls);
        ServerHandlers.handle(SET_INTERIOR, DMNetwork::handleSetInterior);
        ServerHandlers.handle(SET_RWF_THROTTLE, DMNetwork::handleRwfThrottle);
        ServerHandlers.handle(TOGGLE_RWF_STABILIZER, DMNetwork::handleRwfStabilizerToggle);
        ServerHandlers.handle(SET_RWF_HANDBRAKE, DMNetwork::handleRwfHandbrake);
        ServerHandlers.handle(AUTOPILOT_KEY, DMNetwork::handleAutopilotKey);
        ServerHandlers.handle(SET_AUTOPILOT, DMNetwork::handleSetAutopilot);
        ServerHandlers.handle(TOGGLE_RWF_PHASE, DMNetwork::handleTogglePhasing);
    }

    /** 服务端指令 → S2C 打开内饰 UI。 */
    public static final CustomPacketPayload.Type<OpenInteriorScreenPayload> OPEN_INTERIOR_SCREEN = REG.s2c("open_interior_screen", OpenInteriorScreenPayload.CODEC);

    /** UI 里点"应用" → C2S 提交内饰。 */
    public static final CustomPacketPayload.Type<SetTardisInteriorPayload> SET_INTERIOR = REG.c2s("set_interior", SetTardisInteriorPayload.CODEC);

    private static void handleSetInterior(SetTardisInteriorPayload p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        TardisData data = TardisManager.get(server, p.tardisId());
        if (data == null) return;
        boolean isOwner = player.getUUID().equals(data.owner());
        boolean isOp = player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
        if (!isOwner && !isOp) return;
        // 调用 GLM 的底层接口
        boolean success = TardisManager.requestInteriorChange(server, data, p.interiorId());
        if (!success) {
            // 失败反馈（可能是在飞行中、已经有更新在进行等）
            player.sendSystemMessage(Component.translatable("message.doctor_m.tardis.interior.change_denied")
                    .withStyle(ChatFormatting.RED));
        }
    }

    // ============================================================
    // 服务端处理
    // ============================================================

    private static void handleSetAppearance(SetTardisAppearancePayload p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        TardisData data = TardisManager.get(server, p.tardisId());
        if (data == null) return;
        boolean isOwner = player.getUUID().equals(data.owner());
        boolean isOp = player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
        if (!isOwner && !isOp) return;
        // 外观注册表是客户端资源包内容，服务端并非总有一份（专用服务器上可能为空）。
        // 若服务端知道这个 ID 就校验一次，避免把不存在的 ID 写进存档；
        // 不知道则放行 —— 渲染只发生在客户端，服务端不需要该资源。
        if (!TardisAppearanceRegistry.all().isEmpty() && TardisAppearanceRegistry.get(p.appearanceId()) == null) {
            return;
        }
        data.setAppearanceId(p.appearanceId());
        TardisManager.getRegistry(server).setDirty();
        TardisManager.syncDoorAppearance(server, data);
    }

    private static void handleSyncConsoleControls(SyncConsoleControlsPayload p, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        BlockEntity be = level.getBlockEntity(p.consolePos());
        if (!(be instanceof TardisConsoleBlockEntity console)) {
            // 方块可能已被拆、或者客户端发得比方块加载早 —— 静默忽略
            return;
        }
        console.applyClientControls(p.entries());
    }

    /** RWF 调档：只认骑在 RWF 上的玩家；稳定器封顶/满档加不上去 → 封顶提示。 */
    private static void handleRwfThrottle(SetRwfThrottlePayload p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return; // 只认骑在 RWF 上的调档
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return;
        int before = data.throttle();
        int after = RwfManager.adjustThrottle(server, data, p.delta());
        if (after != before) {
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.throttle_tier", after));
        } else if (p.delta() > 0 && RwfManager.isStabilizerCapped(data)) {
            // 想加档被稳定器拦下 → 封顶提示（杆推到头不提示，那是物理上限）
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.throttle_capped", after));
        }
    }

    /** ★ RWF 稳定器开关：只认骑在 RWF 上的玩家；开 → 油门若超封顶档当场压回。 */
    private static void handleRwfStabilizerToggle(ToggleRwfStabilizerPayload p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return; // 只认骑在 RWF 上的开关
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return;
        boolean active = RwfManager.toggleStabilizer(server, data);
        player.sendOverlayMessage(Component.translatable(
                active ? "message.doctor_m.rwf.stabilizer_on" : "message.doctor_m.rwf.stabilizer_off"));
    }

    /** RWF 调手刹：只认骑在 RWF 上的玩家；稳定器锁着松不开 → 复用手刹自己的金色提示 key。 */
    private static void handleRwfHandbrake(SetRwfHandbrakePayload p, ServerPlayer player) {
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

    /** 自动巡航键：开着 → 取消；没开 → 回 UI（带当前位置）。 */
    private static void handleAutopilotKey(AutopilotKeyPayload p, ServerPlayer player) {
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return;
        if (entity.isAutopilotActive()) {
            RwfManager.cancelAutopilot(entity, player, "message.doctor_m.rwf.autopilot.cancelled");
            return;
        }
        ServerPlayNetworking.send(player, new OpenAutopilotScreenPayload(entity.getX(), entity.getZ())); // ★ 照你们"打开外观 UI"那句发包的写法，有 mosslib 的 send 就换它
    }

    /** UI 提交目的地：还在 RWF 上才认；世界边界外不接。 */
    private static void handleSetAutopilot(SetAutopilotPayload p, ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        if (!(player.getVehicle() instanceof RwfTardisEntity entity)) return; // UI 开着的时候下了坐骑
        if (player.level() instanceof ServerLevel sl && !sl.getWorldBorder().isWithinBounds(p.x(), p.z())) {
            player.sendSystemMessage(Component.translatable("message.doctor_m.rwf.autopilot.out_of_border").withStyle(ChatFormatting.RED));
            return;
        }
        RwfManager.beginAutopilot(server, entity, player, p.x(), p.z());
    }

    /** 半去物质化开关：只认骑在 RWF 上的人。 */
    private static void handleTogglePhasing(TogglePhasingPayload p, ServerPlayer player) {
        if (player.getVehicle() instanceof RwfTardisEntity entity)
            RwfManager.togglePhasing(entity, player);
    }
}