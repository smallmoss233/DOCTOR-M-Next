package doctor_m.network;

import doctor_m.tardis.console.control.ControlConfig;
import doctor_m.tardis.console.control.ControlType;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.console.control.handler.TierMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 全部自定义 payload。Type 常量与注册在 {@link DMNetwork}。 */
public final class DMPayloads {
    private DMPayloads() {}

    // ===== C2S =====

    /** 应用外观。 */
    public record SetTardisAppearance(UUID tardisId, Identifier appearanceId) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, SetTardisAppearance> CODEC = StreamCodec.composite(
                UUIDUtil.STREAM_CODEC, SetTardisAppearance::tardisId,
                Identifier.STREAM_CODEC, SetTardisAppearance::appearanceId,
                SetTardisAppearance::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SET_APPEARANCE; }
    }

    /** 应用内饰。 */
    public record SetTardisInterior(UUID tardisId, Identifier interiorId) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, SetTardisInterior> CODEC = StreamCodec.composite(
                UUIDUtil.STREAM_CODEC, SetTardisInterior::tardisId,
                Identifier.STREAM_CODEC, SetTardisInterior::interiorId,
                SetTardisInterior::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SET_INTERIOR; }
    }

    /**
     * 上报控制台控件的世界 AABB 与配置。配置必须随包发送：
     * 专用服务器没有客户端资源包，拿不到控件配置。
     */
    public record SyncConsoleControls(BlockPos consolePos, List<Entry> entries) implements CustomPacketPayload {
        /** 单个控件：骨骼名 + 世界 AABB + 配置。animationId 可为 null。 */
        public record Entry(String boneName, AABB box, String typeId, int tiers, float duration, String tierMode, @Nullable String animationId) {
            /** 还原成服务端配置；类型未注册时返回 null。 */
            public @Nullable ControlConfig toConfig() {
                ControlType type = ControlTypes.byId(typeId);
                if (type == null) return null;
                TierMode mode;
                try {
                    mode = tierMode == null || tierMode.isBlank() ? type.defaultTierMode() : TierMode.valueOf(tierMode);
                } catch (IllegalArgumentException e) {
                    mode = type.defaultTierMode();
                }
                return new ControlConfig(type, tiers, duration, mode, animationId == null || animationId.isBlank() ? null : animationId);
            }
        }

        public static final StreamCodec<RegistryFriendlyByteBuf, SyncConsoleControls> CODEC =
                StreamCodec.of(SyncConsoleControls::write, SyncConsoleControls::read);

        private static void write(RegistryFriendlyByteBuf buf, SyncConsoleControls p) {
            buf.writeBlockPos(p.consolePos());
            buf.writeVarInt(p.entries().size());
            for (Entry e : p.entries()) {
                buf.writeUtf(e.boneName());
                buf.writeUtf(e.typeId() == null ? "" : e.typeId());
                buf.writeVarInt(e.tiers());
                buf.writeFloat(e.duration());
                buf.writeUtf(e.tierMode() == null ? "" : e.tierMode());
                buf.writeUtf(e.animationId() == null ? "" : e.animationId());
                AABB b = e.box();
                buf.writeDouble(b.minX);
                buf.writeDouble(b.minY);
                buf.writeDouble(b.minZ);
                buf.writeDouble(b.maxX);
                buf.writeDouble(b.maxY);
                buf.writeDouble(b.maxZ);
            }
        }

        private static SyncConsoleControls read(RegistryFriendlyByteBuf buf) {
            BlockPos pos = buf.readBlockPos();
            int n = buf.readVarInt();
            List<Entry> entries = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                String bone = buf.readUtf();
                String typeId = emptyToNull(buf.readUtf());
                int tiers = buf.readVarInt();
                float duration = buf.readFloat();
                String tierMode = emptyToNull(buf.readUtf());
                String animationId = emptyToNull(buf.readUtf());
                double minX = buf.readDouble();
                double minY = buf.readDouble();
                double minZ = buf.readDouble();
                double maxX = buf.readDouble();
                double maxY = buf.readDouble();
                double maxZ = buf.readDouble();
                entries.add(new Entry(bone, new AABB(minX, minY, minZ, maxX, maxY, maxZ), typeId, tiers, duration, tierMode, animationId));
            }
            return new SyncConsoleControls(pos, List.copyOf(entries));
        }

        private static @Nullable String emptyToNull(String s) {
            return s == null || s.isEmpty() ? null : s;
        }

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SYNC_CONSOLE_CONTROLS; }
    }

    /** 开屏/关屏心跳（C2S）：true = 开始推送，false = 停止。 */
    public record WatchTardisStatus(UUID tardisId, boolean watching) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, WatchTardisStatus> CODEC = StreamCodec.composite(
                UUIDUtil.STREAM_CODEC, WatchTardisStatus::tardisId,
                ByteBufCodecs.BOOL, WatchTardisStatus::watching,
                WatchTardisStatus::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.WATCH_TARDIS_STATUS; }
    }

    /** RWF 调油门档位，delta = ±1。 */
    public record SetRwfThrottle(int delta) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, SetRwfThrottle> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, SetRwfThrottle::delta,
                SetRwfThrottle::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SET_RWF_THROTTLE; }
    }

    /** RWF 调手刹档位，delta = +1 拉紧 / −1 松开。 */
    public record SetRwfHandbrake(int delta) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, SetRwfHandbrake> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, SetRwfHandbrake::delta,
                SetRwfHandbrake::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SET_RWF_HANDBRAKE; }
    }

    /** RWF 开关稳定器，无字段，服务端读当前状态取反。 */
    public record ToggleRwfStabilizer() implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, ToggleRwfStabilizer> CODEC =
                StreamCodec.unit(new ToggleRwfStabilizer());

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.TOGGLE_RWF_STABILIZER; }
    }

    /** 半去物质化开关（穿墙）。 */
    public record TogglePhasing() implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, TogglePhasing> CODEC =
                StreamCodec.unit(new TogglePhasing());

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.TOGGLE_RWF_PHASE; }
    }

    /** 按自动巡航键，服务端分流：没开 → 回 UI；开着 → 取消。 */
    public record AutopilotKey() implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, AutopilotKey> CODEC =
                StreamCodec.unit(new AutopilotKey());

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.AUTOPILOT_KEY; }
    }

    /** 设置巡航目的地，开始自动巡航。 */
    public record SetAutopilot(int x, int z) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, SetAutopilot> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, SetAutopilot::x,
                ByteBufCodecs.VAR_INT, SetAutopilot::z,
                SetAutopilot::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SET_AUTOPILOT; }
    }

    // ===== S2C =====

    /** 实时状态同步（S2C）：主页仪表盘，服务端每 5 tick 推给开着主页的玩家。 */
    public record SyncTardisStatus(UUID tardisId, ResourceKey<Level> dim, BlockPos pos,
                                   @Nullable ResourceKey<Level> destDim, @Nullable BlockPos destPos,
                                   float progress, String state,
                                   @Nullable Direction facing, @Nullable Direction facingTarget) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, SyncTardisStatus> CODEC =
                StreamCodec.of(SyncTardisStatus::write, SyncTardisStatus::read);

        private static void write(RegistryFriendlyByteBuf buf, SyncTardisStatus v) {
            UUIDUtil.STREAM_CODEC.encode(buf, v.tardisId());
            ResourceKey.streamCodec(Registries.DIMENSION).encode(buf, v.dim());
            BlockPos.STREAM_CODEC.encode(buf, v.pos());
            buf.writeBoolean(v.destDim() != null);
            if (v.destDim() != null) ResourceKey.streamCodec(Registries.DIMENSION).encode(buf, v.destDim());
            buf.writeBoolean(v.destPos() != null);
            if (v.destPos() != null) BlockPos.STREAM_CODEC.encode(buf, v.destPos());
            buf.writeFloat(v.progress());
            buf.writeUtf(v.state() == null ? "" : v.state());
            buf.writeBoolean(v.facing() != null);
            if (v.facing() != null) Direction.STREAM_CODEC.encode(buf, v.facing());
            buf.writeBoolean(v.facingTarget() != null);                                     // ★ 降落目标朝向
            if (v.facingTarget() != null) Direction.STREAM_CODEC.encode(buf, v.facingTarget());   // ★
        }

        private static SyncTardisStatus read(RegistryFriendlyByteBuf buf) {
            UUID id = UUIDUtil.STREAM_CODEC.decode(buf);
            ResourceKey<Level> dim = ResourceKey.streamCodec(Registries.DIMENSION).decode(buf);
            BlockPos pos = BlockPos.STREAM_CODEC.decode(buf);
            ResourceKey<Level> destDim = buf.readBoolean() ? ResourceKey.streamCodec(Registries.DIMENSION).decode(buf) : null;
            BlockPos destPos = buf.readBoolean() ? BlockPos.STREAM_CODEC.decode(buf) : null;
            float progress = buf.readFloat();
            String state = buf.readUtf();
            Direction facing = buf.readBoolean() ? Direction.STREAM_CODEC.decode(buf) : null;
            Direction facingTarget = buf.readBoolean() ? Direction.STREAM_CODEC.decode(buf) : null;   // ★
            return new SyncTardisStatus(id, dim, pos, destDim, destPos, progress, state, facing, facingTarget);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.SYNC_TARDIS_STATUS; }
    }

    /** 打开外观选择 UI。 */
    public record OpenAppearanceScreen(UUID tardisId, Identifier appearanceId) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, OpenAppearanceScreen> CODEC = StreamCodec.composite(
                UUIDUtil.STREAM_CODEC, OpenAppearanceScreen::tardisId,
                Identifier.STREAM_CODEC, OpenAppearanceScreen::appearanceId,
                OpenAppearanceScreen::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.OPEN_APPEARANCE_SCREEN; }
    }

    /** 打开内饰 UI。 */
    public record OpenInteriorScreen(UUID tardisId, Identifier currentInterior, List<Identifier> availableInteriors) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, OpenInteriorScreen> CODEC = StreamCodec.composite(
                UUIDUtil.STREAM_CODEC, OpenInteriorScreen::tardisId,
                Identifier.STREAM_CODEC, OpenInteriorScreen::currentInterior,
                Identifier.STREAM_CODEC.apply(ByteBufCodecs.list()), OpenInteriorScreen::availableInteriors,
                OpenInteriorScreen::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.OPEN_INTERIOR_SCREEN; }
    }

    /**
     * 打开控制台主页面（外观 / 内饰 / 自动巡航）。
     * ★ currentInterior 是服务端的真实当前内饰——UI 的「（已应用）」标记和初始选中项全靠它，
     * 以前客户端拿 availableInteriors.get(0) 瞎猜，猜错时"应用"会被服务端"与当前相同"静默弹回。
     */
    public record OpenControlScreen(UUID tardisId, @Nullable Identifier appearanceId, List<Identifier> availableInteriors, @Nullable Identifier currentInterior, double x, double z) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, OpenControlScreen> CODEC =
                StreamCodec.of(OpenControlScreen::write, OpenControlScreen::read);

        private static void write(RegistryFriendlyByteBuf buf, OpenControlScreen v) {
            UUIDUtil.STREAM_CODEC.encode(buf, v.tardisId());
            Identifier.STREAM_CODEC.encode(buf, v.appearanceId());
            buf.writeVarInt(v.availableInteriors().size());
            for (Identifier id : v.availableInteriors()) {
                Identifier.STREAM_CODEC.encode(buf, id);
            }
            buf.writeBoolean(v.currentInterior() != null);
            if (v.currentInterior() != null) {
                Identifier.STREAM_CODEC.encode(buf, v.currentInterior());
            }
            buf.writeDouble(v.x());
            buf.writeDouble(v.z());
        }

        private static OpenControlScreen read(RegistryFriendlyByteBuf buf) {
            UUID tardisId = UUIDUtil.STREAM_CODEC.decode(buf);
            Identifier appearanceId = Identifier.STREAM_CODEC.decode(buf);
            int n = buf.readVarInt();
            List<Identifier> interiors = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                interiors.add(Identifier.STREAM_CODEC.decode(buf));
            }
            Identifier currentInterior = buf.readBoolean() ? Identifier.STREAM_CODEC.decode(buf) : null;
            double x = buf.readDouble();
            double z = buf.readDouble();
            return new OpenControlScreen(tardisId, appearanceId, interiors, currentInterior, x, z);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.OPEN_CONTROL_SCREEN; }
    }

    /** 打开目的地 UI，x/z 为骑手当前位置（"~" 相对坐标的基准）。 */
    public record OpenAutopilotScreen(double x, double z) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, OpenAutopilotScreen> CODEC = StreamCodec.composite(
                ByteBufCodecs.DOUBLE, OpenAutopilotScreen::x,
                ByteBufCodecs.DOUBLE, OpenAutopilotScreen::z,
                OpenAutopilotScreen::new);

        @Override
        public Type<? extends CustomPacketPayload> type() { return DMNetwork.OPEN_AUTOPILOT_SCREEN; }
    }
}