package doctor_m.client.mixin.accessor;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** ClientLevel 内部字段访问：预载/交接时重指向 extractor、替换区块缓存。 */
@Mixin(ClientLevel.class)
public interface ClientLevelAccessor {

    @Accessor("levelExtractor")
    LevelExtractor doctor_m$getLevelExtractor();

    /** final 字段的 setter 必须配 @Mutable 摘掉 ACC_FINAL，否则写入即 IllegalAccessError。 */
    @Mutable
    @Accessor("levelExtractor")
    void doctor_m$setLevelExtractor(LevelExtractor extractor);

    /** 同为 final 字段，@Mutable 理由同上。 */
    @Mutable
    @Accessor("chunkSource")
    void doctor_m$setChunkSource(ClientChunkCache cache);
}