package doctor_m.tardis.stp;

import io.netty.handler.codec.DecoderException;
import mosslib.core.api.PayloadRegistrar;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class StpPackets {

    private StpPackets() {}

    private static final PayloadRegistrar REG = new PayloadRegistrar("doctor_m");

    public static final CustomPacketPayload.Type<StpPrepareS2C> PREPARE_S2C =
            REG.s2c("stp_prepare", StpPrepareS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpChunkRequestC2S> CHUNK_REQUEST_C2S =
            REG.c2s("stp_chunk_req", StpChunkRequestC2S.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpChunkS2C> CHUNK_S2C =
            REG.s2c("stp_chunk", StpChunkS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpEntitiesS2C> ENTITIES_S2C =
            REG.s2c("stp_entities", StpEntitiesS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpEntityDeltaS2C> DELTA_S2C =
            REG.s2c("stp_delta", StpEntityDeltaS2C.STREAM_CODEC);

    public static void register() {
        REG.commit();
    }

    // ===== 网络边界上限：只加校验，不动线上格式 =====
    private static final int MAX_CHUNK_BYTES = 8 * 1024 * 1024;    // 区块包数据
    private static final int MAX_NBT_BYTES = 16 * 1024 * 1024;    // 实体快照 NBT
    private static final int MAX_DELTA_ENTRIES = 8192;             // 增量单包条目数
    private static final int MAX_DELTA_GONE = 8192;

    /** 读 VarInt 计数并校验范围，防止畸形长度触发客户端巨量分配。 */
    private static int readCount(RegistryFriendlyByteBuf buf, int max) {
        int n = buf.readVarInt();
        if (n < 0 || n > max) {
            throw new DecoderException("STP 非法列表长度: " + n + " (上限 " + max + ")");
        }
        return n;
    }

    /** javadoc 语义不变：dayTime / rainStrength 的设计理由见原注释，这里保持原样。 */
    public record StpPrepareS2C(
            UUID sessionId,
            Identifier dimensionId,
            Identifier dimensionTypeId,
            long biomeZoomSeed,
            int seaLevel,
            boolean enterNow,
            int preloadRadiusChunks,
            long dayTime,
            float rainStrength
    ) implements CustomPacketPayload {

        public static final StreamCodec<RegistryFriendlyByteBuf, StpPrepareS2C> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public StpPrepareS2C decode(RegistryFriendlyByteBuf buf) {
                return new StpPrepareS2C(
                        UUIDUtil.STREAM_CODEC.decode(buf),
                        Identifier.STREAM_CODEC.decode(buf),
                        Identifier.STREAM_CODEC.decode(buf),
                        buf.readVarLong(),
                        buf.readVarInt(),
                        buf.readBoolean(),
                        buf.readVarInt(),
                        buf.readVarLong(),
                        buf.readFloat());
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buf, StpPrepareS2C v) {
                UUIDUtil.STREAM_CODEC.encode(buf, v.sessionId());
                Identifier.STREAM_CODEC.encode(buf, v.dimensionId());
                Identifier.STREAM_CODEC.encode(buf, v.dimensionTypeId());
                buf.writeVarLong(v.biomeZoomSeed());
                buf.writeVarInt(v.seaLevel());
                buf.writeBoolean(v.enterNow());
                buf.writeVarInt(v.preloadRadiusChunks());
                buf.writeVarLong(v.dayTime());
                buf.writeFloat(v.rainStrength());
            }
        };

        @Override
        public Type<StpPrepareS2C> type() { return PREPARE_S2C; }
    }

    public record StpChunkRequestC2S(
            Identifier dimensionId,
            int chunkX,
            int chunkZ
    ) implements CustomPacketPayload {

        public static final StreamCodec<RegistryFriendlyByteBuf, StpChunkRequestC2S> STREAM_CODEC =
                StreamCodec.composite(
                        Identifier.STREAM_CODEC, StpChunkRequestC2S::dimensionId,
                        ByteBufCodecs.VAR_INT, StpChunkRequestC2S::chunkX,
                        ByteBufCodecs.VAR_INT, StpChunkRequestC2S::chunkZ,
                        StpChunkRequestC2S::new);

        @Override
        public Type<StpChunkRequestC2S> type() { return CHUNK_REQUEST_C2S; }
    }

    public record StpChunkS2C(
            Identifier dimensionId,
            int chunkX,
            int chunkZ,
            byte[] packetData
    ) implements CustomPacketPayload {

        public static final StreamCodec<RegistryFriendlyByteBuf, StpChunkS2C> STREAM_CODEC =
                StreamCodec.composite(
                        Identifier.STREAM_CODEC, StpChunkS2C::dimensionId,
                        ByteBufCodecs.VAR_INT, StpChunkS2C::chunkX,
                        ByteBufCodecs.VAR_INT, StpChunkS2C::chunkZ,
                        ByteBufCodecs.byteArray(MAX_CHUNK_BYTES), StpChunkS2C::packetData,
                        StpChunkS2C::new);

        @Override
        public Type<StpChunkS2C> type() { return CHUNK_S2C; }
    }

    /** javadoc 语义不变：根标签含 Entities / Players 两个列表，空列表也发。 */
    public record StpEntitiesS2C(
            Identifier dimensionId,
            byte[] nbtData
    ) implements CustomPacketPayload {

        public static final StreamCodec<RegistryFriendlyByteBuf, StpEntitiesS2C> STREAM_CODEC =
                StreamCodec.composite(
                        Identifier.STREAM_CODEC, StpEntitiesS2C::dimensionId,
                        ByteBufCodecs.byteArray(MAX_NBT_BYTES), StpEntitiesS2C::nbtData,
                        StpEntitiesS2C::new);

        @Override
        public Type<StpEntitiesS2C> type() { return ENTITIES_S2C; }
    }

    /**
     * javadoc 语义不变（flags v2、pendingDelta 回放、pose 消费方等见原注释）。
     * codec 线上格式零改动。
     */
    public record StpEntityDeltaS2C(
            Identifier dimensionId,
            List<Entry> entries,
            List<UUID> gone
    ) implements CustomPacketPayload {

        public static final byte FLAG_SPRINT = 1;  // 状态：疾跑（RemotePlayer 消费）
        public static final byte FLAG_SWING = 2;   // 事件：沿上一次挥手
        public static final byte FLAG_HURT = 4;    // 事件：沿上一次受伤
        public static final byte FLAG_DEAD = 8;    // 状态迁移：进入濒死（一次）

        public StpEntityDeltaS2C {
            entries = List.copyOf(entries);
            gone = List.copyOf(gone);
        }

        /** 单实体增量：绝对坐标 + 身体/头/俯仰 + 姿态序号 + 标志位。 */
        public record Entry(
                UUID uuid,
                float x, float y, float z,
                float bodyYaw, float headYaw, float pitch,
                byte pose, byte flags
        ) {
            // 9 参同样超出 composite 上限，手写；集中定义一次，外层编解码共用，天然对称
            public static final StreamCodec<RegistryFriendlyByteBuf, Entry> STREAM_CODEC = new StreamCodec<>() {
                @Override
                public Entry decode(RegistryFriendlyByteBuf buf) {
                    return new Entry(
                            UUIDUtil.STREAM_CODEC.decode(buf),
                            buf.readFloat(), buf.readFloat(), buf.readFloat(),
                            buf.readFloat(), buf.readFloat(), buf.readFloat(),
                            buf.readByte(), buf.readByte());
                }

                @Override
                public void encode(RegistryFriendlyByteBuf buf, Entry e) {
                    UUIDUtil.STREAM_CODEC.encode(buf, e.uuid());
                    buf.writeFloat(e.x()); buf.writeFloat(e.y()); buf.writeFloat(e.z());
                    buf.writeFloat(e.bodyYaw()); buf.writeFloat(e.headYaw()); buf.writeFloat(e.pitch());
                    buf.writeByte(e.pose()); buf.writeByte(e.flags());
                }
            };
        }

        public static final StreamCodec<RegistryFriendlyByteBuf, StpEntityDeltaS2C> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public StpEntityDeltaS2C decode(RegistryFriendlyByteBuf buf) {
                Identifier dim = Identifier.STREAM_CODEC.decode(buf);
                int n = readCount(buf, MAX_DELTA_ENTRIES);
                List<Entry> entries = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    entries.add(Entry.STREAM_CODEC.decode(buf));
                }
                int g = readCount(buf, MAX_DELTA_GONE);
                List<UUID> gone = new ArrayList<>(g);
                for (int i = 0; i < g; i++) {
                    gone.add(UUIDUtil.STREAM_CODEC.decode(buf));
                }
                return new StpEntityDeltaS2C(dim, entries, gone);
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buf, StpEntityDeltaS2C v) {
                Identifier.STREAM_CODEC.encode(buf, v.dimensionId());
                buf.writeVarInt(v.entries().size());
                for (Entry e : v.entries()) {
                    Entry.STREAM_CODEC.encode(buf, e);
                }
                buf.writeVarInt(v.gone().size());
                for (UUID id : v.gone()) {
                    UUIDUtil.STREAM_CODEC.encode(buf, id);
                }
            }
        };

        @Override
        public Type<StpEntityDeltaS2C> type() { return DELTA_S2C; }
    }
}