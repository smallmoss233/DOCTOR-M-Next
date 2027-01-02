package doctor_m;

import doctor_m.command.TardisCommand;
import doctor_m.network.DMNetwork;
import doctor_m.register.*;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisStatusBroadcaster;
import doctor_m.tardis.dimension.TardisDimensions;
import doctor_m.tardis.interior.TardisInteriorManager;
import doctor_m.tardis.stp.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricEntityDataRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static doctor_m.network.DMNetwork.WATCH_TARDIS_STATUS;

public class DOCTOR_M implements ModInitializer {

    public static final String MOD_ID = "doctor_m";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("DOCTOR M initializing...");

        DMBlocks.register();
        DMItems.register();
        DMCreativeTabs.register();
        DMBlockEntities.register();
        DMSounds.register();
        DMNetwork.register();
        DMEntityTypes.register();

        FabricEntityDataRegistry.register(
                Identifier.fromNamespaceAndPath("doctor_m", "tardis_payload"),
                DMEntityTypes.TARDIS_PAYLOAD_SERIALIZER);

        // 生命周期
        ServerTickEvents.END_SERVER_TICK.register(TardisManager::tickAll);
        ServerTickEvents.END_SERVER_TICK.register(TardisInteriorManager::tickClearInterior);

        TardisDimensions.init();

        // 命令
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> TardisCommand.register(dispatcher));

        StpPackets.register();
        ServerTickEvents.END_SERVER_TICK.register(StpTrigger::tick);

        // 玩家断线：丢弃尚未发完的区块队列，否则会一直对空连接发包
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            var id = handler.getPlayer().getUUID();
            StpChunkPump.onPlayerDisconnect(id);
            StpServerState.clearPlayer(id);
            StpShadowSync.clearPlayer(id);
            StpTrigger.forgetPlayer(id);
        });

        // C2S 区块请求
        ServerPlayNetworking.registerGlobalReceiver(
                StpPackets.CHUNK_REQUEST_C2S,
                (payload, context) -> context.server().execute(() -> {
                    MinecraftServer server = context.server();
                    ServerPlayer player = context.player();
                    ResourceKey<Level> dimKey = ResourceKey.create(Registries.DIMENSION, payload.dimensionId());
                    if (!StpShadowSync.isWatchedChunk(player, dimKey, payload.chunkX(), payload.chunkZ())) return;
                    ServerLevel level = server.getLevel(dimKey);
                    if (level == null) return;
                    StpManager.sendChunk(server, player, level, new ChunkPos(payload.chunkX(), payload.chunkZ()));
                })
        );

        ServerTickEvents.END_SERVER_TICK.register(TardisStatusBroadcaster::tick);

        LOGGER.info("DOCTOR M initialized.");
    }

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }
}