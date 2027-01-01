package doctor_m.block.entity;

import doctor_m.block.TardisConsoleBlock;
import doctor_m.network.DMPayloads;
import doctor_m.register.DMBlockEntities;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.Click.ConsoleControlSync;
import doctor_m.tardis.entities.ConsoleControlEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 控制台方块实体。控件几何只在客户端资源包里，服务端拿不到——
 * 控件的 AABB 与配置由客户端算好后经 {@link DMPayloads.SyncConsoleControls} 发来。
 * 客户端发送逻辑经 {@link ClientSender} 注入：服务端 classpath 上没有客户端类，直接引用会 NoClassDefFoundError。
 */
public class TardisConsoleBlockEntity extends BlockEntity {

    public static final Identifier DEFAULT_APPEARANCE = Identifier.fromNamespaceAndPath("doctor_m", "classic_console");

    private Identifier appearanceId = DEFAULT_APPEARANCE;
    private UUID tardisId;

    /** 服务端：属于本 BE 的控件实体。 */
    private final List<ConsoleControlEntity> controls = new ArrayList<>();

    /** 客户端：上次发送的 FACING + appearanceId，用于判断是否重发。 */
    private Direction lastSentFacing = null;
    private Identifier lastSentAppearance = null;

    public TardisConsoleBlockEntity(BlockPos pos, BlockState state) {
        super(DMBlockEntities.TARDIS_CONSOLE, pos, state);
    }

    // ---- getter / setter ----

    public Identifier getAppearanceId() {
        return appearanceId;
    }

    public void setAppearanceId(Identifier id) {
        Identifier next = id == null ? DEFAULT_APPEARANCE : id;
        if (next.equals(appearanceId)) return;
        this.appearanceId = next;
        setChanged();
        syncToClient();
    }

    public UUID getTardisId() {
        return tardisId;
    }

    public void setTardisId(UUID id) {
        if (id == null ? tardisId == null : id.equals(tardisId)) return;
        this.tardisId = id;
        setChanged();
        syncToClient();
    }

    // ---- 客户端发送钩子（服务端永远为 null） ----

    @FunctionalInterface
    public interface ClientSender {
        void send(TardisConsoleBlockEntity be);
    }

    private static ClientSender clientSender = null;

    /** 客户端初始化时调一次；服务端从不注册。 */
    public static void setClientSender(ClientSender sender) {
        clientSender = sender;
    }

    public Direction getLastSentFacing() {
        return lastSentFacing;
    }

    public Identifier getLastSentAppearance() {
        return lastSentAppearance;
    }

    public void markSent(Direction facing, Identifier appearance) {
        this.lastSentFacing = facing;
        this.lastSentAppearance = appearance;
    }

    public Direction currentFacingPublic() {
        return currentFacing();
    }

    // ---- tick ----

    /** 客户端每 tick：FACING 或外观变了才重发控件列表。 */
    public void clientTick() {
        if (level == null || !level.isClientSide() || clientSender == null) return;
        Direction current = currentFacing();
        if (current == lastSentFacing && appearanceId.equals(lastSentAppearance)) return;
        lastSentFacing = current;
        lastSentAppearance = appearanceId;
        clientSender.send(this);
    }

    /**
     * 服务端每 tick：清理已移除的控件引用；兜底重绑 tardisId。
     * 判定是「与维度所属 TARDIS 不一致就重绑」而非「仅 null 才绑」——
     * 模板 NBT 里的旧 id 非空，只查 null 救不了存量存档。
     */
    public void serverTick() {
        if (level == null || level.isClientSide()) return;
        if (level instanceof ServerLevel sl) {
            UUID expected = TardisManager.tardisIdFromDimension(sl.dimension());
            if (expected != null && !expected.equals(tardisId)) {
                setTardisId(expected);
            }
        }
        controls.removeIf(ConsoleControlEntity::isRemoved);
    }

    /** 服务端：应用客户端发来的控件列表（对账逻辑在 {@link ConsoleControlSync#reconcile}）。 */
    public void applyClientControls(List<DMPayloads.SyncConsoleControls.Entry> entries) {
        if (level instanceof ServerLevel sl) {
            ConsoleControlSync.reconcile(sl, getBlockPos(), controls, entries);
        }
    }

    private Direction currentFacing() {
        BlockState s = getBlockState();
        return s.hasProperty(TardisConsoleBlock.FACING) ? s.getValue(TardisConsoleBlock.FACING) : Direction.NORTH;
    }

    // ---- NBT ----

    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        output.putString("appearance", appearanceId.toString());
        if (tardisId != null) output.putString("tardis_id", tardisId.toString());
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        String app = input.getStringOr("appearance", "");
        if (!app.isEmpty()) {
            Identifier parsed = Identifier.tryParse(app);
            if (parsed != null) appearanceId = parsed;
        }
        String tid = input.getStringOr("tardis_id", "");
        if (!tid.isEmpty()) {
            try {
                tardisId = UUID.fromString(tid);
            } catch (IllegalArgumentException ignored) {}
        }
    }

    // ---- 同步 ----

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        tag.putString("appearance", appearanceId.toString());
        if (tardisId != null) tag.putString("tardis_id", tardisId.toString());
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