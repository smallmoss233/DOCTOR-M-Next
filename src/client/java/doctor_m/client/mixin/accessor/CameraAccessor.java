package doctor_m.client.mixin.accessor;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 门户相机：读写 Camera 内部状态，供离屏渲染按 FBO 尺寸自行配置。 */
@Mixin(Camera.class)
public interface CameraAccessor {

    /** 投影实例（只读）。门户上下文拿它自行 setupPerspective 成 FBO 宽高比，不走 update()（那个按窗口尺寸烤）。 */
    @Accessor("projection")
    Projection doctor_m$getProjection();

    /** 剔除锥。字段非 final，vanilla 自己在 prepareCullFrustum 里也会重新赋值。 */
    @Accessor("cullFrustum")
    void doctor_m$setCullFrustum(Frustum frustum);

    @Accessor("depthFar")
    void doctor_m$setDepthFar(float depthFar);

    /** getFluidInCamera() 的首行 guard；不置 true 则 fogType 恒为 NONE。 */
    @Accessor("initialized")
    void doctor_m$setInitialized(boolean initialized);

    /** setPosition 为重载（DDD/Vec3），invoker 按描述符匹配三参版。 */
    @Invoker("setPosition")
    void doctor_m$setPosition(double x, double y, double z);

    @Invoker("setRotation")
    void doctor_m$setRotation(float yRot, float xRot);
}