package doctor_m.block.entity;

import doctor_m.register.DMBlockEntities;
import doctor_m.tardis.flight.TardisFadeTracks;
import doctor_m.tardis.stp.StpDirtyTracked;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import java.util.UUID;

public class TardisDoorBlockEntity extends BlockEntity {

    private Identifier appearanceId = null;
    private UUID tardisId = null;
    private boolean open = false;
    private boolean exterior = false;

    private BlockPos counterpartPos = null;
    private Direction counterpartFacing = Direction.NORTH;
    private Identifier counterpartDim = null;

    private int fadeTicks = 0;
    private int fadeDuration = 0;
    private boolean fadeOut = false;

    public TardisDoorBlockEntity(BlockPos pos, BlockState state) {
        super(DMBlockEntities.TARDIS_DOOR, pos, state);
    }

    // ★ 新增：通知 STP 当前区块已改变，强制预加载池重发这个区块，解决画面不刷新
    private void notifyStp() {
        if (level != null && !level.isClientSide()) {
            var chunk = level.getChunkAt(getBlockPos());
            if (chunk instanceof StpDirtyTracked dirty) {
                dirty.stp$markModified();
            }
        }
    }

    // ---- getter / setter ----

    public Identifier getAppearance() {
        return appearanceId;
    }

    public void setAppearance(Identifier id) {
        if (id == null ? appearanceId == null : id.equals(appearanceId)) return;
        this.appearanceId = id;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public UUID getTardisId() {
        return tardisId;
    }

    public void setTardisId(UUID id) {
        if (id == null ? tardisId == null : id.equals(tardisId)) return;
        this.tardisId = id;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public boolean isOpen() {
        return open;
    }

    public void setOpen(boolean v) {
        if (this.open == v) return;
        this.open = v;
        setChanged();
        syncToClient();
        notifyStp(); // ★ 核心修复：开关门立刻通知 STP
    }

    public boolean isExterior() {
        return exterior;
    }

    public void setExterior(boolean v) {
        if (this.exterior == v) return;
        this.exterior = v;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public void setCounterpart(BlockPos pos, Direction facing, Identifier dimension) {
        boolean same = (pos == null ? counterpartPos == null : pos.equals(counterpartPos))
                && facing == counterpartFacing
                && (dimension == null ? counterpartDim == null : dimension.equals(counterpartDim));
        if (same) return;
        this.counterpartPos = pos == null ? null : pos.immutable();
        this.counterpartFacing = facing == null ? Direction.NORTH : facing;
        this.counterpartDim = dimension;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public BlockPos getCounterpartPos() {
        return counterpartPos;
    }

    public Direction getCounterpartFacing() {
        return counterpartFacing;
    }

    public Identifier getCounterpartDim() {
        return counterpartDim;
    }

    // ---- 淡入淡出 ----

    public int getFadeTicks() {
        return fadeTicks;
    }

    public float getFadeAlpha() {
        if (fadeDuration <= 0) return 1f;
        if (fadeTicks <= 0) return fadeOut ? 0f : 1f;
        int elapsed = fadeDuration - fadeTicks;
        return fadeOut ? TardisFadeTracks.dematAlpha(elapsed) : TardisFadeTracks.matAlpha(elapsed);
    }

    public void startFadeOut() {
        this.fadeOut = true;
        this.fadeDuration = TardisFadeTracks.DEMAT_DURATION_TICKS;
        this.fadeTicks = this.fadeDuration;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public void startFadeIn() {
        this.fadeOut = false;
        this.fadeDuration = TardisFadeTracks.MAT_DURATION_TICKS;
        this.fadeTicks = this.fadeDuration;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public void clearFade() {
        this.fadeTicks = 0;
        this.fadeDuration = 0;
        this.fadeOut = false;
        setChanged();
        syncToClient();
        notifyStp();
    }

    public void clientTick() {
        if (fadeTicks > 0) {
            fadeTicks--;
        }
    }

    public void serverTick() {
        if (fadeTicks <= 0) return;
        fadeTicks--;
        if (fadeTicks == 0) {
            setChanged();
            notifyStp(); // 动画结束时通知同步最终状态
        }
    }

    // ---- NBT（存盘/同步） ----
    // 这部分不变，略过。
    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        if (appearanceId != null) output.putString("appearance", appearanceId.toString());
        if (tardisId != null) output.putString("tardis_id", tardisId.toString());
        output.putBoolean("open", open);
        output.putBoolean("exterior", exterior);
        if (counterpartPos != null) {
            output.putInt("counterpart_x", counterpartPos.getX());
            output.putInt("counterpart_y", counterpartPos.getY());
            output.putInt("counterpart_z", counterpartPos.getZ());
            output.putString("counterpart_facing", counterpartFacing.getName());
        }
        if (counterpartDim != null) {
            output.putString("counterpart_dim", counterpartDim.toString());
        }
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        String app = input.getStringOr("appearance", "");
        if (!app.isEmpty()) appearanceId = Identifier.tryParse(app);
        String tid = input.getStringOr("tardis_id", "");
        if (!tid.isEmpty()) {
            try {
                tardisId = UUID.fromString(tid);
            } catch (IllegalArgumentException ignored) {}
        }
        open = input.getBooleanOr("open", false);
        exterior = input.getBooleanOr("exterior", false);
        counterpartFacing = Direction.byName(input.getStringOr("counterpart_facing", "north"));
        if (counterpartFacing == null) counterpartFacing = Direction.NORTH;
        int cx = input.getIntOr("counterpart_x", Integer.MIN_VALUE);
        if (cx != Integer.MIN_VALUE) {
            counterpartPos = new BlockPos(
                    cx, input.getIntOr("counterpart_y", 0), input.getIntOr("counterpart_z", 0));
        } else {
            counterpartPos = null;
        }
        String cdim = input.getStringOr("counterpart_dim", "");
        counterpartDim = cdim.isEmpty() ? null : Identifier.tryParse(cdim);

        fadeTicks = input.getIntOr("fade_ticks", 0);
        fadeDuration = input.getIntOr("fade_duration", 0);
        fadeOut = input.getBooleanOr("fade_out", false);
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        if (appearanceId != null) tag.putString("appearance", appearanceId.toString());
        if (tardisId != null) tag.putString("tardis_id", tardisId.toString());
        tag.putBoolean("open", open);
        tag.putBoolean("exterior", exterior);
        if (counterpartPos != null) {
            tag.putInt("counterpart_x", counterpartPos.getX());
            tag.putInt("counterpart_y", counterpartPos.getY());
            tag.putInt("counterpart_z", counterpartPos.getZ());
            tag.putString("counterpart_facing", counterpartFacing.getName());
        }
        if (counterpartDim != null) {
            tag.putString("counterpart_dim", counterpartDim.toString());
        }
        tag.putInt("fade_ticks", fadeTicks);
        tag.putInt("fade_duration", fadeDuration);
        tag.putBoolean("fade_out", fadeOut);
        return tag;
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    private void syncToClient() {
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(getBlockPos(), getBlockState(), getBlockState(), 2);
        }
    }
}