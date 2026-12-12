package doctor_m.client.tardis.render;

import com.mojang.blaze3d.vertex.PoseStack;
import doctor_m.block.AbstractTardisDoorBlock;
import doctor_m.block.entity.TardisDoorBlockEntity;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.entities.FallingTardisExteriorEntity;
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
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * 坠落中的 TARDIS 外壳渲染器。
 *
 * <p>不走 BER 的 extract（那条路需要 BE 带 level 算光照，假 BE 必 NPE）——
 * 自己造 {@link TardisDoorRenderState} 填好，直接喂给 {@link TardisDoorRenderer#submit}：
 * 模型解析/动画采样/RenderType/淡入全是 BER 的，零拷贝。
 *
 * <p>数据源是实体同步的 payload（客户端拿不到服务器 SavedData）：
 * 外观/开门态从里面的 BE NBT 用你们自己的 loadAdditional 读出来——不用猜键名。
 */
public class FallingTardisExteriorRenderer extends EntityRenderer<FallingTardisExteriorEntity, FallingTardisExteriorRenderer.State> {

    /** 复用门渲染器：它的构造器参数没被用到，null 即可；只调它的 public submit */
    private final TardisDoorRenderer doorRenderer = new TardisDoorRenderer(null);

    /** 解析缓存：payload 只在 spawn/读档时 set 一次，引用不变 → 按引用比对，别每帧 loadCustomOnly */
    private final Map<FallingTardisExteriorEntity, Parsed> CACHE = new WeakHashMap<>();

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
        boolean skip;   // ★ 熄灭阶段：实体隐形挂在已恢复的方块里，26.x 基类不会自动跳过隐形实体——不挡就穿模
    }

    @Override
    public void extractRenderState(FallingTardisExteriorEntity e, State s, float partialTick) {
        super.extractRenderState(e, s, partialTick);   // 位置/lightCoords/阴影 默认值
        s.skip = e.isInvisible();                       // ★ 3/3：熄灭阶段 setInvisible(true) → 这里跟着不画

        CompoundTag payload = e.getEntityData().get(FallingTardisExteriorEntity.DATA_PAYLOAD);
        Parsed p = CACHE.get(e);
        if (p == null || p.payload() != payload) {
            p = parse(payload);
            CACHE.put(e, p);
        }

        TardisDoorRenderState d = s.door;
        d.appearanceId = p.appearance();
        d.appearance = p.appearance() == null ? null : TardisAppearanceRegistry.get(p.appearance());
        d.exterior = true;          // 坠的就是外壳 → 用 app.exterior() 那套资产
        d.open = p.open();
        d.fadeAlpha = 1.0f;       // 不是 materialize，不淡入
        d.facing = p.facing();
        d.renderThis = true;       // 实体是整扇门，不是半块
        d.animTarget = p.open();
        d.animElapsedSec = 5.0f;   // 定格：抄 BER 里 ghost 的处理——坠落中不播开关门动画
        d.lightCoords = s.lightCoords;
        // counterpartPos/Facing 故意不填：PortalViewManager 跟踪要真 BE，
        // 坠落中不渲染传送门视景——开着的门 = 门板敞开、能看穿
    }

    private static Parsed parse(CompoundTag payload) {
        BlockState lower = payload.read("lower_state", BlockState.CODEC).orElse(Blocks.AIR.defaultBlockState());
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
        if (s.skip || s.door.appearance == null) return;   // ★ 2/3：隐形（熄灭阶段）或没外观 → 这帧不画
        pose.pushPose();
        pose.translate(-0.5, 0.0, -0.5);   // 实体原点 = 格子中心(+0.5, 底, +0.5)，门管线按 block-corner 画
        doorRenderer.submit(s.door, pose, collector, camera);   // ★ 整段复用 BER
        pose.popPose();
    }
}