package doctor_m.client.mixin;

import doctor_m.client.stp.StpClientState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {

    @Unique private boolean doctor_m$stpSwapped;
    @Unique private boolean doctor_m$playerLoadedSent;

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
        // 每个 respawn 开头重置一次，保证下一次 STP 交接仍会补发 player_loaded
        this.doctor_m$playerLoadedSent = false;

        ClientLevel prepared = StpClientState.consumePreparedLevel(dim);
        if (prepared == null) {
            return new ClientLevel(conn, levelData, dim, dimType, chunkRadius, simDist, extractor, isDebug, seed, seaLevel);
        }

        ((ClientLevelAccessor) prepared).doctor_m$setLevelExtractor(extractor);
        this.doctor_m$stpSwapped = true;
        return prepared;
    }

    @Redirect(method = "startWaitingForNewLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/Minecraft;setScreenAndShow(Lnet/minecraft/client/gui/screens/Screen;)V"))
    private void doctor_m$stpSkipLoading(Minecraft mc, Screen screen) {
        if (this.doctor_m$stpSwapped) return;
        mc.setScreenAndShow(screen);
    }


    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void doctor_m$stpAfterRespawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
        if (!this.doctor_m$stpSwapped) return;
        this.doctor_m$stpSwapped = false;

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return;

        // ★ 核心：对齐 PortalDimRenderContext 构造序列——先 setLevel 换绑
        //   （ViewArea/条目随新 level 重建），再 allChanged 全量标脏。
        //   没有 setLevel，allChanged 标的全是旧维度条目，等于空转。
        mc.levelExtractor.setLevel(level);
        mc.levelExtractor.allChanged();

        mc.levelRenderer.invalidateCompiledGeometry(
                level, mc.options, mc.gameRenderer.mainCamera(), mc.getBlockColors());
        ((LevelRendererAccessor) mc.levelRenderer).doctor_m$setSkyRenderer(null);

        // 跳过加载屏的 respawn，vanilla 的 player_loaded 发送点（屏幕关闭）不会走到，
        // 手动补发，否则服务端永远等 30s（防重：一个 respawn 只发一次）
        if (!this.doctor_m$playerLoadedSent) {
            this.doctor_m$playerLoadedSent = true;
            var conn = mc.getConnection();
            if (conn != null) {
                conn.send(new ServerboundPlayerLoadedPacket()); // 对照反编译确认类名，0x2C player_loaded
            }
        }

        // 原有的周边标脏循环保留
        BlockPos pp = mc.player.blockPosition();
        int pcx = pp.getX() >> 4, pcz = pp.getZ() >> 4;
        int minY = level.getMinSectionY(), maxY = level.getMaxSectionY();
        for (int dx = -8; dx <= 8; dx++) {
            for (int dz = -8; dz <= 8; dz++) {
                int cx = pcx + dx, cz = pcz + dz;
                if (level.getChunkSource().getChunk(cx, cz, false) == null) continue;
                level.setSectionRangeDirty(cx, minY, cz, cx, maxY, cz);
            }
        }
    }
}