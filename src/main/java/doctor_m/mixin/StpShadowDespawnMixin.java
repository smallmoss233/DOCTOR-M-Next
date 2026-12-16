package doctor_m.mixin;

import doctor_m.tardis.stp.StpShadowSync;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 影世界观战守卫：被跟踪维度的 Mob 不执行 despawn。
 *
 * <p>背景：暖机票据升级 FORCED（实体 tick 档）后影世界实体开始真正 tick，
 * vanilla 的距离 despawn 同步生效——checkDespawn 找【本维度】最近玩家，
 * 玩家在门外另一个维度 = 无穷远 → removeWhenFarAway 为 true 的生物
 * （僵尸等）直接 discard。「刚看见打架，僵尸一个个蒸发」的正主。
 *
 * <p>判定用 {@link StpShadowSync#isDimensionWatched}（「还有人要看 = 在用」
 * 的既有语义）：有人跟踪该维度 → 取消 despawn；跟踪摘除后规则照常，自然回收。
 * 范围是整维度——被观看窗口内该维度的 peaceful-despawn 同样暂停，
 * 无人观看后全部照常，自限。
 *
 * <p>只对 ServerLevel 生效（客户端 level 不参与）。
 * 方法名以 26.3 反编译为准，对不上改 @Inject 的 method 字符串即可。
 */
@Mixin(Mob.class)
public abstract class StpShadowDespawnMixin {

    @Inject(method = "checkDespawn", at = @At("HEAD"), cancellable = true)
    private void doctor_m$keepShadowMobs(CallbackInfo ci) {
        Level level = ((Mob) (Object) this).level();
        if (level instanceof ServerLevel sl && StpShadowSync.isDimensionWatched(sl.dimension())) {
            ci.cancel();
        }
    }
}