package doctor_m.client;

import doctor_m.client.gui.pip.GuiBedrockModelRenderer;
import doctor_m.client.network.DMClientNetwork;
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
import doctor_m.tardis.stp.StpConfig;
import doctor_m.tardis.stp.StpPackets;
import mosslib.api.ClientHandlers;
import mosslib.core.bedrock.BedrockCache;
import mosslib.core.bedrock.command.BedrockDebugCommand;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;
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

        EntityRenderers.register(DMEntityTypes.FALLING_TARDIS, FallingTardisExteriorRenderer::new);

        EntityRenderers.register(DMEntityTypes.CONSOLE_CONTROL, ConsoleControlRenderer::new);

        PictureInPictureRendererRegistry.register(ctx -> new GuiBedrockModelRenderer());


        BlockEntityRenderers.register(DMBlockEntities.TARDIS_DOOR, TardisDoorRenderer::new);
        BlockEntityRenderers.register(DMBlockEntities.TARDIS_CONSOLE, TardisConsoleRenderer::new);

        ClientHandlers.handle(StpPackets.PREPARE_S2C, StpClientState::onPrepare);
        ClientHandlers.handle(StpPackets.ENTITIES_S2C, StpClientState::onEntitySnapshot);
        ClientHandlers.handle(StpPackets.CHUNK_S2C,    StpClientState::onChunkData);
        ClientHandlers.handle(StpPackets.DELTA_S2C,    StpClientState::onEntityDelta);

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