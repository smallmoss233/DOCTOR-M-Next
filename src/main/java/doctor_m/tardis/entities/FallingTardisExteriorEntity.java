package doctor_m.tardis.entities;

import com.mojang.serialization.Codec;
import doctor_m.DOCTOR_M;
import doctor_m.block.AbstractTardisDoorBlock;
import doctor_m.block.TardisExteriorBlock;
import doctor_m.register.DMEntityTypes;
import doctor_m.register.DMSounds;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

public class FallingTardisExteriorEntity extends Entity implements TardisExteriorCarrier {

    @Override
    public CompoundTag doctor_m$payload() {
        return this.getEntityData().get(DATA_PAYLOAD);
    }

    /** 客户端渲染 payload：状态 + BE NBT + UUID（客户端拿不到服务器 SavedData，全靠这包）。
     *  序列化器本体和注册都在 DMEntityTypes——注册时机归 mod init 管，Fabric 强制 */
    public static final EntityDataAccessor<CompoundTag> DATA_PAYLOAD =
            SynchedEntityData.defineId(FallingTardisExteriorEntity.class, DMEntityTypes.TARDIS_PAYLOAD_SERIALIZER);

    // ★ 再入/呼啸/冲击 档位
    private static final double FLAME_HEIGHT = 120.0;   // 坠落超过 → 再入火焰
    private static final double WHISTLE_HEIGHT = 60.0;  // 坠落超过 → 高速呼啸
    private static final double HEAVY_IMPACT = 90.0;     // 重冲击：爆炸粒子云
    private static final double MEDIUM_IMPACT = 30.0;    // 中冲击：音调略降

    private BlockState lowerState = Blocks.AIR.defaultBlockState();
    private BlockState upperState = Blocks.AIR.defaultBlockState();
    private CompoundTag lowerBeNbt = new CompoundTag();
    private CompoundTag upperBeNbt = new CompoundTag();
    private UUID tardisId;
    private boolean frozen;
    private int frozenTicks;

    // ★ 新增状态
    private double startY = Double.NaN;      // 起坠高度：火焰/呼啸/冲击全按它算。
    private int extinguishTicks;             // >0 = 落地熄灭阶段（隐形冒烟中）
    private ChunkPos forcedChunk;            // 强加载的区块（瞬态，不进 NBT——重载后 tick 里会重新强载）

    public FallingTardisExteriorEntity(EntityType<? extends FallingTardisExteriorEntity> type, Level level) {
        super(type, level);
        this.blocksBuilding = true;
    }

    @Override
    protected void defineSynchedData(SynchedEntityData.Builder builder) {
        builder.define(DATA_PAYLOAD, new CompoundTag());
    }

