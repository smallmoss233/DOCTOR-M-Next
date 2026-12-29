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
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
/**
 * RWF 起飞 / 退出流程 + 状态标记 + 聪明巡航服务端。
 *
 * <p>状态约定：进入 RWF = {@code TardisState.RWF}（飞行相位——门锁/传送等同款约束），
 * 油门置 1 档（起飞默认档——飞行中 R/V 键或控制台推杆可调，受稳定器封顶），不触发 DMAT；
 * 离开 RWF 的所有路径（Shift 退出 / 强制降落 / 断线交棒）
 * 统一经 {@link #markExited} 收尾回 STANDBY。落地永远交棒坠落实体
 * （含"落地搜索/恢复方块/更新 data"全套）。
 *
 * <p>稳定器绑定：起飞巡航顺手把稳定器打开；巡航期间稳定器限制让路（电脑可推高档位，见
 * {@link StabilizerBehavior#limitsActive}），巡航结束当场撤回。巡航中按关稳定器要二次确认
 * （{@link #STABILIZER_CONFIRM_TICKS} 窗口内再按一次）。
 *
 * <p>聪明巡航（服务端部分）：前瞻感知（贴水抬升 / 厚墙直穿 / 薄障临门绕）+ 自动档
 * （冲刺/巡航/精确三档按态势切）+ 沿途地形采样（起飞时按已加载区块给巡航高度提示 cruise_y，
 * 翻山一次抬够）+ 穿墙 need 机制（防墙外提前实体化）；
 * 卡住脱困逻辑保留作为前瞻漏网时的兜底。飞行执行在骑手客户端（见 RwfTardisEntity）。
 */
