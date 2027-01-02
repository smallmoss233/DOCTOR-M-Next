package doctor_m.client.tardis.render;

import com.mojang.blaze3d.vertex.PoseStack;
import doctor_m.block.AbstractTardisDoorBlock;
import doctor_m.block.entity.TardisDoorBlockEntity;
import doctor_m.client.tardis.portal.PortalViewManager;
import doctor_m.tardis.appearance.TardisAppearance;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.appearance.TardisAsset;
import mosslib.core.bedrock.BedrockModelRef;
import mosslib.core.render.BedrockRenderPipeline;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

/**
 * 门渲染器。
 *
 * <p>动画状态键 = (维度, 坐标)，<b>不是</b> BE 实例：门户对侧维度的 prepared ClientLevel
 * 会被预加载池整体换血重建（全新 BE 实例），实例键的条目随旧实例消失 → 新实例首见
 * 撞上 settled 初值 → 门内那侧直接停在动画末帧。(维度, 坐标) 键跨实例存活，
 * 换血后动画时钟按真实经过时间继续走。键含维度，不同维度同坐标不串相位。
 * 回收靠 {@link #STATE_TTL_MS} 惰性清扫（BE 卸载后条目 10s 内消失）。
 */
public class TardisDoorRenderer implements BlockEntityRenderer<TardisDoorBlockEntity, TardisDoorRenderState> {

    private static final Direction MODEL_FACING = Direction.NORTH;

    private record DoorKey(ResourceKey<Level> dimension, BlockPos pos) {}

    private static final Map<DoorKey, AnimState> ANIM_STATES = new HashMap<>();
    private static long lastSweepMs;
    private static final long STATE_TTL_MS = 10_000L;

    private static final class AnimState {
        boolean lastOpen;
        long startNs;
        long lastSeenMs;
    }

    public TardisDoorRenderer(BlockEntityRendererProvider.Context ctx) {}

    @Override
    public TardisDoorRenderState createRenderState() {
        return new TardisDoorRenderState();
    }

    @Override
    public void extractRenderState(TardisDoorBlockEntity be, TardisDoorRenderState state, float partialTicks, Vec3 cameraPos, ModelFeatureRenderer.CrumblingOverlay breakProgress) {
        BlockEntityRenderer.super.extractRenderState(
                be, state, partialTicks, cameraPos, breakProgress);

        Identifier appId = be.getAppearance();
        state.appearanceId = appId;
        state.appearance = appId == null ? null : TardisAppearanceRegistry.get(appId);
        state.open = be.isOpen();
        state.exterior = be.isExterior();
        state.fadeAlpha = be.getFadeAlpha();
        state.counterpartPos = be.getCounterpartPos();
        state.counterpartFacing = be.getCounterpartFacing();

        BlockState s = be.getBlockState();
        if (s.getBlock() instanceof AbstractTardisDoorBlock) {
            state.facing = s.getValue(AbstractTardisDoorBlock.FACING);
            state.renderThis = s.getValue(AbstractTardisDoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER;
        }

        boolean isOpen = be.isOpen();
        if (isOpen && state.counterpartPos != null) {
            PortalViewManager.get().trackActiveDoor(be);
        }

        long nowNs = System.nanoTime();
        long nowMs = Util.getMillis();
        AnimState anim = null;
        Level beLevel = be.getLevel();
        if (beLevel != null) {
            DoorKey key = new DoorKey(beLevel.dimension(), be.getBlockPos());
            anim = ANIM_STATES.get(key);
            if (anim == null) {
                anim = new AnimState();
                // 首见 settled：长期处于当前状态的门不该突然播动画
                //（远处门、门户首开时对侧早已全开的门）。发生开/关沿时下面会重置。
                anim.startNs = nowNs - 5_000_000_000L;
                ANIM_STATES.put(key, anim);
            } else if (anim.lastOpen != isOpen) {
                // 沿对齐真实状态变化：开关动画从这里起播
                anim.startNs = nowNs;
            }
            anim.lastOpen = isOpen;
            anim.lastSeenMs = nowMs;
        }
        if (nowMs - lastSweepMs >= STATE_TTL_MS) {
            lastSweepMs = nowMs;
            ANIM_STATES.entrySet().removeIf(e -> nowMs - e.getValue().lastSeenMs > STATE_TTL_MS);
        }
        // 换血窗口的极端情况（新实例在沿之后才首见、沿未被任何实例观察到）落回 settled
        state.animElapsedSec = anim != null
                ? (nowNs - anim.startNs) / 1_000_000_000f
                : 5.0f;
        state.animTarget = isOpen;
    }

    @Override
    public void submit(TardisDoorRenderState state, PoseStack poseStack, SubmitNodeCollector collector, CameraRenderState camera) {
        if (!state.renderThis) return;
        submitDoorBody(state, poseStack, collector);
    }

    private void submitDoorBody(TardisDoorRenderState state, PoseStack poseStack, SubmitNodeCollector collector) {
        TardisAppearance app = state.appearance;
        if (app == null) return;
        TardisAsset asset = state.exterior ? app.exterior() : app.interior();
        if (!(asset instanceof TardisAsset.Bedrock b)) return;

        BedrockModelRef ref = BedrockRenderPipeline.resolve(b.geometry(), b.texture());
        if (ref == null) return;

        String animName = state.animTarget ? b.openAnimation() : b.closeAnimation();
        BedrockRenderPipeline.SampledAnim sa = BedrockRenderPipeline.sample(b.animation(), animName, state.animElapsedSec);

        RenderType rt = state.fadeAlpha < 0.999f
                ? RenderTypes.translucentMovingBlock()
                : RenderTypes.cutoutMovingBlock();
        BedrockRenderPipeline.render(
                poseStack,
                collector,
                ref,
                sa.anim(),
                sa.time(),
                state.facing,
                MODEL_FACING,
                b.offset().x,
                b.offset().y,
                b.offset().z,
                b.scale(),
                state.lightCoords,
                rt,
                state.fadeAlpha);
    }
}