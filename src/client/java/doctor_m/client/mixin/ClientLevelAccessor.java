package doctor_m.client.mixin;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ClientLevel.class)
public interface ClientLevelAccessor {

    @Accessor("levelExtractor")
    LevelExtractor doctor_m$getLevelExtractor();

    /** levelExtractor 是 final 字段：@Accessor setter 必须配 @Mutable 摘掉 ACC_FINAL，
     *  否则首次调用即 IllegalAccessError（09:10 实锤——模板丢注解，旧文件原本有）。 */
    @Mutable
    @Accessor("levelExtractor")
    void doctor_m$setLevelExtractor(LevelExtractor extractor);

    /** 字段名对照反编译确认（26.3 ClientLevel 的区块缓存字段） */
    @Accessor("chunkSource")
    void doctor_m$setChunkSource(ClientChunkCache cache);
}