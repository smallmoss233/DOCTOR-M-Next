package doctor_m.client.mixin.portal;

import doctor_m.client.mixin.accessor.ClientLevelAccessor;
import doctor_m.client.tardis.stp.StpClientState;
import doctor_m.tardis.stp.StpConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** STP 无缝交接的客户端注入点：respawn 时换入预载 level 并跳过加载屏。 */
@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {

    @Inject(method = "handleRespawn", at = @At("HEAD"))
    private void doctor_m$stpArmOverlay(CallbackInfo ci) {
        StpClientState.armOverlayForPendingHandover();
    }

    @Inject(method = "handleRespawn", at = @At("RETURN"))
    private void doctor_m$stpDiscardLeftoverFlag(CallbackInfo ci) {
        StpClientState.discardUnconsumedOverlaySkip();
    }

    @Redirect(
            method = "handleRespawn",
            at = @At(value = "NEW", target = "net/minecraft/client/multiplayer/ClientLevel")
    )
    private ClientLevel doctor_m$stpNewLevel(
            ClientPacketListener conn, ClientLevel.ClientLevelData levelData,
            ResourceKey<Level> dim, Holder<DimensionType> dimType,
            int chunkRadius, int simDist, LevelExtractor extractor,
            boolean isDebug, long seed, int seaLevel
    ) {
        ClientLevel prepared = StpClientState.consumePreparedLevel(dim);
        if (prepared == null) {
            return new ClientLevel(conn, levelData, dim, dimType, chunkRadius, simDist, extractor, isDebug, seed, seaLevel);
        }
        ((ClientLevelAccessor) prepared).doctor_m$setLevelExtractor(extractor);
        ClientChunkCache freshCache = new ClientChunkCache(prepared, chunkRadius);
        ((ClientLevelAccessor) prepared).doctor_m$setChunkSource(freshCache);
        long center = StpClientState.consumeHandoverCenter();
        if (center != 0) {
            freshCache.updateViewCenter((int) (center >> 32), (int) center);
        }
        // 关键调用点：一次成功的 STP 交接，只在这一处打日志
        StpConfig.debug("STP handover: {}", dim.identifier());
        return prepared;
    }

    @Redirect(
            method = "startWaitingForNewLevel",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/Minecraft;setScreenAndShow(Lnet/minecraft/client/gui/screens/Screen;)V")
    )
    private void doctor_m$stpSkipLoadingScreen(Minecraft mc, Screen screen) {
        if (StpClientState.consumeOverlaySkip()) {
            return;
        }
        mc.setScreenAndShow(screen);
    }
}