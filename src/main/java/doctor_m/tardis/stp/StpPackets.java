package doctor_m.tardis.stp;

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

    public static final CustomPacketPayload.Type<StpPrepareS2C> PREPARE_S2C = REG.s2c("stp_prepare", StpPrepareS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpChunkRequestC2S> CHUNK_REQUEST_C2S = REG.c2s("stp_chunk_req", StpChunkRequestC2S.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpChunkS2C> CHUNK_S2C = REG.s2c("stp_chunk", StpChunkS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpEntitiesS2C> ENTITIES_S2C = REG.s2c("stp_entities", StpEntitiesS2C.STREAM_CODEC);
    public static final CustomPacketPayload.Type<StpEntityDeltaS2C> DELTA_S2C = REG.s2c("stp_delta", StpEntityDeltaS2C.STREAM_CODEC);

    public static void register() {
        REG.commit();
    }

    /**
     * 服务端 → 客户端：准备进入目标维度。9 字段超出 composite 上限，手写 codec。
     *
     * <p><b>dayTime</b>：构造时刻<b>目标维度</b>的 tick 快照，-1 = 未同步。
     * lightmap 全局唯一、由玩家所在维度驱动——玩家站在 fixed_time 内饰里主
     * lightmap 恒正午，对侧天光恒亮；客户端拿它自行算昼夜压暗
     * （PortalViewManager.computeSkyFactor）。内饰 hasSkyLight=false，
     * 客户端直接短路不消费此值。
     *
     * <p><b>rainStrength</b>（本轮改动）：目标维度降雨强度，0=晴、1=暴雨。
     * 传服务端 {@code getRainLevel(1.0F)} <b>原值</b>而不是 isRaining 布尔——
     * rainLevel 自带 ~30s 淡入淡出，prepare 每 SYNC_INTERVAL 重发，天气同步
     * 免费搭车、零新增包，门里的雨跟着服务端渐显渐隐而不是瞬间开关。
     * 影世界没有天气包通道（ClientboundGameEventPacket 绑死主世界连接），
     * 这是天气进门的唯一自有链。雪/雷暴 v2。
     */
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
                        buf.readFloat()
                );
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
        public Type<? extends CustomPacketPayload> type() {
            return PREPARE_S2C;
        }
    }

    public record StpChunkRequestC2S(
            Identifier dimensionId,
            int chunkX,
            int chunkZ
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpChunkRequestC2S> STREAM_CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC,
                StpChunkRequestC2S::dimensionId,
                ByteBufCodecs.VAR_INT,
                StpChunkRequestC2S::chunkX,
                ByteBufCodecs.VAR_INT,
                StpChunkRequestC2S::chunkZ,
                StpChunkRequestC2S::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CHUNK_REQUEST_C2S;
        }
    }

    public record StpChunkS2C(
            Identifier dimensionId,
            int chunkX,
            int chunkZ,
            byte[] packetData
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpChunkS2C> STREAM_CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC,
                StpChunkS2C::dimensionId,
                ByteBufCodecs.VAR_INT,
                StpChunkS2C::chunkX,
                ByteBufCodecs.VAR_INT,
                StpChunkS2C::chunkZ,
                ByteBufCodecs.BYTE_ARRAY,
                StpChunkS2C::packetData,
                StpChunkS2C::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CHUNK_S2C;
        }
    }

    /**
     * 服务端 → 客户端：目标维度门周围一圈的实体快照（NBT）。
     *
     * <p>原版区块包不含实体——实体走独立 AddEntity 包族，且客户端 handler
     * 绑定当前连接的 level，无法用于预构建实例，所以走 NBT 路线：服务端
     * save 收集、客户端 loadEntitiesRecursive 在 prepared level 重建。NBT
     * 自带全部 synched data（盔甲架姿势/展示框物品/掉落物 stack/坐垫颜色）。
     *
     * <p>根标签含两个列表：<b>Entities</b>（普通实体，走工厂重建）与
     * <b>Players</b>（玩家完整 NBT——PLAYER 的工厂为 null，客户端手工构造
     * RemotePlayer 后 Entity.load 灌入）。
     *
     * <p>空列表也发：客户端按"清空旧实体"处理，保证实体全撤走能正确反映。
     */
    public record StpEntitiesS2C(
            Identifier dimensionId,
            byte[] nbtData
    ) implements CustomPacketPayload {
        public static final StreamCodec<RegistryFriendlyByteBuf, StpEntitiesS2C> STREAM_CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC,
                StpEntitiesS2C::dimensionId,
                ByteBufCodecs.BYTE_ARRAY,
                StpEntitiesS2C::nbtData,
                StpEntitiesS2C::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ENTITIES_S2C;
        }
    }

    /**
     * 服务端 → 客户端：影世界实体增量流（10Hz）。只含「动了 / 有事件」的实体
     * 与「消失」的 uuid，静止实体零字节。玩家与 Mob 同流——玩家的创建走快照
     * Players 列表，<b>驱动共用这条流</b>：lerpTo 写目标、原版 3-tick 插值
     * （由客户端 tickShadowWorld 的实体 tick 推进）把 10Hz 抹成逐帧平滑。
     *
     * <p><b>flags 语义（v2 战斗可见性）</b>：
     * bit0 {@link #FLAG_SPRINT SPRINT} = 状态位，随条目携带；
     * bit1 {@link #FLAG_SWING SWING} / bit2 {@link #FLAG_HURT HURT} = 事件位，
     * 只在事件<b>发生沿</b>上出现一次（服务端 StpDeltaStream 做沿检测并每拍
     * 回写状态位），客户端按一次性触发消费——红闪/挥击时长由影世界 tick
     * 自主递减，与服务端一致，不要当持续状态重复触发；
     * bit3 {@link #FLAG_DEAD DEAD} = 状态迁移：进入濒死（一次），驱动客户端
     * 倒地动画，尸体最终由 gone 列表收走。
     * codec 零改动——flags 字节早就在线上，v2 是纯语义升级，新旧包互通。
     *
     * <p>对未知 uuid 的增量进客户端 pendingDelta 积压、快照落地后回放
     * （丢弃 = 实体永远停在快照位置）。pose 只有 RemotePlayer 消费
     * （Mob 姿态客户端自算）；flags 的事件位全实体消费、SPRINT 位只有
     * RemotePlayer 消费（见 StpClientState.applyOneDelta / applyPlayerDelta）。
     * pose 是 Pose.ordinal()——收发两端同 jar，枚举序一致。
     */
    public record StpEntityDeltaS2C(
            Identifier dimensionId,
            List<Entry> entries,
            List<UUID> gone
    ) implements CustomPacketPayload {
        public static final byte FLAG_SPRINT = 1;   // 状态：疾跑（RemotePlayer 消费）
        public static final byte FLAG_SWING  = 2;  // 事件：自上一条目起挥了手（沿上一次）
        public static final byte FLAG_HURT   = 4;  // 事件：自上一条目起受了伤（沿上一次）
        public static final byte FLAG_DEAD   = 8;  // 状态迁移：进入濒死（一次），倒地驱动

        /** 单实体增量：绝对坐标 + 身体/头/俯仰 + 姿态序号 + 标志位（语义见外层 javadoc）。 */
        public record Entry(UUID uuid, float x, float y, float z, float bodyYaw, float headYaw, float pitch, byte pose, byte flags) {}

        public static final StreamCodec<RegistryFriendlyByteBuf, StpEntityDeltaS2C> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public StpEntityDeltaS2C decode(RegistryFriendlyByteBuf buf) {
                Identifier dim = Identifier.STREAM_CODEC.decode(buf);
                int n = buf.readVarInt();
                List<Entry> entries = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    entries.add(new Entry(
                            UUIDUtil.STREAM_CODEC.decode(buf),
                            buf.readFloat(),
                            buf.readFloat(),
                            buf.readFloat(),
                            buf.readFloat(),
                            buf.readFloat(),
                            buf.readFloat(),
                            buf.readByte(),
                            buf.readByte()));
                }
                int g = buf.readVarInt();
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
                    UUIDUtil.STREAM_CODEC.encode(buf, e.uuid());
                    buf.writeFloat(e.x());
                    buf.writeFloat(e.y());
                    buf.writeFloat(e.z());
                    buf.writeFloat(e.bodyYaw());
                    buf.writeFloat(e.headYaw());
                    buf.writeFloat(e.pitch());
                    buf.writeByte(e.pose());
                    buf.writeByte(e.flags());
                }
                buf.writeVarInt(v.gone().size());
                for (UUID id : v.gone()) {
                    UUIDUtil.STREAM_CODEC.encode(buf, id);
                }
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return DELTA_S2C;
        }
    }
}