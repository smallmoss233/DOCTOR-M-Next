package doctor_m.client.mixin;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

/**
 * 只做一件事：剥掉 ClientLevel.chunkSource 的 final 标记。
 * JVM 26 起字节码校验强制「final 实例字段只能在 <init> 里写」，
 * @Accessor setter 直写会抛 IllegalAccessError（11:56 崩溃实锤）。
 * @Mutable 在类变换期移除目标字段的 ACC_FINAL，写操作随之合法。
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {

    @Mutable
    @Final
    @Shadow
    private ClientChunkCache chunkSource;
}
