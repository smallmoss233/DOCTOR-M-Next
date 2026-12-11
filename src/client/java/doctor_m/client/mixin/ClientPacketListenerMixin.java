package doctor_m.client.mixin;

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

    /** 存在新鲜 STP 意图时上膛跳屏标志 + viewCenter。
     *  必须在 HEAD：vanilla 在本方法前半段就开加载屏，晚于开屏点的上膛必然失效。 */
    @Inject(method = "handleRespawn", at = @At("HEAD"))
    private void doctor_m$stpArmOverlay(CallbackInfo ci) {
        StpClientState.armOverlayForPendingHandover();
    }

    /** 方法退出时清掉未被消费的标志（如进了「加载屏已开着」的 update 分支），防误吞玩家主动打开的 UI。 */
    @Inject(method = "handleRespawn", at = @At("RETURN"))
    private void doctor_m$stpDiscardLeftoverFlag(CallbackInfo ci) {
        StpClientState.discardUnconsumedOverlaySkip();
    }

    /** 把 vanilla 新建 ClientLevel 替换为预载 level：重指向 extractor、重置区块缓存、预置 viewCenter。 */
    @Redirect(
            method = "handleRespawn",
            at = @At(value = "NEW", target = "net/minecraft/client/multiplayer/ClientLevel")
    )
    private ClientLevel doctor_m$stpNewLevel(
            ClientPacketListener conn,
            ClientLevel.ClientLevelData levelData,
            ResourceKey<Level> dim,
            Holder<DimensionType> dimType,
            int chunkRadius,
            int simDist,
            LevelExtractor extractor,
            boolean isDebug,
            long seed,
            int seaLevel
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

        StpConfig.debug("STP handover: {} swapped in; extractor re-pointed, chunk source reset, viewCenter armed",
                dim.identifier());
        return prepared;
    }

    /** 跳屏门：吞掉 startWaitingForNewLevel 里打开 LevelLoadingScreen 的一行。
     *  只拦这一行——同方法里的 levelLoadTracker.startClientLoad 必须照跑，链路断了 30s 超时会回来。 */
    @Redirect(
            method = "startWaitingForNewLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/Minecraft;setScreenAndShow(Lnet/minecraft/client/gui/screens/Screen;)V"
            )
    )
    private void doctor_m$stpSkipLoadingScreen(Minecraft mc, Screen screen) {
        if (StpClientState.consumeOverlaySkip()) {
            StpConfig.debug("STP: loading screen suppressed (startWaitingForNewLevel)");
            return;
        }
        mc.setScreenAndShow(screen);
    }
}