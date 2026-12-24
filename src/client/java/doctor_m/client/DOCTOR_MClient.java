package doctor_m.client;

import com.mojang.blaze3d.platform.InputConstants;
import doctor_m.client.gui.pip.GuiBedrockModelRenderer;
import doctor_m.client.network.DMClientNetwork;
import doctor_m.client.tardis.RwfLoopSound;
import doctor_m.client.tardis.render.FallingTardisExteriorRenderer;
import doctor_m.client.tardis.stp.StpClientState;
import doctor_m.client.tardis.appearance.TardisAppearancePlugin;
import doctor_m.client.tardis.console.ConsoleAnimationController;
import doctor_m.client.tardis.console.ConsoleControlClient;
import doctor_m.client.tardis.console.TardisConsoleLoader;
import doctor_m.client.tardis.portal.PortalViewManager;
import doctor_m.client.tardis.render.ConsoleControlRenderer;
import doctor_m.client.tardis.render.TardisConsoleRenderer;
import doctor_m.client.tardis.render.TardisDoorRenderer;
import doctor_m.register.DMBlockEntities;
import doctor_m.register.DMEntityTypes;
import doctor_m.tardis.entities.FallingTardisExteriorEntity;
import doctor_m.tardis.entities.RwfTardisEntity;
import doctor_m.tardis.stp.StpConfig;
import doctor_m.tardis.stp.StpPackets;
import mosslib.api.ClientHandlers;
import mosslib.core.bedrock.BedrockCache;
import mosslib.core.bedrock.command.BedrockDebugCommand;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderers;
import net.minecraft.client.renderer.entity.EntityRenderers;
import net.minecraft.resources.Identifier;

public class DOCTOR_MClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {

        BedrockCache.register(Identifier.fromNamespaceAndPath("doctor_m", "bedrock"));

        TardisAppearancePlugin.register();
        TardisConsoleLoader.register();
        PortalViewManager.register();
        BedrockDebugCommand.register();
        DMClientNetwork.register();
        ConsoleControlClient.register();
        DMClientKeys.register();

        EntityRenderers.register(DMEntityTypes.FALLING_TARDIS,
                ctx -> new FallingTardisExteriorRenderer<FallingTardisExteriorEntity>(ctx));
        EntityRenderers.register(DMEntityTypes.RWF_TARDIS,
                ctx -> new FallingTardisExteriorRenderer<RwfTardisEntity>(ctx));

        EntityRenderers.register(DMEntityTypes.CONSOLE_CONTROL, ConsoleControlRenderer::new);

        PictureInPictureRendererRegistry.register(ctx -> new GuiBedrockModelRenderer());

        BlockEntityRenderers.register(DMBlockEntities.TARDIS_DOOR, TardisDoorRenderer::new);
        BlockEntityRenderers.register(DMBlockEntities.TARDIS_CONSOLE, TardisConsoleRenderer::new);

        ClientHandlers.handle(StpPackets.PREPARE_S2C, StpClientState::onPrepare);
        ClientHandlers.handle(StpPackets.ENTITIES_S2C, StpClientState::onEntitySnapshot);
        ClientHandlers.handle(StpPackets.CHUNK_S2C,    StpClientState::onChunkData);
        ClientHandlers.handle(StpPackets.DELTA_S2C,    StpClientState::onEntityDelta);

        ClientTickEvents.END_CLIENT_TICK.register(client -> RwfLoopSound.manage(client));

        RwfTardisEntity.clientTickHook = entity -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.player.getVehicle() != entity) return;
            Options o = mc.options;
            boolean ctrl = InputConstants.isKeyDown(InputConstants.KEY_LCONTROL)
                    || InputConstants.isKeyDown(InputConstants.KEY_RCONTROL);
            entity.setInput(o.keyUp.isDown(), o.keyDown.isDown(), o.keyLeft.isDown(),
                    o.keyRight.isDown(), o.keyJump.isDown(), o.keyShift.isDown(), ctrl);
        };

        //DMN的按键们
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            boolean up = DMClientKeys.RWF_THROTTLE_UP.consumeClick();
            boolean down = DMClientKeys.RWF_THROTTLE_DOWN.consumeClick();
            boolean stab = DMClientKeys.RWF_STABILIZER_TOGGLE.consumeClick();
            boolean tighten = DMClientKeys.RWF_HANDBRAKE_TIGHTEN.consumeClick();
            boolean loosen = DMClientKeys.RWF_HANDBRAKE_LOOSEN.consumeClick();
            boolean auto = DMClientKeys.RWF_AUTOPILOT.consumeClick();
            boolean phase = DMClientKeys.RWF_PHASE.consumeClick();

            if (client.player != null && client.player.getVehicle() instanceof RwfTardisEntity) {
                if (up) DMClientNetwork.sendRwfThrottle(1);
                else if (down) DMClientNetwork.sendRwfThrottle(-1);
                if (stab) DMClientNetwork.sendRwfStabilizerToggle();
                if (tighten) DMClientNetwork.sendRwfHandbrake(1);
                if (auto) DMClientNetwork.sendAutopilotKey();
                if (phase) DMClientNetwork.sendTogglePhasing();
                else if (loosen) DMClientNetwork.sendRwfHandbrake(-1);
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            try {
                StpClientState.tickShadowWorld();
            } catch (Throwable t) {
                StpConfig.warn("shadow ticker crashed: {}", t.toString());
            }
        });

        // 区块写入节流：把一次维度切换涌来的几百个区块摊到多帧上写。
        ClientTickEvents.END_CLIENT_TICK
                .register(client -> StpClientState.tick());

        // 控件动画索引：每 tick 重建一次，避免每帧遍历全世界实体。
        ClientTickEvents.END_CLIENT_TICK
                .register(client -> ConsoleAnimationController.tick(client));

        ClientPlayConnectionEvents.DISCONNECT.register(
                (handler, client) -> StpClientState.clear());
	}
}