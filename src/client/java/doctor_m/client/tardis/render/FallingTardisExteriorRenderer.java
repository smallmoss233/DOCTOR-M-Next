package doctor_m.client.tardis.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import doctor_m.block.AbstractTardisDoorBlock;
import doctor_m.block.entity.TardisDoorBlockEntity;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.entities.RwfTardisEntity;
import doctor_m.tardis.entities.TardisExteriorCarrier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * TARDIS 外壳实体渲染器——坠落实体和 RWF 共用（原坠落渲染器泛型化）。
 *
 * <p>不走 BER 的 extract（那条路需要 BE 带 level 算光照，假 BE 必 NPE）——
 * 自己造 {@link TardisDoorRenderState} 填好，直接喂给 {@link TardisDoorRenderer#submit}：
 * 模型解析/动画采样/RenderType/淡入全是 BER 的，零拷贝。
 *
 * <p>数据源是实体同步的 payload（客户端拿不到服务器 SavedData）——
 * 统一走 {@link TardisExteriorCarrier#doctor_m$payload()}，两个实体通吃。
 *
 * <p>RWF 专属姿态：自转 + 朝行进方向倾 + 摇晃/浮动。变换顺序铁律——
 * 倾角/摇晃在自转<b>外层</b>：方向固定指向行进方向，不跟着自转画圈；
 * 浮动平移在<b>最外层</b>：纯世界 Y。坠落实体全部恒 0。
 */
public class FallingTardisExteriorRenderer<T extends Entity & TardisExteriorCarrier>
        extends EntityRenderer<T, FallingTardisExteriorRenderer.State> {

    /** RWF 视觉：每 1.0 格/tick 速度对应的倾角（度）。正 = 机头压低。 */
    private static final float TILT_PER_SPEED = 8.0F;
    /** 倾角上限（度）。全速平飞 ~11°，俯冲/爬升叠加后封顶。 */
    private static final float MAX_TILT = 12.0F;

    /** 复用门渲染器：它的构造器参数没被用到，null 即可；只调它的 public submit */
    private final TardisDoorRenderer doorRenderer = new TardisDoorRenderer(null);

    /** 解析缓存：payload 只在 spawn/读档时 set 一次，引用不变 → 按引用比对，别每帧 loadCustomOnly */
    private final Map<Entity, Parsed> CACHE = new WeakHashMap<>();

    private record Parsed(CompoundTag payload, Identifier appearance, boolean open, Direction facing) {}

    public FallingTardisExteriorRenderer(EntityRendererProvider.Context ctx) {
        super(ctx);
    }

    @Override
    public State createRenderState() {
        return new State();
    }

    /** 实体自己的 state + 一个复用的门 state（每实体一个，别每帧 new） */
    public static final class State extends EntityRenderState {
        final TardisDoorRenderState door = new TardisDoorRenderState();
        boolean skip;      // 熄灭阶段：实体隐形挂在已恢复的方块里，不挡就穿模
        float yaw;        // RWF 航向旋转（坠落实体恒 0）
        float spin;        // RWF 自转累计角（度），坠落恒 0
        float pitch;       // RWF 朝行进方向倾角（度，正 = 机头压低），坠落恒 0
        float roll;        // RWF 摇晃角（度，绕行进轴），坠落恒 0
        float bob;         // RWF 上下浮动偏移（格，世界 Y），坠落恒 0
    }

    @Override
    public void extractRenderState(T e, State s, float partialTick) {
        super.extractRenderState(e, s, partialTick);
        s.skip = e.isInvisible();
        float alpha = 1.0f;
        if (e instanceof RwfTardisEntity rwf) {
            s.yaw = rwf.getYRot();
            s.spin = Mth.lerp(partialTick, rwf.prevSpinAngle, rwf.spinAngle);
            // 摇晃：sin 相位 × 振幅（悬停基础 + 急停窜高，实体侧已算好振幅）
            s.roll = Mth.sin(Mth.lerp(partialTick, rwf.prevSwayPhase, rwf.swayPhase) * Mth.DEG_TO_RAD) * rwf.wobbleAmp;
            // 悬浮上下浮动
            s.bob = Mth.sin(Mth.lerp(partialTick, rwf.prevBobPhase, rwf.bobPhase) * Mth.DEG_TO_RAD) * rwf.bobAmp;
            // 倾角：速度投到机头坐标系——前向分量压机头、垂直分量反向抵消
            // （爬升抬头、俯冲低头、倒车翘头）。旁观远端实体时 motion 为 0 → 不倾，正常。
            Vec3 v = rwf.getDeltaMovement();
            float yawRad = rwf.getYRot() * Mth.DEG_TO_RAD;
            float fwd = (float) (v.x * -Mth.sin(yawRad) + v.z * Mth.cos(yawRad));
            s.pitch = Mth.clamp((fwd - (float) v.y * 0.8F) * TILT_PER_SPEED, -MAX_TILT, MAX_TILT);
            // 半去物质化：50% 不透明度 ±5% 呼吸。复用 materialize 的 alpha 通道——
            // 门渲染器按 fadeAlpha<0.999 切半透明 RenderType，数值直接进顶点，没有附带特效
            if (rwf.isPhasing()) alpha = 0.45f + 0.05f * Mth.sin((e.tickCount + partialTick) * 0.15F);
        } else {
            s.yaw = 0.0f;
            s.spin = 0.0f;
            s.pitch = 0.0f;
            s.roll = 0.0f;
            s.bob = 0.0f;
        }
        CompoundTag payload = e.doctor_m$payload();
        Parsed p = CACHE.get(e);
        if (p == null || p.payload() != payload) {
            p = parse(payload);
            CACHE.put(e, p);
        }
        TardisDoorRenderState d = s.door;
        d.appearanceId = p.appearance();
        d.appearance = p.appearance() == null ? null : TardisAppearanceRegistry.get(p.appearance());
        d.exterior = true; // 渲染的就是外壳 → 用 app.exterior() 那套资产
        d.open = p.open();
        d.fadeAlpha = alpha; // 不是 materialize，不淡入；只有半去物质化时半透明
        d.facing = p.facing();
        d.renderThis = true; // 实体是整扇门，不是半块
        d.animTarget = p.open();
        d.animElapsedSec = 5.0f; // 定格：不播开关门动画
        d.lightCoords = s.lightCoords;
        // counterpartPos/Facing 故意不填：飞行中不渲染传送门视景——开着的门 = 门板敞开、能看穿
    }

    private static Parsed parse(CompoundTag payload) {
        BlockState lower = payload.read("lower_state", BlockState.CODEC)
                .orElse(Blocks.AIR.defaultBlockState());
        Direction facing = lower.getBlock() instanceof AbstractTardisDoorBlock
                ? lower.getValue(AbstractTardisDoorBlock.FACING) : Direction.NORTH;
        Identifier appearance = null;
        boolean open = false;
        CompoundTag beTag = payload.read("lower_be", CompoundTag.CODEC).orElse(null);
        if (beTag != null && !beTag.isEmpty()) {
            // 服务端用 saveCustomOnly 抓的 → loadCustomOnly 精确镜像
            TardisDoorBlockEntity be = new TardisDoorBlockEntity(BlockPos.ZERO, lower);
            be.loadCustomOnly(TagValueInput.create(
                    ProblemReporter.DISCARDING, Minecraft.getInstance().level.registryAccess(), beTag));
            appearance = be.getAppearance();
            open = be.isOpen();
        }
        return new Parsed(payload, appearance, open, facing);
    }

    @Override
    public void submit(State s, PoseStack pose, SubmitNodeCollector collector, CameraRenderState camera) {
        if (s.skip || s.door.appearance == null) return;
        pose.pushPose();
        pose.translate(0.0, s.bob, 0.0);                          // ★ 上下浮动：最外层
        if (s.yaw != 0.0f) pose.rotateDegrees(Axis.YP, -s.yaw);
        if (s.roll != 0.0f) pose.rotateDegrees(Axis.ZP, s.roll);   // ★ 摇晃：-yaw 之后 → 绕行进轴左右摆
        if (s.pitch != 0.0f) pose.rotateDegrees(Axis.XP, s.pitch); // 倾斜：方向固定指向行进方向
        if (s.spin != 0.0f) pose.rotateDegrees(Axis.YP, s.spin);   // 自转：最内层，绕自身中心竖轴
        pose.translate(-0.5, 0.0, -0.5);   // 箱底中心 → 实体原点
        doorRenderer.submit(s.door, pose, collector, camera);
        pose.popPose();
    }
}