public final class RwfManager {
    private RwfManager() {}
    // ================================================================ 状态标记
    /** 进入 RWF：状态置 RWF（飞行相位、门锁同款约束）、油门置 1 档（起飞默认档）。不触发 DMAT。 */
    private static void markEntered(MinecraftServer server, TardisData data) {
        data.setState(TardisState.RWF, 0);
        setThrottleVisual(server, data, 1);      // 起飞默认 1 档
        setHandbrakeVisual(server, data, HANDBRAKE_MAX); // ★ 手刹默认拉满——敢松一档，速度翻倍
        TardisManager.getRegistry(server).setDirty();
    }
    /** RWF 统一收尾：状态回 STANDBY、油门落 0、巡航标志清掉（残留会让稳定器限制停摆）。所有离开 RWF 的路径都必须经过这里。 */
    public static void markExited(MinecraftServer server, UUID tardisId) {
        if (tardisId == null) return;
        TardisData data = TardisManager.get(server, tardisId);
        if (data == null) return;
        data.setState(TardisState.STANDBY, 0);
        data.setAutopilotActive(false); // ★ 别把"巡航中"带出飞行
        setThrottleVisual(server, data, 0);
        TardisManager.getRegistry(server).setDirty();
    }
    /** 直写 tier + 手动同步控件实体——绕开 setControlTier 的约束钳制（飞行中约束可能不让动油门）。 */
    private static void setThrottleVisual(MinecraftServer server, TardisData data, int tier) {
        data.setTier(ControlTypes.THROTTLE.id(), tier);
        ServerLevel interior = TardisManager.getInteriorLevel(server, data);
        if (interior == null) return;
        for (ConsoleControlEntity e : interior.getEntities(
                EntityTypeTest.forClass(ConsoleControlEntity.class), c -> ControlTypes.THROTTLE.id().equals(c.getControlTypeId()))) {
            e.applyTier(data.throttle());
        }
    }
    // ================================================================ 油门调档（RWF 飞行中，受稳定器封顶）
    /** 稳定器封顶档位——和 ThrottleBehavior#limitTargetTier 的封顶值保持一致（那边改了这边跟）。 */
    private static final int STABILIZER_CAP = 2;
    /** 稳定器是否正卡着油门上限（给封顶提示用——杆到头不算）。巡航中限制让路，不算卡。 */
    public static boolean isStabilizerCapped(TardisData data) {
        return StabilizerBehavior.limitsActive(data) && data.throttle() >= STABILIZER_CAP;
    }
    /**
     * RWF 飞行中调档：走直写通道（绕开 setControlTier 的飞行中约束——那条路飞行中可能不让动油门），
     * 稳定器封顶语义照搬 clamp。返回调完后的实际档位（setTier 内部还会钳到杆的最大档，以实际为准）。
     * 巡航中封顶让路——不过 autoDrive 每 30 tick 会把档位拉回它要的位置。
     */
    public static int adjustThrottle(MinecraftServer server, TardisData data, int delta) {
        int cap = StabilizerBehavior.limitsActive(data) ? STABILIZER_CAP : Integer.MAX_VALUE;
        int target = Mth.clamp(data.throttle() + delta, 0, cap);
        if (target != data.throttle()) {
            setThrottleVisual(server, data, target);
            TardisManager.getRegistry(server).setDirty();
        }
        return data.throttle();
    }
    // ================================================================ 起飞 / 退出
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
            level.setBlock(lower, lowerState, 3);  // 生成失败 → 恢复方块，绝不丢
            level.setBlock(upper, upperState, 3);
            return false;
        }
        // 先传送后骑乘——teleportTo 会 stopRiding
        player.setInvisible(true);
        player.teleportTo(level, e.getX(), e.getY(), e.getZ(), Set.of(), e.getYRot(), 0.0F, true);
        player.startRiding(e, true, true);
        player.resetFallDistance();  // 清底：别把上马前攒的坠落距离带进来
        ACTIVE.put(data.id(), e);
        MinecraftServer server = player.level().getServer();
        if (server != null) {
            markEntered(server, data);  // ★ 置 RWF 状态 + 油门 1 档
        }
        return true;
    }
    /** 退出（着地窗口开着时 Shift 触发）：交棒落地 + 玩家回舱 + 恢复可见。 */
    public static void exit(ServerPlayer player, RwfTardisEntity entity) {
        player.stopRiding();
        player.setInvisible(false);
        UUID id = entity.doctor_m$tardisId();
        entity.handOffToLanding();    // 落地（恢复方块 + 更新 exterior）全由坠落实体完成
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
        if (e.isRemoved()) {   // 断线交棒等路径不经过这里，自清洁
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
     * 读回实际状态（万一约束挡住了也不会谎报）。开启瞬间油门若超封顶档、手刹没拉满 → 程序夹回去
     * （巡航中限制让路，不夹——电脑正用高档位跑，夹了等于掐断巡航）。
     */
    public static boolean toggleStabilizer(MinecraftServer server, TardisData data) {
        boolean target = !StabilizerBehavior.isActive(data);
        TardisManager.setControlTier(server, data, ControlTypes.STABILIZER.id(), target ? 1 : 0);
        boolean nowActive = StabilizerBehavior.isActive(data);
        if (nowActive && StabilizerBehavior.limitsActive(data)) {
            StabilizerBehavior.clampNow(server, data);  // 油门压回封顶档 + 手刹拉到顶（单一真相）
        }
        TardisManager.getRegistry(server).setDirty();
        return nowActive;
    }
    /** 巡航中关稳定器的二次确认窗口：第一次按只警告，窗口内再按一次才真关 */
    private static final int STABILIZER_CONFIRM_TICKS = 100;
    /**
     * 骑手按键开关稳定器（带巡航绑定）。巡航开着且稳定器正开着 → 想关必须按两次；
     * 第一次只武装 5 秒并弹警告，窗口内再按一次才真关，巡航继续跑。
     * 巡航没开 / 稳定器本来就关 → 普通一次生效。
     */
    public static void toggleStabilizer(RwfTardisEntity entity, ServerPlayer player, MinecraftServer server, TardisData data) {
        if (entity.isAutopilotActive() && StabilizerBehavior.isActive(data)) {
            int armed = entity.stabOffArmTick;
            entity.stabOffArmTick = 0;
            if (armed == 0 || entity.tickCount - armed > STABILIZER_CONFIRM_TICKS) {
                entity.stabOffArmTick = entity.tickCount;   // 第一次：武装 + 警告
                player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.stabilizer_confirm_off")
                        .withStyle(ChatFormatting.GOLD));
                return;
            }
        } else {
            entity.stabOffArmTick = 0;   // 离开巡航就解除武装
        }
        boolean now = toggleStabilizer(server, data);
        if (!now && entity.isAutopilotActive()) {
            interruptForStabilizerOff(entity, player);
            return;
        }
        player.sendOverlayMessage(Component.translatable(now ? "message.doctor_m.rwf.stabilizer_on" : "message.doctor_m.rwf.stabilizer_off"));
    }
    //手刹调档（RWF 飞行中，稳定器开着只许紧不许松）
    /** 手刹最大档（HandbrakeBehavior：0 = 松开，最多 3 档 = 1/8 速）。 */
    private static final int HANDBRAKE_MAX = 3;
    /** 稳定器是否锁着手刹（限制生效且没松到底——0 档再松不算锁）。 */
    public static boolean isHandbrakeLocked(TardisData data) {
        return StabilizerBehavior.limitsActive(data) && data.handbrake() > 0;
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
                EntityTypeTest.forClass(ConsoleControlEntity.class), c -> ControlTypes.HANDBRAKE.id().equals(c.getControlTypeId()))) {
            e.applyTier(data.handbrake());
        }
    }
    /** RWF 飞行中调手刹：delta = +1 拉紧 / −1 松开；限制生效时松不开（提示由调用方发）。 */
    public static int adjustHandbrake(MinecraftServer server, TardisData data, int delta) {
        int old = data.handbrake();
        int target = Mth.clamp(old + delta, 0, HANDBRAKE_MAX);
        if (target == old) return old;
        if (StabilizerBehavior.limitsActive(data) && target < old) return old; // 只许紧不许松
        setHandbrakeVisual(server, data, target);
        TardisManager.getRegistry(server).setDirty();
        return data.handbrake();
    }
    //自动巡航（服务端只管状态：目的地 / 前瞻感知 / 绕行 / 穿墙 / 到达；飞行由骑手客户端的电脑接管）
    private static final int AUTOPILOT_ARRIVE_RADIUS = 10;       // 距目的地水平 ≤10 格
    private static final int AUTOPILOT_ARRIVE_DY = 8;            // 且距目标高度 ≤8 格（或踩到地）→ 到达
    private static final int AUTOPILOT_TIMEOUT_TICKS = 20 * 60 * 10; // 10 分钟兜底
    private static final int AUTOPILOT_STALL_SCAN_TICKS = 40;    // 2 秒没接近 → 扫出口
    private static final int AUTOPILOT_STALL_RESCAN_TICKS = 80;   // 之后每 4 秒再扫一次
    private static final int AUTOPILOT_MAX_ESCAPES = 2;           // 绕两次还卡 → 不绕了，穿
    private static final int AUTOPILOT_STALL_CANCEL_TICKS = 20 * 30; // 30 秒没进展 → 交还
    private static final double AUTOPILOT_STALL_MARGIN = 2.0;     // "接近"的门槛
    private static final double AUTOPILOT_PHASE_MIN_TRAVEL = 6.0; // 穿墙后至少走出 6 格才算"穿过去了"
    private static final int AUTOPILOT_PHASE_CLEAR_TICKS = 20;    // 且在空处连续 1 秒才实体化
    // ---- 前瞻感知参数（聪明巡航） ----
    /** 前瞻节拍：每 5 tick 一次（每秒 4 次；每次几十次方块查询，可承受） */
    private static final int LOOKAHEAD_INTERVAL_TICKS = 5;
    /** 远视距离 = max(20, 速度×18)：管贴水飞——垂直慢，必须提前抬 */
    private static final double LOOKAHEAD_MIN = 20.0;
    private static final double LOOKAHEAD_SPEED_GAIN = 18.0;
    /** 反应圈 = max(14, 速度×10)：管实心障碍——厚穿薄绕，刹车距离内才动手 */
    private static final double REACT_MIN = 14.0;
    private static final double REACT_SPEED_GAIN = 10.0;
    /** 沿航向连续实心 ≥4 格 = 厚墙（绕过去位移 > 穿过去，穿更划算） */
    private static final double THICK_WALL_RUN = 4.0;
    /** 越水抬升量：爬 30 格 @0.5/tick = 3 秒，配合爬升限速刚好来得及 */
    private static final int WATER_HOIST = 30;
    /** 上坡翻越抬升量 */
    private static final int UPHILL_HOIST = 25;
    // ---- 自动档参数 ----
    /** 档位评估节拍（1.5 秒一次，一次调一档，平滑不顿挫） */
    private static final int AUTODRIVE_INTERVAL_TICKS = 30;
    /** 精确档距离（机动优先：小加速、指哪打哪） */
    private static final double PRECISION_DIST = 80.0;
    /** 冲刺档距离（手刹松一档 ×2，快速顶到巡航速） */
    private static final double SPRINT_DIST = 200.0;
    /** 扫描用的 10 个方向：6 轴 + 4 个水平对角 */
    private static final int[][] ESCAPE_DIRS = {
            {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1},
            {1, 0, 1}, {1, 0, -1}, {-1, 0, 1}, {-1, 0, -1},
            {0, 1, 0}, {0, -1, 0}};
    /** 巡航中油门至少 1 档（0 档是悬停，电脑飞不动）——起飞 / 每刻自愈共用。 */
    public static void ensureAutopilotThrottle(MinecraftServer server, TardisData data) {
        if (data != null && data.throttle() < 1) setThrottleVisual(server, data, 1);
    }
    /** 悬停高度：最终到达点 = 目的地地表方块上方 N 格。50 或 100 就改这一个数。 */
    private static final int AUTOPILOT_HOVER_HEIGHT = 50;
    /** 临门复查地表的水平距离：进入这个距离后目的地区块必已加载，读一次真实地表修正落点 */
    private static final double AUTOPILOT_RECHECK_DIST = 160.0;
    // ---- 沿途地形采样（翻山一次抬够） ----
    /** 采样步长约 48 格、最多 16 个点：只读已加载区块的高度图，零加载开销 */
    private static final double TERRAIN_SAMPLE_SPACING = 48.0;
    private static final int TERRAIN_SAMPLE_MAX = 16;
    /** 沿途地面 + 余量 = 巡航高度提示（cruise_y），客户端取 max(自适应高度, 提示) */
    private static final int TERRAIN_CLEARANCE = 20;
    /**
     * 开始自动巡航：目标高度 = 目的地地表 + {@link #AUTOPILOT_HOVER_HEIGHT}，不设人为下限。
     *
     * <p>原 {@code Level.getHeight(Heightmap, x, z)} 对没加载的区块不读高度图、直接返回 minY
     * （主世界 -64，+50 = -14），目的地通常在视距外，所以必须显式同步加载区块再读。一次性开销，可接受——
     * 换来的就是设定航线那一刻的"真实地表"，目标高度从此就是地表上方固定 N 格。
     * 快到时 {@link #recheckGround} 还会再核一次（途中地形被改也能修正）。
     *
     * <p>沿途地形（可选）：直线路上已加载区块的最高地面 + 余量写进 cruise_y，客户端巡航高度
     * 取 max(自适应, cruise_y)——要翻山就起飞时一次抬够，不飞到山脚再靠 hoist 反复爬。
     *
     * <p>稳定器绑定：巡航一开始就顺手把稳定器打开（已经开着就不重复动），并置巡航标志——
     * 稳定器的档位限制从此让路，autoDrive 可以推高档位。
     */
    public static void beginAutopilot(MinecraftServer server, RwfTardisEntity entity, ServerPlayer player, int x, int z) {
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return; // 没 data：档位/稳定器都管不了，巡航不起

        data.setAutopilotActive(true); // ★ 巡航中：稳定器限制让路（后门）
        // ★ 巡航依赖稳定器：没开就顺手打开；开不了（约束挡住）→ 提示并取消起飞
        if (!StabilizerBehavior.isActive(data)) {
            if (!toggleStabilizer(server, data)) {
                data.setAutopilotActive(false);
                player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.autopilot.stabilizer_required")
                        .withStyle(ChatFormatting.RED));
                return;
            }
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.autopilot.stabilizer_auto_on")
                    .withStyle(ChatFormatting.GOLD));
        }
        ensureAutopilotThrottle(server, data);

        ServerLevel level = (ServerLevel) entity.level();
        LevelChunk chunk = level.getChunk(x >> 4, z >> 4); // 同步加载，一次性
        int ground = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
        boolean realSurface = ground > level.getMinY();
        if (!realSurface) {
            ground = Mth.floor(entity.getY()); // 极端情况高度图还是空的（虚空列），拿船当前高度兜底
        }
        int ceiling = level.getMinY() + level.getHeight() - 4;
        int targetY = Mth.clamp(ground + AUTOPILOT_HOVER_HEIGHT, level.getMinY(), ceiling);
        CompoundTag tag = new CompoundTag();
        tag.putInt("x", x);
        tag.putInt("y", targetY);
        tag.putInt("z", z);
        if (realSurface) tag.putInt("ground_y", ground);
        tag.putBoolean("ground_checked", !realSurface);
        int cruiseY = samplePathTerrain(level, entity, x, z);
        if (cruiseY > targetY) tag.putInt("cruise_y", cruiseY);
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, tag);
        entity.autopilotTicks = 0;
        entity.autopilotBestDist = Double.MAX_VALUE;
        entity.autopilotStallTicks = 0;
        entity.autopilotEscapeCount = 0;
        entity.autopilotHoist = 0;
        player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.autopilot.started", x, z, targetY));
    }

    /**
     * 巡航因稳定器被关而中断：清巡航 + 提示，档位回手动默认（油门 1 / 手刹满）——
     * 电脑留在冲刺档不回默认，就是拿 ×6 速度在没稳定器的情况下继续飞行。
     */
    public static void interruptForStabilizerOff(RwfTardisEntity entity, ServerPlayer player) {
        cancelAutopilot(entity, player, "message.doctor_m.rwf.autopilot.stabilizer_off");
        MinecraftServer server = entity.level().getServer();
        TardisData data = server != null ? TardisManager.get(server, entity.doctor_m$tardisId()) : null;
        if (data == null) return;
        setThrottleVisual(server, data, 1);
        setHandbrakeVisual(server, data, HANDBRAKE_MAX);
        TardisManager.getRegistry(server).setDirty();
    }

    /**
     * ★ 沿直线沿途采地形：只读已加载区块的高度图（getChunkNow 不强载，没加载直接跳过），
     * 零加载开销。返回 沿途最高地面 + 余量；没采到有效地形返回 0。
     */
    private static int samplePathTerrain(ServerLevel level, RwfTardisEntity entity, int x, int z) {
        double sx = entity.getX();
        double sz = entity.getZ();
        double dx = x + 0.5 - sx;
        double dz = z + 0.5 - sz;
        int steps = (int) Math.min(TERRAIN_SAMPLE_MAX, (long) (Math.hypot(dx, dz) / TERRAIN_SAMPLE_SPACING));
        int highest = level.getMinY();
        for (int i = 1; i <= steps; i++) {
            double f = (double) i / (steps + 1);
            int px = Mth.floor(sx + dx * f);
            int pz = Mth.floor(sz + dz * f);
            LevelChunk loaded = level.getChunkSource().getChunkNow(px >> 4, pz >> 4);
            if (loaded == null) continue;
            int h = loaded.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, px & 15, pz & 15);
            if (h > highest) highest = h;
        }
        return highest <= level.getMinY() ? 0 : highest + TERRAIN_CLEARANCE;
    }
    /**
     * 结束巡航（到达/按键/超时共用）：清目的地 + 提示；电脑开的穿墙到空处顺手实体化；
     * 稳定器限制复活，电脑推高的档位当场撤回（clampNow）。
     */
    public static void cancelAutopilot(RwfTardisEntity entity, ServerPlayer player, String reasonKey) {
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, new CompoundTag());
        entity.autopilotHoist = 0; // ★ 抬升归零
        // ★ 巡航结束：限制复活，高档位当场撤回
        MinecraftServer server = entity.level().getServer();
        TardisData data = server != null ? TardisManager.get(server, entity.doctor_m$tardisId()) : null;
        if (data != null) {
            data.setAutopilotActive(false);
            if (StabilizerBehavior.isActive(data)) StabilizerBehavior.clampNow(server, data);
        }
        if (entity.isPhasing() && entity.phaseByAutopilot) {
            entity.phaseByAutopilot = false;
            if (canSolidify(entity)) {
                entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, false);
            } else if (player != null) {
                player.sendSystemMessage(Component.translatable("message.doctor_m.rwf.autopilot.phase_kept").withStyle(ChatFormatting.YELLOW));
            }
        }
        if (player != null) player.sendOverlayMessage(Component.translatable(reasonKey));
    }
    /**
     * ★ 临门复查地表（每次巡航只做一次）：设定航线时读的地表到这里再核一次——
     * 途中地形可能被改（炸/建）、或出发时高度图有偏差。水平接近到 {@link #AUTOPILOT_RECHECK_DIST} 内
     * 目的地区块必已加载（getChunkNow 不强载，没加载就下一 tick 再看，零加载开销）。
     * 读到有效地表 → 落点 = 地表 + 悬停高度，与原目标差 1 格以上才改写并提示骑手；虚空列沿用原目标。
     * tag 整份拷贝后只改 y / ground_y / ground_checked——绕行指令、hoist、cruise_y 全部原样保留。
     */
    private static void recheckGround(RwfTardisEntity entity, ServerLevel level, ServerPlayer rider, int[] t, double distH) {
        if (distH > AUTOPILOT_RECHECK_DIST) return;
        CompoundTag cur = entity.getEntityData().get(RwfTardisEntity.DATA_AUTOPILOT);
        if (cur.getBoolean("ground_checked").orElse(false)) return;
        if (level.getChunkSource().getChunkNow(t[0] >> 4, t[2] >> 4) == null) return; // 等区块加载
        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, t[0], t[2]);
        CompoundTag next = cur.copy();
        next.putBoolean("ground_checked", true);
        if (surface > level.getMinY()) {
            next.putInt("ground_y", surface);
            int ceiling = level.getMinY() + level.getHeight() - 4;
            int targetY = Mth.clamp(surface + AUTOPILOT_HOVER_HEIGHT, level.getMinY(), ceiling);
            if (Math.abs(targetY - t[1]) > 1) {
                next.putInt("y", targetY);
                t[1] = targetY; // 调用方后续的到达判断 / 前瞻 / 自动档都用新目标
                if (rider != null) {
                    rider.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.autopilot.retarget", targetY));
                }
            }
        }
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, next); // 新对象才会脏
    }
    /** 服务端每刻（巡航中）：临门复查地表 → 前瞻 → 自动档 → 实体化 → 进展/兜底 → 超时。 */
    public static void tickAutopilot(RwfTardisEntity entity, ServerPlayer rider) {
        int[] t = entity.autopilotTarget();
        if (t == null) return;
        ServerLevel level = (ServerLevel) entity.level();
        double dx = entity.getX() - (t[0] + 0.5);
        double dz = entity.getZ() - (t[2] + 0.5);
        double distH = Math.sqrt(dx * dx + dz * dz);
        recheckGround(entity, level, rider, t, distH); // 可能改写 t[1]（落点修正）
        double dy = Math.abs(entity.getY() - t[1]);
        boolean clear = level.noCollision(entity, entity.getBoundingBox());
        boolean grounded = !level.noCollision(entity, entity.getBoundingBox().move(0.0, -0.125, 0.0));
        // 到达：水平 ≤10 且（高度差 ≤8 或 已踩到地面——踩到了就别攥着方向盘不还）
        if (distH < AUTOPILOT_ARRIVE_RADIUS && (dy <= AUTOPILOT_ARRIVE_DY || grounded)) {
            cancelAutopilot(entity, rider, "message.doctor_m.rwf.autopilot.arrived");
            return;
        }
        // ★ 前瞻感知：移动中看路，不等卡住
        if (entity.tickCount % LOOKAHEAD_INTERVAL_TICKS == 0) {
            scanAhead(entity, level, rider, t);
        }
        // ★ 自动档：按距离与态势切档
        if (entity.tickCount % AUTODRIVE_INTERVAL_TICKS == 0) {
            autoDrive(entity, distH);
        }
        // 穿墙实体化（增强：需求位移含"到墙距离"防墙外提前实体化；前方畅通走快速通道；水里不实体化）
        if (entity.isPhasing() && entity.phaseByAutopilot) {
            entity.autopilotClearTicks = clear ? entity.autopilotClearTicks + 1 : 0;
            boolean fastLane = entity.autopilotAheadClear && entity.autopilotClearTicks >= 8;
            if (entity.autopilotPhaseTravel >= entity.autopilotPhaseNeed
                    && (fastLane || entity.autopilotClearTicks >= AUTOPILOT_PHASE_CLEAR_TICKS)
                    && canSolidify(entity)) {
                entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, false);
                entity.phaseByAutopilot = false;
                entity.autopilotPhaseNeed = AUTOPILOT_PHASE_MIN_TRAVEL; // 还原默认
                if (rider != null) rider.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.autopilot.phase_done"));
            }
        }
        // 进展判定 + 卡住脱困（原逻辑保留——前瞻漏网时的兜底）
        double worst = Math.max(distH, dy);
        if (worst < entity.autopilotBestDist - AUTOPILOT_STALL_MARGIN) {
            entity.autopilotBestDist = worst;
            entity.autopilotStallTicks = 0;
            entity.autopilotEscapeCount = 0;
        } else if (++entity.autopilotStallTicks > AUTOPILOT_STALL_CANCEL_TICKS) {
            cancelAutopilot(entity, rider, "message.doctor_m.rwf.autopilot.stuck");
            return;
        } else if (!entity.isPhasing() && entity.autopilotStallTicks % AUTOPILOT_STALL_RESCAN_TICKS == AUTOPILOT_STALL_SCAN_TICKS) {
            // 没进展 2 秒 → 扫出口；每 4 秒再扫一次；绕了两次还卡 → 穿
            if (entity.autopilotEscapeCount++ < AUTOPILOT_MAX_ESCAPES) {
                int[] esc = scanExit(entity, level, t[0] + 0.5, t[2] + 0.5);
                if (esc != null) {
                    writeEscape(entity, t, esc);
                    if (rider != null) rider.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.autopilot.escape"));
                } else {
                    phaseForAutopilot(entity, rider);
                }
            } else {
                phaseForAutopilot(entity, rider);
            }
        }
        if (++entity.autopilotTicks > AUTOPILOT_TIMEOUT_TICKS) {
            cancelAutopilot(entity, rider, "message.doctor_m.rwf.autopilot.timeout");
        }
    }
    // ================================================================ ★ 前瞻感知（聪明巡航）
    /**
     * 前瞻：移动中每 5 tick 看一次路，不等卡住。
     *
     * <p>远视只管"贴水飞"（垂直机动慢，必须提前抬）；反应圈管实心障碍
     * （厚墙直接穿——绕过去位移更大；薄墙临门绕——太早绕会绕空）。
     * 穿墙中不前瞻：实体化逻辑接管，别在墙里再发绕行。
     */
    private static void scanAhead(RwfTardisEntity entity, ServerLevel level, ServerPlayer rider, int[] t) {
        if (entity.isPhasing()) return;
        Vec3 vel = entity.getDeltaMovement();
        double speed = vel.horizontalDistance();
        if (speed < 0.25) return; // 悬停/机动中航向不稳，不看路
        Vec3 dir = new Vec3(vel.x, 0.0, vel.z).normalize();
        Vec3 eye = entity.position().add(0.0, 1.0, 0.0);
        double lookDist = Math.max(LOOKAHEAD_MIN, speed * LOOKAHEAD_SPEED_GAIN);
        // ---- 1. 贴水飞：远视采样，船底往下 6 格内有液体就抬 ----
        if (waterAhead(level, eye, dir, lookDist)) {
            entity.autopilotAheadClear = false;
            if (entity.autopilotHoist < WATER_HOIST) {
                entity.autopilotHoist = WATER_HOIST;
                writeAutopilotTag(entity, t, null, entity.autopilotHoist);
                if (rider != null) rider.sendOverlayMessage(
                        Component.translatable("message.doctor_m.rwf.autopilot.hoist").withStyle(ChatFormatting.AQUA));
            }
            return; // 抬升优先，别同时又绕又穿
        }
        // ---- 2. 实心障碍：反应圈内 raycast ----
        double reactDist = Math.max(REACT_MIN, speed * REACT_SPEED_GAIN);
        BlockHitResult hit = level.clip(new ClipContext(eye, eye.add(dir.scale(reactDist)), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, entity));
        boolean uphill = isUphill(level, eye, dir, reactDist);
        if (hit.getType() == HitResult.Type.MISS) {
            entity.autopilotAheadClear = true;
            if (uphill) {
                // 前上方已是坡 → 抬升翻越比怼着绕顺
                if (entity.autopilotHoist < UPHILL_HOIST) {
                    entity.autopilotHoist = UPHILL_HOIST;
                    writeAutopilotTag(entity, t, null, entity.autopilotHoist);
                }
            } else if (entity.autopilotHoist > 0) {
                // 畅通：抬升淡出（-4/次 ≈ 2 秒归零，别攥着不放）
                entity.autopilotHoist = Math.max(0, entity.autopilotHoist - 4);
                writeAutopilotTag(entity, t, null, entity.autopilotHoist);
            }
            return;
        }
        entity.autopilotAheadClear = false;
        double hitDist = eye.distanceTo(hit.getLocation());
        if (uphill && entity.autopilotHoist < UPHILL_HOIST) {
            entity.autopilotHoist = UPHILL_HOIST; // 抬着绕也舒服
            writeAutopilotTag(entity, t, null, entity.autopilotHoist);
        }
        // ---- 3. 厚墙：直接穿（need 含"到墙距离"，防墙外提前实体化白穿一趟） ----
        if (isThickWall(level, eye, dir, hitDist)) {
            phaseForAutopilot(entity, rider, hitDist + THICK_WALL_RUN + 8.0);
            return;
        }
        // ---- 4. 薄障碍：绕 ----
        int[] esc = scanExit(entity, level, t[0] + 0.5, t[2] + 0.5);
        if (esc != null) {
            writeEscape(entity, t, esc);
            if (rider != null) rider.sendOverlayMessage(
                    Component.translatable("message.doctor_m.rwf.autopilot.dodge").withStyle(ChatFormatting.AQUA));
        } else {
            // 没出口可绕 → 只能穿
            phaseForAutopilot(entity, rider, hitDist + THICK_WALL_RUN + 8.0);
        }
    }
    /** 沿航向从命中点起连续实心 ≥4 格 = 厚墙。 */
    private static boolean isThickWall(ServerLevel level, Vec3 eye, Vec3 dir, double hitDist) {
        int solid = 0;
        for (double d = hitDist + 1.0; d <= hitDist + 1.0 + THICK_WALL_RUN; d += 1.0) {
            BlockPos bp = BlockPos.containing(eye.add(dir.scale(d)));
            if (level.getBlockState(bp).getCollisionShape(level, bp).isEmpty()) break;
            solid++;
        }
        return solid >= (int) THICK_WALL_RUN;
    }
    /**
     * 贴水飞：前方 3 个采样点处、船底往下 7 格内有液体 → 要抬。
     *
     * <p>★ 省性能：用 MOTION_BLOCKING 高度图一次定位水面（这张图把液体也算"挡路"），
     * 水面在船底以下或头顶以上直接跳过。原来每点逐格往下扫 8 格 ×3 点 = 24 次方块查询，
     * 现在每点 1 次高度图 + 命中才 1 次方块状态，常态下省 ~85%。
     * 高度图对没加载的区块返回 minY（不强载）→ 当作没水，靠船底贴地检查兜底。
     */
    private static boolean waterAhead(ServerLevel level, Vec3 eye, Vec3 dir, double lookDist) {
        int bottom = Mth.floor(eye.y) - 7; // 船底
        int top = Mth.floor(eye.y);        // 船眼
        for (double f = 0.3; f <= 1.0; f += 0.35) {
            Vec3 p = eye.add(dir.scale(lookDist * f));
            int x = Mth.floor(p.x);
            int z = Mth.floor(p.z);
            int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z); // 液体表面 = 表面方块上一格
            if (surface <= level.getMinY() || surface <= bottom || surface - 1 > top) continue;
            if (level.getBlockState(new BlockPos(x, surface - 1, z)).liquid()) return true;
        }
        return false;
    }
    /** 上坡地形：前方反应距离处、8 格高处已实心 → 地形在爬升，抬升翻越。 */
    private static boolean isUphill(ServerLevel level, Vec3 eye, Vec3 dir, double reactDist) {
        BlockPos bp = BlockPos.containing(eye.add(dir.scale(reactDist)).add(0.0, 8.0, 0.0));
        return !level.getBlockState(bp).getCollisionShape(level, bp).isEmpty();
    }
    // ================================================================ ★ 自动档
    /**
     * 自动档（每 30 tick）：按距离与态势切档，一次调一档（平滑）。
     * 精确档（机动/近距）：油门低手刹满——小加速、指哪打哪；
     * 冲刺档（远途）：手刹松一档 ×2——快速顶到巡航上限（客户端 cap 压着不会超速）。
     * 稳定器限制生效时照搬语义：档位封顶、手刹只紧不松；巡航中限制让路，电脑随便推。
     */
    private static void autoDrive(RwfTardisEntity entity, double distH) {
        MinecraftServer server = entity.level().getServer();
        if (server == null) return;
        TardisData data = TardisManager.get(server, entity.doctor_m$tardisId());
        if (data == null) return;
        boolean stab = StabilizerBehavior.limitsActive(data);
        int cap = stab ? STABILIZER_CAP : 3;
        boolean maneuver = entity.isPhasing() || entity.tickCount - entity.autopilotLastDodgeTick < 60;
        int targetThrottle;
        int targetHandbrake;
        if (maneuver || distH < PRECISION_DIST) {
            targetThrottle = 1;
            targetHandbrake = HANDBRAKE_MAX;  // 精确：原速、小加速
        } else if (distH > SPRINT_DIST) {
            targetThrottle = cap;
            targetHandbrake = 1;             // 冲刺：×2 加速
        } else {
            targetThrottle = Math.min(2, cap);
            targetHandbrake = 2;              // 巡航：温和
        }
        if (stab && targetHandbrake < data.handbrake()) targetHandbrake = data.handbrake();
        boolean changed = false;
        if (data.throttle() != targetThrottle) {
            setThrottleVisual(server, data, data.throttle() + Integer.signum(targetThrottle - data.throttle()));
            changed = true;
        }
        if (data.handbrake() != targetHandbrake) {
            setHandbrakeVisual(server, data, data.handbrake() + Integer.signum(targetHandbrake - data.handbrake()));
            changed = true;
        }
        // ★ 省性能：只有真调了档才标脏。原来每 30 tick 无条件 setDirty——巡航中的 TARDIS 每 1.5 秒
        // 把整个 TardisRegistry 标脏一次（自动保存时整份注册表落盘），档位早稳了也照写。
        if (changed) TardisManager.getRegistry(server).setDirty();
    }
    /**
     * 扫 10 个方向：1 格处和 3 格处都畅通才算"出口"（贴着墙挤不出去的、凹坑都不算）；
     * 按"朝目的地 + 向上优先、向下降权"打分取最高。没有出口返回 null（调用方穿墙）。
     * ★ 出口朝液体（海/岩浆）重罚——绕进水里 = 白绕。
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
                    + (d[1] > 0 ? 0.8 : 0.0) - (d[1] < 0 ? 0.3 : 0.0); // 向上偏好 0.5→0.8：绕山优先翻
            BlockPos probe = BlockPos.containing(entity.position().add(v.scale(3.5)));
            if (level.getBlockState(probe).liquid() || level.getBlockState(probe.below()).liquid()) {
                score -= 2.5; // ★ 朝海里绕 = 白绕，重罚
            }
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }
    /** 绕行指令写回 tag——必须新建对象，原地改不算脏不会同步。保留 hoist。 */
    private static void writeEscape(RwfTardisEntity entity, int[] t, int[] d) {
        entity.autopilotLastDodgeTick = entity.tickCount;
        writeAutopilotTag(entity, t, d, entity.autopilotHoist);
    }
    /** 巡航 tag 统一写入口：全量重建（SynchedEntityData 坑：原地改不脏）。esc 传 null = 不带绕行指令。
     * 重建时把"巡航级"的字段原样带上——不然 hoist 一淡出就抹了：
     * cruise_y（沿途地形提示）、ground_y / ground_checked（地表复查）。目标 x/y/z 走参数 t（已含复查后的新 y）。 */
    private static void writeAutopilotTag(RwfTardisEntity entity, int[] t, int[] esc, int hoist) {
        CompoundTag cur = entity.getEntityData().get(RwfTardisEntity.DATA_AUTOPILOT);
        CompoundTag tag = new CompoundTag();
        tag.putInt("x", t[0]);
        tag.putInt("y", t[1]);
        tag.putInt("z", t[2]);
        if (esc != null) {
            tag.putInt("esc_id", ++entity.autopilotEscapeId);
            tag.putInt("esc_x", esc[0]);
            tag.putInt("esc_y", esc[1]);
            tag.putInt("esc_z", esc[2]);
        }
        tag.putInt("hoist", hoist);
        cur.getInt("cruise_y").ifPresent(v -> tag.putInt("cruise_y", v));
        cur.getInt("ground_y").ifPresent(v -> tag.putInt("ground_y", v));
        cur.getBoolean("ground_checked").ifPresent(v -> tag.putBoolean("ground_checked", v));
        entity.getEntityData().set(RwfTardisEntity.DATA_AUTOPILOT, tag);
    }
    private static void phaseForAutopilot(RwfTardisEntity entity, ServerPlayer rider) {
        phaseForAutopilot(entity, rider, AUTOPILOT_PHASE_MIN_TRAVEL);
    }
    /**
     * 开穿墙。need = 预计要穿过的总位移——前瞻开穿时含"到墙距离 + 墙厚 + 余量"，
     * 不给足的话船还在墙外 clear 就攒够了，会提前实体化白穿一趟。
     */
    private static void phaseForAutopilot(RwfTardisEntity entity, ServerPlayer rider, double need) {
        entity.autopilotLastDodgeTick = entity.tickCount;
        entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, true);
        entity.phaseByAutopilot = true;
        entity.autopilotPhaseTravel = 0.0;
        entity.autopilotPhaseNeed = Math.max(AUTOPILOT_PHASE_MIN_TRAVEL, need);
        entity.autopilotClearTicks = 0;
        if (rider != null) rider.sendOverlayMessage(
                Component.translatable("message.doctor_m.rwf.autopilot.phase").withStyle(ChatFormatting.AQUA));
    }
    // ================================================================ 半去物质化（穿墙）
    /** 玩家按键：开着 → 到了空处才让解除；没开 → 开。 */
    public static void togglePhasing(RwfTardisEntity entity, ServerPlayer player) {
        if (entity.isPhasing()) {
            if (!canSolidify(entity)) {
                player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.phase_blocked").withStyle(ChatFormatting.RED));
                return;
            }
            entity.phaseByAutopilot = false;
            entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, false);
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.phase_off"));
        } else {
            entity.getEntityData().set(RwfTardisEntity.DATA_PHASING, true);
            player.sendOverlayMessage(Component.translatable("message.doctor_m.rwf.phase_on").withStyle(ChatFormatting.AQUA));
        }
    }
    /**
     * 当前没卡在任何方块/液体里 → 可以实体化。
     * 水没有碰撞箱——只查碰撞会在水里"实体化"成功，船泡在水里。
     */
    private static boolean canSolidify(RwfTardisEntity entity) {
        if (!entity.level().noCollision(entity, entity.getBoundingBox())) return false;
        return !entity.level().getBlockState(entity.blockPosition()).liquid() && !entity.level().getBlockState(entity.blockPosition().above()).liquid();
    }
}