    /** 外壳不可伤害：受伤销毁 = 丢整个 TARDIS 入口。/kill 走 kill() 不经这里，冻结实体照样能清 */
    @Override
    public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
        return false;
    }

    // ---------------- 生成 ----------------

    public static void spawn(ServerLevel level, BlockPos lowerPos, BlockState lowerState, TardisData data) {
        if (lowerState.getValue(AbstractTardisDoorBlock.HALF) != DoubleBlockHalf.LOWER) return;
        BlockPos upperPos = lowerPos.above();
        BlockState upperState = level.getBlockState(upperPos);
        if (!(upperState.getBlock() instanceof TardisExteriorBlock)
                || upperState.getValue(AbstractTardisDoorBlock.HALF) != DoubleBlockHalf.UPPER) return;

        CompoundTag lowerBe = saveBeNbt(level, lowerPos);   // ★ 必须在清方块【之前】
        CompoundTag upperBe = saveBeNbt(level, upperPos);

        level.setBlock(upperPos, Blocks.AIR.defaultBlockState(), 3);
        level.setBlock(lowerPos, Blocks.AIR.defaultBlockState(), 3);

        FallingTardisExteriorEntity e = new FallingTardisExteriorEntity(DMEntityTypes.FALLING_TARDIS, level);
        e.setup(lowerState, upperState, lowerBe, upperBe, data != null ? data.id() : null);
        e.setPos(lowerPos.getX() + 0.5, lowerPos.getY(), lowerPos.getZ() + 0.5);
        e.startY = lowerPos.getY();   // ★ 起坠高度在出生点钉死
        e.forceChunkAt(level, ChunkPos.containing(lowerPos));   // ★ 功能1：起坠区块强载
        level.addFreshEntity(e);
    }

    /** 26.3 没有 saveWithComponents 了；saveCustomOnly(HolderLookup) 直接还 CompoundTag，
     *  只含 saveAdditional 的数据、不带 x/y/z（元数据在 saveWithFullMetadata 里）——正好是我们要的 */
    private static CompoundTag saveBeNbt(ServerLevel level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return new CompoundTag();
        return be.saveCustomOnly(level.registryAccess());
    }

    private void setup(BlockState lower, BlockState upper, CompoundTag lowerBe, CompoundTag upperBe, UUID id) {
        this.lowerState = lower; this.upperState = upper;
        this.lowerBeNbt = lowerBe; this.upperBeNbt = upperBe;
        this.tardisId = id;
        CompoundTag payload = new CompoundTag();
        payload.store("lower_state", BlockState.CODEC, lower);
        payload.store("upper_state", BlockState.CODEC, upper);
        payload.put("lower_be", lowerBe);
        payload.put("upper_be", upperBe);
        if (id != null) payload.store("tardis_id", UUIDUtil.CODEC, id);
        this.getEntityData().set(DATA_PAYLOAD, payload);
    }

    // ---------------- 物理 ----------------

    @Override
    public void tick() {
        // ★ 熄灭阶段：方块已恢复，实体隐形挂在原地冒烟，倒计时结束自毁
        if (this.extinguishTicks > 0) {
            tickExtinguish();
            return;
        }

        // ★ 物理两端都算（vanilla 落沙同款）：客户端本地模拟 + 渲染插值 = 丝滑下坠
        if (!this.frozen) {
            if (!this.isNoGravity()) {
                this.setDeltaMovement(this.getDeltaMovement().add(0.0, -0.04, 0.0));
            }
            this.move(MoverType.SELF, this.getDeltaMovement());
            this.setDeltaMovement(this.getDeltaMovement().scale(0.98));
        }

        // 以下纯服务端：落地 / 冻结 / 虚空保险 / 大气效果
        if (!(this.level() instanceof ServerLevel server)) return;

        if (Double.isNaN(this.startY)) this.startY = this.getY();  // 兜底（/summon 等野路子出生）

        followChunk(server);   // ★ 功能1：飞行途中跟着强载——跨区块坠落不因无人停摆

        if (this.frozen) {
            if (++this.frozenTicks % 40 == 0) this.tryLand(server);
            return;
        }
        if (this.onGround()) {
            this.setDeltaMovement(Vec3.ZERO);
            this.tryLand(server);
            return;
        }
        if (this.getY() < server.getMinY() - 8.0) {
            this.setDeltaMovement(Vec3.ZERO);
            this.setNoGravity(true);
            this.freeze("void");
            return;
        }

        // ★ 功能3：再入火焰——坠落超 FLAME_HEIGHT 格，外壳拖火
        double fallen = this.startY - this.getY();
        if (fallen >= FLAME_HEIGHT) {
            double x = this.getX(), y = this.getY(), z = this.getZ();
            if (this.random.nextFloat() < 0.4f) {
                server.sendParticles(ParticleTypes.FLAME,
                        x + (this.random.nextDouble() - 0.5) * 1.4,
                        y + this.random.nextDouble() * 2.0,
                        z + (this.random.nextDouble() - 0.5) * 1.4,
                        1, 0.0, 0.0, 0.0, 0.02);
            }
            if (this.tickCount % 4 == 0) {
                server.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE,
                        x, y + 1.5, z, 1, 0.2, 0.0, 0.2, 0.01);
            }
            if (this.random.nextFloat() < 0.05f) {
                server.sendParticles(ParticleTypes.DRIPPING_LAVA,   // 岩浆滴
                        x + (this.random.nextDouble() - 0.5) * 0.8, y + 0.5,
                        z + (this.random.nextDouble() - 0.5) * 0.8,
                        1, 0.0, 0.0, 0.0, 0.0);
            }
        }

        // ★ 功能4：高速呼啸——elytra 循环音每 20 tick 续一次，落地 stop 包掐断
        if (fallen >= WHISTLE_HEIGHT && this.tickCount % 20 == 0) {
            server.playSound(null, this.blockPosition(),
                    SoundEvents.ELYTRA_FLYING, SoundSource.NEUTRAL, 1.0f, 1.0f);
        }
    }

    /**
     * RWF 交棒：不从方块抓数据（方块早清了），直接收 payload 那套 + 初速度 + 起飞高度。
     * startY 传起飞时的原始高度——火焰/呼啸/冲击档位按全程坠落算。
     */
    public static @Nullable FallingTardisExteriorEntity spawnFromRwf(ServerLevel level, double x, double y, double z,
                                                                     Vec3 motion, float startY, CompoundTag payload) {
        BlockState lower = payload.read("lower_state", BlockState.CODEC).orElse(Blocks.AIR.defaultBlockState());
        BlockState upper = payload.read("upper_state", BlockState.CODEC).orElse(Blocks.AIR.defaultBlockState());
        CompoundTag lowerBe = payload.read("lower_be", CompoundTag.CODEC).orElseGet(CompoundTag::new);
        CompoundTag upperBe = payload.read("upper_be", CompoundTag.CODEC).orElseGet(CompoundTag::new);
        UUID id = payload.read("tardis_id", UUIDUtil.CODEC).orElse(null);
        FallingTardisExteriorEntity e = new FallingTardisExteriorEntity(DMEntityTypes.FALLING_TARDIS, level);
        e.setup(lower, upper, lowerBe, upperBe, id);
        e.setPos(x, y, z);
        e.setDeltaMovement(motion);
        e.startY = startY;   // ★ 起飞高度，不是当前高度
        e.forceChunkAt(level, ChunkPos.containing(e.blockPosition()));
        return level.addFreshEntity(e) ? e : null;
    }

    // ---------------- 熄灭阶段（功能6的火焰渐熄） ----------------

    private void tickExtinguish() {
        if (this.level() instanceof ServerLevel server && this.extinguishTicks % 5 == 0) {
            server.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE,
                    this.getX(), this.getY() + 1.2, this.getZ(),
                    2, 0.4, 0.1, 0.4, 0.02);
            server.sendParticles(ParticleTypes.SMOKE,
                    this.getX(), this.getY() + 1.0, this.getZ(),
                    2, 0.5, 0.1, 0.5, 0.01);
        }
        if (--this.extinguishTicks <= 0) {
            this.discard();
        }
    }

    // ---------------- 落地 ----------------

    private void tryLand(ServerLevel level) {
        BlockPos lowerPos = this.blockPosition();
        BlockPos upperPos = lowerPos.above();

        // ★ 悬空闸门：两格都放得下、脚下却没有碰撞体积 → 这不是落点。
        //   直接 return：下一 tick 物理照常 move()，穿过它继续掉。冻结重试时顺手解冻。
        if (canReplace(level, lowerPos) && canReplace(level, upperPos)
                && !hasSupport(level, lowerPos)) {
            if (this.frozen) this.frozen = false;
            return;
        }

        if (!canReplace(level, lowerPos) || !canReplace(level, upperPos)) {
            BlockPos found = null;
            for (int i = 1; i <= 8; i++) {
                BlockPos candidate = lowerPos.above(i);
                // ★ 候选点也必须有支撑——堵死"向上找到悬空点"这条路
                if (canReplace(level, candidate) && canReplace(level, candidate.above())
                        && hasSupport(level, candidate)) {
                    found = candidate;
                    break;
                }
            }
            if (found == null) { this.freeze("land blocked"); return; }
            lowerPos = found; upperPos = found.above();
        }

        // 走到这：落点要么"放得下 + 脚下有支撑"，要么是搜出来的有支撑点
        level.setBlock(lowerPos, this.lowerState, 3);
        level.setBlock(upperPos, this.upperState, 3);

        restoreBe(level, lowerPos, this.lowerBeNbt);
        restoreBe(level, upperPos, this.upperBeNbt);

        // 功能6：落地冲击按坠落高度分档
        double fallen = Math.max(0.0, this.startY - lowerPos.getY());
        boolean flaming = fallen >= FLAME_HEIGHT;
        float volume = 1.0f, pitch = 1.0f;
        if (fallen >= HEAVY_IMPACT) {
            volume = 1.6f; pitch = 0.8f;
            level.sendParticles(ParticleTypes.POOF,
                    lowerPos.getX() + 0.5, lowerPos.getY() + 0.5, lowerPos.getZ() + 0.5,
                    20, 1.0, 0.5, 1.0, 0.05);
            level.sendParticles(ParticleTypes.EXPLOSION,
                    lowerPos.getX() + 0.5, lowerPos.getY() + 1.0, lowerPos.getZ() + 0.5,
                    1, 0.0, 0.0, 0.0, 0.0);
        } else if (fallen >= MEDIUM_IMPACT) {
            volume = 1.3f; pitch = 0.9f;
        }
        level.playSound(null, lowerPos, DMSounds.FALL, SoundSource.BLOCKS, volume, pitch);

        stopWhistle(level);   // 功能4：呼啸循环音掐断

        if (this.tardisId != null && level.getServer() != null) {
            TardisData data = TardisManager.get(level.getServer(), this.tardisId);
            if (data != null) {
                data.setExterior(data.exteriorDim(), lowerPos, data.exteriorFacing());
                TardisManager.getRegistry(level.getServer()).setDirty();
                TardisManager.syncDoorAppearance(level.getServer(), data);
            }
        }

        level.levelEvent(LevelEvent.PARTICLES_DESTROY_BLOCK, lowerPos, Block.getId(this.lowerState));
        releaseForcedChunk();   // 功能1：落地即释放

        if (flaming) {
            this.extinguishTicks = 40;   // 着火落地 → 隐形冒烟渐熄
            this.setInvisible(true);
        } else {
            this.discard();
        }
    }

    /** 放得下 = 可替换，或没有碰撞体积（火把/铁轨/花/告示牌）。
     *  后者落上去会被 setBlock 直接盖掉——vanilla 落沙同款语义。 */
    private static boolean canReplace(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.canBeReplaced() || state.getCollisionShape(level, pos).isEmpty();
    }

    /** 撑不撑得住 = 下方那格有没有碰撞体积。
     *  用 getCollisionShape 而不是 isSolid——台阶/栅栏/潜影盒这些"不完整但站得住"都算支撑。 */
    private static boolean hasSupport(ServerLevel level, BlockPos lowerPos) {
        BlockPos below = lowerPos.below();
        return !level.getBlockState(below).getCollisionShape(level, below).isEmpty();
    }


    /** loadCustomOnly 是 saveCustomOnly 的精确镜像（不读 components 键） */
    private static void restoreBe(ServerLevel level, BlockPos pos, CompoundTag saved) {
        if (saved.isEmpty()) return;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return;
        be.loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), saved.copy()));
        be.setChanged();
        level.sendBlockUpdated(pos, be.getBlockState(), be.getBlockState(), 3);
    }

    // ---------------- 区块强载（功能1） ----------------

    private void forceChunkAt(ServerLevel level, ChunkPos pos) {
        if (this.forcedChunk != null) {
            if (this.forcedChunk.equals(pos)) return;
            level.getChunkSource().updateChunkForced(this.forcedChunk, false);
        }
        level.getChunkSource().updateChunkForced(pos, true);
        this.forcedChunk = pos;
    }

    private void followChunk(ServerLevel level) {
        ChunkPos current = ChunkPos.containing(this.blockPosition());
        if (this.forcedChunk == null || !this.forcedChunk.equals(current)) {
            forceChunkAt(level, current);
        }
    }

    private void releaseForcedChunk() {
        if (this.forcedChunk == null) return;
        if (this.level() instanceof ServerLevel server) {
            server.getChunkSource().updateChunkForced(this.forcedChunk, false);
        }
        this.forcedChunk = null;
    }

    @Override
    public void remove(RemovalReason reason) {
        releaseForcedChunk();
        super.remove(reason);
    }

    private void freeze(String reason) {
        if (this.frozen) return;
        this.frozen = true;
        this.frozenTicks = 0;
        releaseForcedChunk();   // ★ 冻结也释放：land blocked 重试靠自然加载恢复
        DOCTOR_M.LOGGER.warn("falling TARDIS {} frozen: {} at {}", this.tardisId, reason, this.blockPosition());
    }

    // ---------------- 呼啸掐断（功能4） ----------------

    private static void stopWhistle(ServerLevel level) {
        ClientboundStopSoundPacket packet =
                new ClientboundStopSoundPacket(SoundEvents.ELYTRA_FLYING.location(), SoundSource.NEUTRAL);
        for (ServerPlayer player : level.players()) {
            player.connection.send(packet);
        }
    }

    // ---------------- 持久化 ----------------
    // Entity 的 add/readAdditionalSaveData 是抽象方法——没有 super 可委托，直接写自己的

    @Override
    protected void addAdditionalSaveData(ValueOutput output) {
        output.store("lower_state", BlockState.CODEC, this.lowerState);
        output.store("upper_state", BlockState.CODEC, this.upperState);
        output.store("lower_be", CompoundTag.CODEC, this.lowerBeNbt);
        output.store("upper_be", CompoundTag.CODEC, this.upperBeNbt);
        if (this.tardisId != null) output.store("tardis_id", UUIDUtil.CODEC, this.tardisId);
        output.store("frozen", Codec.BOOL, this.frozen);
        if (!Double.isNaN(this.startY)) output.store("start_y", Codec.DOUBLE, this.startY);
        output.store("extinguish", Codec.INT, this.extinguishTicks);
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        this.lowerState = input.read("lower_state", BlockState.CODEC).orElse(Blocks.AIR.defaultBlockState());
        this.upperState = input.read("upper_state", BlockState.CODEC).orElse(Blocks.AIR.defaultBlockState());
        this.lowerBeNbt = input.read("lower_be", CompoundTag.CODEC).orElseGet(CompoundTag::new);
        this.upperBeNbt = input.read("upper_be", CompoundTag.CODEC).orElseGet(CompoundTag::new);
        this.tardisId = input.read("tardis_id", UUIDUtil.CODEC).orElse(null);
        this.frozen = input.read("frozen", Codec.BOOL).orElse(false);
        this.startY = input.read("start_y", Codec.DOUBLE).orElse(Double.NaN);
        this.extinguishTicks = input.read("extinguish", Codec.INT).orElse(0);
        this.setup(this.lowerState, this.upperState, this.lowerBeNbt, this.upperBeNbt, this.tardisId);
    }
}