package doctor_m.tardis.flight;

import doctor_m.register.DMBlocks;
import doctor_m.register.DMEntityTypes;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.console.control.ConsoleControlEntity;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.console.control.behavior.StabilizerBehavior;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.data.TardisState;
import doctor_m.tardis.entities.RwfTardisEntity;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * RWF 起飞 / 退出流程 + 状态标记。
 *
 * <p>状态约定：进入 RWF = {@code TardisState.RWF}（飞行相位——门锁/传送等同款约束），
 * 油门置 1 档（起飞默认档——飞行中 R/V 键或控制台推杆可调，受稳定器封顶），不触发 DMAT；
 * 离开 RWF 的所有路径（Shift 退出 / 强制降落 / 断线交棒）
 * 统一经 {@link #markExited} 收尾回 STANDBY。落地永远交棒坠落实体
 * （含"落地搜索/恢复方块/更新 data"全套）。
 */
public final class RwfManager {
    private RwfManager() {}

    // ================================================================
    // 状态标记
    // ================================================================

    /** 进入 RWF：状态置 RWF（飞行相位、门锁同款约束）、油门置 1 档（起飞默认档）。不触发 DMAT。 */
    private static void markEntered(MinecraftServer server, TardisData data) {
        data.setState(TardisState.RWF, 0);
        setThrottleVisual(server, data, 1); // 起飞默认 1 档
        setHandbrakeVisual(server, data, HANDBRAKE_MAX); // ★ 手刹默认拉满——敢松一档，速度翻倍
        TardisManager.getRegistry(server).setDirty();
    }

    /** RWF 统一收尾：状态回 STANDBY、油门落 0。所有离开 RWF 的路径都必须经过这里。 */
    public static void markExited(MinecraftServer server, UUID tardisId) {
        if (tardisId == null) return;
        TardisData data = TardisManager.get(server, tardisId);
        if (data == null) return;
        data.setState(TardisState.STANDBY, 0);
        setThrottleVisual(server, data, 0);
        TardisManager.getRegistry(server).setDirty();
    }

    /** 直写 tier + 手动同步控件实体——绕开 setControlTier 的约束钳制（飞行中约束可能不让动油门）。 */
    private static void setThrottleVisual(MinecraftServer server, TardisData data, int tier) {
        data.setTier(ControlTypes.THROTTLE.id(), tier);
        ServerLevel interior = TardisManager.getInteriorLevel(server, data);
        if (interior == null) return;
        for (ConsoleControlEntity e : interior.getEntities(
                EntityTypeTest.forClass(ConsoleControlEntity.class),
                c -> ControlTypes.THROTTLE.id().equals(c.getControlTypeId()))) {
            e.applyTier(data.throttle());
        }
    }

    // ================================================================
    // ★ 油门调档（RWF 飞行中，受稳定器封顶）
    // ================================================================

    /** 稳定器封顶档位——和 ThrottleBehavior#limitTargetTier 的封顶值保持一致（那边改了这边跟）。 */
    private static final int STABILIZER_CAP = 2;

    /** 稳定器是否正卡着油门上限（给封顶提示用——杆到头不算）。 */
    public static boolean isStabilizerCapped(TardisData data) {
        return StabilizerBehavior.isActive(data) && data.throttle() >= STABILIZER_CAP;
    }

    /**
     * RWF 飞行中调档：走直写通道（绕开 setControlTier 的飞行中约束——那条路飞行中可能不让动油门），
     * 稳定器封顶语义照搬 clamp。返回调完后的实际档位（setTier 内部还会钳到杆的最大档，以实际为准）。
     */
    public static int adjustThrottle(MinecraftServer server, TardisData data, int delta) {
        int cap = StabilizerBehavior.isActive(data) ? STABILIZER_CAP : Integer.MAX_VALUE;
        int target = Mth.clamp(data.throttle() + delta, 0, cap);
        if (target != data.throttle()) {
            setThrottleVisual(server, data, target);
            TardisManager.getRegistry(server).setDirty();
        }
        return data.throttle();
    }

    // ================================================================
    // 起飞 / 退出
    // ================================================================

    /** 起飞：清外壳方块 → 生成 RWF → 玩家传送过去骑上去。 */
    public static boolean enter(ServerPlayer player, TardisData data) {
        // 仅待机可起飞：虚拟飞行相位/坠机维修/已在 RWF 一律拒绝
        if (data.state() != TardisState.STANDBY) return false;

        ResourceKey<Level> dim = data.exteriorDim();
        ServerLevel level = player.level().getServer().getLevel(dim);
        if (level == null) return false;

        BlockPos lower = data.exteriorPos();
        BlockPos upper = lower.above();
        BlockState lowerState = level.getBlockState(lower);
        BlockState upperState = level.getBlockState(upper);
        if (!lowerState.is(DMBlocks.TARDIS_EXTERIOR) || !upperState.is(DMBlocks.TARDIS_EXTERIOR)) {
            return false;
        }

        CompoundTag lowerBe = saveBe(level, lower); // 必须在清方块之前
        CompoundTag upperBe = saveBe(level, upper);

        level.setBlock(upper, Blocks.AIR.defaultBlockState(), 3);
        level.setBlock(lower, Blocks.AIR.defaultBlockState(), 3);

        RwfTardisEntity e = new RwfTardisEntity(DMEntityTypes.RWF_TARDIS, level);
        e.setup(lowerState, upperState, lowerBe, upperBe, data.id(), lower.getY());
        e.setPos(lower.getX() + 0.5, lower.getY(), lower.getZ() + 0.5);
        e.setYRot(data.exteriorFacing().toYRot());

        if (!level.addFreshEntity(e)) {
            level.setBlock(lower, lowerState, 3); // 生成失败 → 恢复方块，绝不丢
            level.setBlock(upper, upperState, 3);
            return false;
        }

        // 先传送后骑乘——teleportTo 会 stopRiding
        player.setInvisible(true);
        player.teleportTo(level, e.getX(), e.getY(), e.getZ(), Set.of(), e.getYRot(), 0.0F, true);
        player.startRiding(e, true, true);
        player.resetFallDistance(); // 清底：别把上马前攒的坠落距离带进来

        ACTIVE.put(data.id(), e);

        MinecraftServer server = player.level().getServer();
        if (server != null) {
            markEntered(server, data); // ★ 置 RWF 状态 + 油门 1 档
        }
        return true;
    }

    /** 退出（着地窗口开着时 Shift 触发）：交棒落地 + 玩家回舱 + 恢复可见。 */
    public static void exit(ServerPlayer player, RwfTardisEntity entity) {
        player.stopRiding();
        player.setInvisible(false);
        UUID id = entity.doctor_m$tardisId();
        entity.handOffToLanding(); // 落地（恢复方块 + 更新 exterior）全由坠落实体完成
        if (id != null && player.level().getServer() != null) {
            MinecraftServer server = player.level().getServer();
            ACTIVE.remove(id);
            markExited(server, id);
            TardisData data = TardisManager.get(server, id);
            if (data != null) {
                TardisManager.teleportInto(player, data); // 回舱
            }
        }
    }

    /** 活跃 RWF 登记表：tardis id → 飞行实体。读时自清洁（实体没了就清掉）。 */
    private static final Map<UUID, RwfTardisEntity> ACTIVE = new HashMap<>();

    public static RwfTardisEntity active(UUID tardisId) {
        RwfTardisEntity e = ACTIVE.get(tardisId);
        if (e == null) return null;
        if (e.isRemoved()) { // 断线交棒等路径不经过这里，自清洁
            ACTIVE.remove(tardisId);
            return null;
        }
        return e;
    }

    /**
     * 强制落地：骑手在线 → 完整退出（回舱 + 恢复可见）；骑手没了（断线宽限窗里等）→ 直接着陆。
     * 控制台 / 按 id 跨维度可用。返回 false = 这只 TARDIS 当前不在 RWF 飞行中。
     */
    public static boolean forceLand(UUID tardisId) {
        RwfTardisEntity e = active(tardisId);
        if (e == null) return false;
        if (e.getControllingPassenger() instanceof ServerPlayer rider) {
            exit(rider, e);
        } else {
            ACTIVE.remove(tardisId);
            MinecraftServer server = e.level().getServer();
            if (server != null) markExited(server, tardisId);
            e.handOffToLanding();
        }
        return true;
    }

    /** 和坠落实体的 saveBeNbt 完全同款：这版 saveCustomOnly 直接还 CompoundTag。 */
    private static CompoundTag saveBe(ServerLevel level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return new CompoundTag();
        return be.saveCustomOnly(level.registryAccess());
    }

    /**
     * RWF 飞行中开关稳定器：走控制台点稳定器的同一条链路（clamp/拉杆动画/广播/行为回调全套自动），
     * 读回实际状态（万一约束挡住了也不会谎报）。开稳定器时油门若已超封顶档，当场压回——稳定器语义立刻生效。
     */
    public static boolean toggleStabilizer(MinecraftServer server, TardisData data) {
        boolean target = !StabilizerBehavior.isActive(data);
        TardisManager.setControlTier(server, data, ControlTypes.STABILIZER.id(), target ? 1 : 0);
        boolean nowActive = StabilizerBehavior.isActive(data);
        if (nowActive) { // 只在"开"的瞬间做两件事——关稳定器不动油门/手刹
            if (data.throttle() > STABILIZER_CAP) {
                setThrottleVisual(server, data, STABILIZER_CAP); // 油门压回封顶档
            }
            if (data.handbrake() < HANDBRAKE_MAX) {
                setHandbrakeVisual(server, data, HANDBRAKE_MAX); // 手刹程序拉到顶（行为文档同款）
            }
        }
        TardisManager.getRegistry(server).setDirty();
        return nowActive;
    }

    // ================================================================
    // 手刹调档（RWF 飞行中，稳定器开着只许紧不许松）
    // ================================================================

    /** 手刹最大档（HandbrakeBehavior：0 = 松开，最多 3 档 = 1/8 速）。 */
    private static final int HANDBRAKE_MAX = 3;

    /** 稳定器是否锁着手刹（开着就不许松——0 档再松不算锁）。 */
    public static boolean isHandbrakeLocked(TardisData data) {
        return StabilizerBehavior.isActive(data) && data.handbrake() > 0;
    }

    /**
     * 直写手刹档 + 同步控件实体——照 setThrottleVisual 的路子，
     * 另外补 data.setHandbrake（行为 onTierChanged 写的就是它，绕开点击路径得自己写）。
     */
    private static void setHandbrakeVisual(MinecraftServer server, TardisData data, int tier) {
        data.setTier(ControlTypes.HANDBRAKE.id(), tier); // ★ 常量名核对：ControlTypes.HANDBRAKE
        data.setHandbrake(tier);
        ServerLevel interior = TardisManager.getInteriorLevel(server, data);
        if (interior == null) return;
        for (ConsoleControlEntity e : interior.getEntities(
                EntityTypeTest.forClass(ConsoleControlEntity.class),
                c -> ControlTypes.HANDBRAKE.id().equals(c.getControlTypeId()))) {
            e.applyTier(data.handbrake());
        }
    }

    /** RWF 飞行中调手刹：delta = +1 拉紧 / −1 松开；稳定器开着松不开（提示由调用方发）。 */
    public static int adjustHandbrake(MinecraftServer server, TardisData data, int delta) {
        int old = data.handbrake();
        int target = Mth.clamp(old + delta, 0, HANDBRAKE_MAX);
        if (target == old) return old;
        if (StabilizerBehavior.isActive(data) && target < old) return old; // 只许紧不许松
        setHandbrakeVisual(server, data, target);
        TardisManager.getRegistry(server).setDirty();
        return data.handbrake();
    }

    // ================================================================
    // 自动巡航（服务端只管状态：目的地 / 绕行 / 穿墙 / 到达；飞行由骑手客户端的电脑接管）
    // ================================================================

    private static final int AUTOPILOT_ARRIVE_RADIUS = 10;          // 距目的地水平 ≤10 格
    private static final int AUTOPILOT_ARRIVE_DY = 8;               // 且距目标高度 ≤8 格（或踩到地）→ 到达
    private static final int AUTOPILOT_TIMEOUT_TICKS = 20 * 60 * 10; // 10 分钟兜底
    private static final int AUTOPILOT_STALL_SCAN_TICKS = 40;       // 2 秒没接近 → 扫出口
    private static final int AUTOPILOT_STALL_RESCAN_TICKS = 80;     // 之后每 4 秒再扫一次
    private static final int AUTOPILOT_MAX_ESCAPES = 2;             // 绕两次还卡 → 不绕了，穿
    private static final int AUTOPILOT_STALL_CANCEL_TICKS = 20 * 30; // 30 秒没进展 → 交还
    private static final double AUTOPILOT_STALL_MARGIN = 2.0;      // "接近"的门槛
    private static final double AUTOPILOT_PHASE_MIN_TRAVEL = 6.0;   // 穿墙后至少走出 6 格才算"穿过去了"
    private static final int AUTOPILOT_PHASE_CLEAR_TICKS = 20;      // 且在空处连续 1 秒才实体化

    /** 扫描用的 10 个方向：6 轴 + 4 个水平对角 */
    private static final int[][] ESCAPE_DIRS = {
            {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1},
            {1, 0, 1}, {1, 0, -1}, {-1, 0, 1}, {-1, 0, -1},
            {0, 1, 0}, {0, -1, 0}};

    /** 巡航中油门至少 1 档（0 档是悬停，电脑飞不动）——起飞 / 每刻自愈共用。 */
    public static void ensureAutopilotThrottle(MinecraftServer server, TardisData data) {
        if (data != null && data.throttle() < 1) setThrottleVisual(server, data, 1);
    }

    /** 目标高度硬下限：海平面（63）上方近 90 格，电脑再低也不会贴地飞。下界比这还低的世界自动钳到天花板。 */
    private static final int AUTOPILOT_MIN_TARGET_Y = 150;

    /**
     * 开始自动巡航：目的地高度 = 地面 + 50，且不低于 {@link #AUTOPILOT_MIN_TARGET_Y}。
     *
     * <p>原 {@code Level.getHeight(Heightmap, x, z)} 对没加载的区块不读高度图、直接返回 minY
     * （主世界 -64，+50 = -14），目的地通常在视距外，所以必须显式同步加载区块再读。一次性开销，可接受。
     */
    public static void beginAutopilot(MinecraftServer server, RwfTardisEntity entity, ServerPlayer player, int x, int z) {
        ServerLevel level = (ServerLevel) entity.level();
        LevelChunk chunk = level.getChunk(x >> 4, z >> 4); // 同步加载，一次性
        int ground = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
        if (ground <= level.getMinY()) {
            ground = Mth.floor(entity.getY()); // 极端情况高度图还是空的（虚空列），拿船当前高度兜底
        }
        int ceiling = level.getMinY() + level.getHeight() - 4;
        int floorY = Math.min(AUTOPILOT_MIN_TARGET_Y, ceiling);
        int targetY = Mth.clamp(ground + 50, floorY, ceiling);
        CompoundTag tag = new CompoundTag();
        tag.putInt("x", x);
        tag.putInt("y", targetY);
        tag.putInt("z", z);
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, tag);
        entity.autopilotTicks = 0;
        entity.autopilotBestDist = Double.MAX_VALUE;
        entity.autopilotStallTicks = 0;
        entity.autopilotEscapeCount = 0;
        ensureAutopilotThrottle(server, TardisManager.get(server, entity.doctor_m$tardisId()));
        player.sendOverlayMessage(Component.translatable("doctor_m.rwf.autopilot_started", x, z, targetY));
    }

    /** 结束巡航（到达/按键/超时共用）：清目的地 + 提示；电脑开的穿墙到空处顺手实体化。 */
    public static void cancelAutopilot(RwfTardisEntity entity, ServerPlayer player, String reasonKey) {
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, new CompoundTag());
        if (entity.isPhasing() && entity.phaseByAutopilot) {
            entity.phaseByAutopilot = false;
            if (canSolidify(entity)) {
                entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, false);
            } else if (player != null) {
                player.sendSystemMessage(Component.translatable("doctor_m.rwf.autopilot_phase_kept").withStyle(ChatFormatting.YELLOW));
            }
        }
        if (player != null) player.sendOverlayMessage(Component.translatable(reasonKey));
    }

    /** 服务端每刻（巡航中）：到达 → 结束；穿墙中走出一段且到空处 → 实体化；没进展 → 扫出口 / 绕行 / 穿墙；30 秒没进展 → 交还。 */
    public static void tickAutopilot(RwfTardisEntity entity, ServerPlayer rider) {
        int[] t = entity.autopilotTarget();
        if (t == null) return;
        ServerLevel level = (ServerLevel) entity.level();
        double dx = entity.getX() - (t[0] + 0.5);
        double dz = entity.getZ() - (t[2] + 0.5);
        double distH = Math.sqrt(dx * dx + dz * dz);
        double dy = Math.abs(entity.getY() - t[1]);
        boolean clear = level.noCollision(entity, entity.getBoundingBox()); // 没卡在任何方块里
        boolean grounded = !level.noCollision(entity, entity.getBoundingBox().move(0.0, -0.125, 0.0));

        // 到达：水平 ≤10 且（高度差 ≤8 或 已踩到地面——踩到了就别攥着方向盘不还）
        if (distH < AUTOPILOT_ARRIVE_RADIUS && (dy <= AUTOPILOT_ARRIVE_DY || grounded)) {
            cancelAutopilot(entity, rider, "doctor_m.rwf.autopilot_arrived");
            return;
        }

        // 穿墙中：实体每刻累计位移（autopilotPhaseTravel），这边累计"不在方块里"的 tick 数。
        // 走出 ≥6 格且在空处连续 1 秒才实体化——刚开穿墙时船还在墙外，挪 0.1 格也算"有进展"，
        // 之前拿"有进展 + 不在方块里"当穿出来了，结果一开就关，根本没进去
        if (entity.isPhasing() && entity.phaseByAutopilot) {
            entity.autopilotClearTicks = clear ? entity.autopilotClearTicks + 1 : 0;
            if (entity.autopilotPhaseTravel >= AUTOPILOT_PHASE_MIN_TRAVEL
                    && entity.autopilotClearTicks >= AUTOPILOT_PHASE_CLEAR_TICKS) {
                entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, false);
                entity.phaseByAutopilot = false;
                if (rider != null) rider.sendOverlayMessage(Component.translatable("doctor_m.rwf.autopilot_phase_done"));
            }
        }

        // 进展判定：取"水平距离 / 高度差"里较大的那个，缩短 2 格算有进展
        double worst = Math.max(distH, dy);
        if (worst < entity.autopilotBestDist - AUTOPILOT_STALL_MARGIN) {
            entity.autopilotBestDist = worst;
            entity.autopilotStallTicks = 0;
            entity.autopilotEscapeCount = 0;
        } else if (++entity.autopilotStallTicks > AUTOPILOT_STALL_CANCEL_TICKS) {
            cancelAutopilot(entity, rider, "doctor_m.rwf.autopilot_stuck");
            return;
        } else if (!entity.isPhasing()
                && entity.autopilotStallTicks % AUTOPILOT_STALL_RESCAN_TICKS == AUTOPILOT_STALL_SCAN_TICKS) {
            // 没进展 2 秒 → 扫出口；每 4 秒再扫一次；绕了两次还卡 → 穿
            if (entity.autopilotEscapeCount++ < AUTOPILOT_MAX_ESCAPES) {
                int[] esc = scanExit(entity, level, t[0] + 0.5, t[2] + 0.5);
                if (esc != null) {
                    writeEscape(entity, t, esc);
                    if (rider != null) rider.sendOverlayMessage(Component.translatable("doctor_m.rwf.autopilot_escape"));
                } else {
                    phaseForAutopilot(entity, rider);
                }
            } else {
                phaseForAutopilot(entity, rider);
            }
        }

        if (++entity.autopilotTicks > AUTOPILOT_TIMEOUT_TICKS) {
            cancelAutopilot(entity, rider, "doctor_m.rwf.autopilot_timeout");
        }
    }

    /**
     * 扫 10 个方向：1 格处和 3 格处都畅通才算"出口"（贴着墙挤不出去的、凹坑都不算）；
     * 按"朝目的地 + 向上优先、向下降权"打分取最高。没有出口返回 null（调用方穿墙）。
     */
    private static int[] scanExit(RwfTardisEntity entity, ServerLevel level, double tx, double tz) {
        double toX = tx - entity.getX();
        double toZ = tz - entity.getZ();
        double toLen = Math.hypot(toX, toZ);
        AABB bb = entity.getBoundingBox();
        int[] best = null;
        double bestScore = -Double.MAX_VALUE;
        for (int[] d : ESCAPE_DIRS) {
            Vec3 v = new Vec3(d[0], d[1], d[2]).normalize();
            if (!level.noCollision(entity, bb.move(v.x, v.y, v.z))) continue;
            if (!level.noCollision(entity, bb.move(v.x * 3.0, v.y * 3.0, v.z * 3.0))) continue;
            double score = (toLen > 1.0e-3 ? (v.x * toX + v.z * toZ) / toLen : 0.0)
                    + (d[1] > 0 ? 0.5 : 0.0) - (d[1] < 0 ? 0.3 : 0.0);
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    /** 绕行指令写回 tag——必须新建对象，原地改不算脏不会同步。 */
    private static void writeEscape(RwfTardisEntity entity, int[] t, int[] d) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("x", t[0]);
        tag.putInt("y", t[1]);
        tag.putInt("z", t[2]);
        tag.putInt("esc_id", ++entity.autopilotEscapeId);
        tag.putInt("esc_x", d[0]);
        tag.putInt("esc_y", d[1]);
        tag.putInt("esc_z", d[2]);
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, tag);
    }

    private static void phaseForAutopilot(RwfTardisEntity entity, ServerPlayer rider) {
        entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, true);
        entity.phaseByAutopilot = true;
        entity.autopilotPhaseTravel = 0.0; // 从开穿墙这一刻开始计位移
        entity.autopilotClearTicks = 0;
        if (rider != null) rider.sendOverlayMessage(Component.translatable("doctor_m.rwf.autopilot_phase").withStyle(ChatFormatting.AQUA));
    }

    // ================================================================
    // 半去物质化（穿墙）
    // ================================================================

    /** 玩家按键：开着 → 到了空处才让解除；没开 → 开。 */
    public static void togglePhasing(RwfTardisEntity entity, ServerPlayer player) {
        if (entity.isPhasing()) {
            if (!canSolidify(entity)) {
                player.sendOverlayMessage(Component.translatable("doctor_m.rwf.phase_blocked").withStyle(ChatFormatting.RED));
                return;
            }
            entity.phaseByAutopilot = false;
            entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, false);
            player.sendOverlayMessage(Component.translatable("doctor_m.rwf.phase_off"));
        } else {
            entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, true);
            player.sendOverlayMessage(Component.translatable("doctor_m.rwf.phase_on").withStyle(ChatFormatting.AQUA));
        }
    }

    /** 当前没卡在任何方块里 → 可以实体化。 */
    private static boolean canSolidify(RwfTardisEntity entity) {
        return entity.level().noCollision(entity, entity.getBoundingBox());
    }
}