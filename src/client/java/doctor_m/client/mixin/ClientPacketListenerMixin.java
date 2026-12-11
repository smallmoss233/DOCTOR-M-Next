package doctor_m.client.mixin;

import doctor_m.client.stp.StpClientState;
import doctor_m.stp.StpConfig;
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

@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {

    /**
     * HEAD 上膛：存在新鲜 STP 意图时提前打好跳屏标志 + viewCenter。
     * 必须在 HEAD——vanilla 在 handleRespawn 前半段经 startWaitingForNewLevel
     * 就开加载屏，在 NEW 注入点才上膛必慢一步（前两版实测教训）。
     * 完整交接门槛仍由 consumePreparedLevel 把关；误上膛由回退路径撤销。
     */
    @Inject(method = "handleRespawn", at = @At("HEAD"))
    private void doctor_m$stpArmOverlay(CallbackInfo ci) {
        StpClientState.armOverlayForPendingHandover();
    }

    /**
     * TAIL 兜底：同步流程结束仍无人消费（如走 update 分支：进方法时
     * LevelLoadingScreen 已开着）→ 立即作废，不留误吞玩家主动 UI 的窗口。
     */
    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void doctor_m$stpDiscardLeftoverFlag(CallbackInfo ci) {
        StpClientState.discardUnconsumedOverlaySkip();
    }

    /**
     * 注入点一：respawn 创建 ClientLevel 时把 prepared level 换进来。
     * 交接三件事（顺序敏感）：extractor 重指向 / chunkSource 重置 /
     * viewCenter 预上膛（防远坐标目的地 inRange 静默丢包）。
     */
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

    /**
     * 注入点二（无缝跳屏门）：startWaitingForNewLevel 的 else 分支
     * minecraft.setScreenAndShow(new LevelLoadingScreen(...)) —— 反编译实锤的
     * 唯一开屏点。前半段的 levelLoadTracker.startClientLoad 必须照跑
     * （tracker 完整链路 = ready 才发 player_loaded），所以只吞这一行，
     * 绝不 cancel 整个方法。handleLogin 同走本方法，但标志只在 STP respawn
     * 的 HEAD 上膛，登录路径天然不受影响。
     */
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