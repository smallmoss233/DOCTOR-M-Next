package doctor_m.client.mixin;

import doctor_m.client.stp.StpClientState;
import doctor_m.stp.StpConfig;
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
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientPacketListener.class)
public class ClientPacketListenerMixin {

    /**
     * 唯一注入点：respawn 创建 ClientLevel 时把 prepared level 换进来。
     *
     * 加载屏不跳（doctor_m$stpSkipLoading 已删）：26.x 的传送完成 =
     * LevelLoadTracker 收齐区块 + 玩家 section 编译完成 → 关屏 →
     * 发 player_loaded → 服务端放行 → vanilla 完整重绑。
     * 跳屏会把这条链掐断，两次手工兜底均实测无法等效。
     * prepared 区块已在本地，tracker 一两 tick 完成，加载屏只是闪一下。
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

        ((ClientLevelAccessor) prepared).doctor_m$setChunkSource(new ClientChunkCache(prepared, chunkRadius));

        StpConfig.debug("STP handover: {} swapped in, extractor re-pointed, chunk source reset", dim.identifier());
        return prepared;
    }
}