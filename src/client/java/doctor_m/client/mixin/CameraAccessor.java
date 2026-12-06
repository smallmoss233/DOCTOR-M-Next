package doctor_m.client.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Camera.class)
public interface CameraAccessor {

    /** final 字段，只读。不调 update()（它用窗口尺寸烤投影），
     *  拿实例自己 setupPerspective 成 FBO 宽高比 */
    @Accessor("projection")
    Projection doctor_m$getProjection();

    /** 剔除锥主路径写入点（extract 前）。字段非 final，无需 @Mutable——
     *  vanilla 自己在 prepareCullFrustum 里就重新赋值 */
    @Accessor("cullFrustum")
    void doctor_m$setCullFrustum(Frustum frustum);

    @Accessor("depthFar")
    void doctor_m$setDepthFar(float depthFar);

    /** getFluidInCamera() 首行 guard；不置 true 则 fogType 恒为 NONE */
    @Accessor("initialized")
    void doctor_m$setInitialized(boolean initialized);

    /** setPosition 是重载（DDD / Vec3），invoker 按描述符匹配这个三参版 */
    @Invoker("setPosition")
    void doctor_m$setPosition(double x, double y, double z);

    @Invoker("setRotation")
    void doctor_m$setRotation(float yRot, float xRot);
}