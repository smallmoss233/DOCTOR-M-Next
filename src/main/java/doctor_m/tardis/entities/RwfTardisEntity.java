package doctor_m.tardis.entities;

import com.mojang.serialization.Codec;
import doctor_m.register.DMEntityTypes;
import doctor_m.register.DMSounds;
import doctor_m.tardis.TardisManager;
import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.flight.RwfManager;
import doctor_m.tardis.flight.TardisFlightEffects;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * RWF（真实世界飞行）骑乘实体——创造飞行同款方向 + 大惯性、客户端权威（马同款管道）。
 *
 * <p>移动链路：客户端物理 + ServerboundMoveVehiclePacket → 服务端 handleMoveVehicle。
 *
 * <p>输入（相机相对，创造飞行同款）：W 推力朝视线方向 / S 微倒 / A D 平移；Space 上升；
 * Shift 任何时候带降，Shift 单独 = 全力刹车；Ctrl = 推力 ×1.5；Ctrl+Shift = 全力下降。
 * 物理 = 加速 + 摩擦，惯性大（DRAG 0.98，半衰 1.7s）：往哪看按 W 推力立刻朝哪，
 * 但速度要慢慢拐过来，转向是画弧线漂过去，不是瞬间改向。
 * 油门档位（R/V，服务端每刻同步）：0 档悬停 / 1 档原手感 1.4 格/tick / 每 +1 档 +35%。
 * 手刹档位（B 紧 / N 松）：拉满（3，起飞默认）原速，每松一档速度/加速度 ×2。
 * 箱子朝向平滑跟上视线（有方向输入时），纯视觉；运动由速度决定。
 *
 * <p>自动巡航（客户端电脑接管）：服务端把目的地写进 DATA_AUTOPILOT → 骑手客户端每刻
 * tickAutopilot 算输入 + 目标航向（推力直接朝目的地）。
 * 巡航高度自适应：高出目的地 min(120, 距离×0.12)——短途贴着飞、远程才抬，不再固定爬 300 格；
 * 服务端沿途地形采样到的最高地面（cruise_y，可选）比这更高就跟着抬（翻山一次抬够，不反复爬）。
 * 进场三段：高空段（距目的地 > 俯冲起点）大增益爬到巡航高度满速赶路；
 * 俯冲段（俯冲起点→40 格）ease-in 曲线"从上往下快速压"向目标高度，俯冲起点随落差伸缩（落差越大越早起俯冲）；
 * 末端（<40 格）闭环收敛"稳稳刹住"。
 * 水平上限 = min(巡航 3.0, 0.35√距离, 0.06·距离)，末端提前 10% 收油；
 * 推进 = Σ-Δ 调制（按"离上限差多少"按比例推，接近上限时只在部分 tick 推）——均速贴着上限、不再过冲；
 * 直线畅通 + 没在刹车时持续按住 Ctrl（推力 ×1.5，转得快也到得快；踩 Shift 的 tick 门控掉防全力俯冲），每 10 tick 探一次前方。
 * 垂直上限巡航放宽到 1.6/tick（人工仍 0.5），上空不推进时 Ctrl+Shift 全力俯冲（巡航中同上限）。
 * 前瞻（服务端 scanAhead）：贴水飞提前抬升（hoist 随 tag 下发）、厚墙直接穿、
 * 薄障临门绕；被挡兜底：2 秒没进展扫出口，绕两次还卡穿墙，30 秒没进展交还。
 *
 * <p>撞大运咯（服务端判定）：水平速度 ≥ 1.0 格/tick 时，上一刻 → 这一刻的扫掠盒里的活物挨一下——
 * 伤害 = 6 + (速度 − 1) × 8，沿飞行方向撞飞，力度随速度；同一目标 1 秒只挨一下；穿墙不撞。
 * 伤害源算骑手的（PVP 规则 / 击杀归属跟原版走），死亡消息走自定义伤害类型 {@link #DAMAGE_RWF_RAM}。
 *
 * <p>半去物质化（DATA_PHASING，Y 键或电脑开）：船和骑手一起 noClip 穿墙，解除要求不在方块/液体里；
 * 骑手抗性 V 挡窒息。穿墙时永不着地 → Shift 退出窗口不会开。
 *
 * <p>着地判定服务端自算（脚下碰撞 + 位置缓变），触地即开 Shift 退出窗口。
 * 落地音效：离地 ≥0.5s 再触地放一发 FALL，内外都响。
 * 循环声：骑手听客户端 tickable 实例（跟实体走，见 RwfLoopSound）；服务端周期性那两发
 * 给舱内的人和旁观者，骑手排除。
 * Shift 退出由 mixin 在 Entity#setShiftKeyDown 拦截（按下边沿语义）。
 *
 * <p>骑乘点在箱子里面（TARDIS 包着玩家），第一人称靠面剔除透明，骑手渲染由客户端 mixin 跳过。
 *
 * <p>状态：进入即置 TardisState.RWF；无乘员 40 tick → 交棒坠落实体。
 */
public class RwfTardisEntity extends Entity implements TardisExteriorCarrier {

    // ---- 手感参数 ----
    private static final float MAX_SPEED = 1.4F; // 格/tick
    /** 服务端 "moved too quickly" 每包约 10 格，留余量。手刹松到底时会撞上 */
    private static final float HARD_MAX_SPEED = 9.0F;
    private static final float ACCEL = 0.06F; // 推力加速度（朝视线方向）
    private static final float STRAFE_ACCEL = 0.06F; // A D 平移加速度（创造同款：和前进一样）
    private static final float BOOST_ACCEL_MULT = 1.5F;
    private static final float REVERSE_ACCEL = 0.02F;
    private static final float BRAKE_ACCEL = 0.08F;
    private static final float VERTICAL_ACCEL = 0.10F;
    private static final float MAX_VERTICAL = 0.5F;
    private static final float DRAG = 0.98F; // 惯性：半衰 34 tick ≈ 1.7s，越接近 1 惯性越大
    private static final float GROUND_FRICTION = 0.6F;
    /** 箱子朝向跟视线的速率/tick（纯视觉） */
    private static final float YAW_FOLLOW = 0.15F;
    private static final int EXIT_WINDOW_TICKS = 100; // 落地即开窗，离地按 2/tick 回落
    private static final int NO_RIDER_GRACE = 40; // 断线宽限
    private static final int LANDING_SOUND_MIN_AIR_TICKS = 10; // 防小跳刷落地音
    private static final float PHASE_SPEED_MULT = 0.5F; // 穿墙减半速

    // ---- 自动巡航参数 ----
    private static final float AP_CRUISE_SPEED = 3.0F;
    /** 转弯半径上限：速度 ≤ 0.06·距离，惯性大，太快绕圈 */
    private static final float AP_TURN_CAP_GAIN = 0.06F;
    /** 近端（水/坡 hoist）爬升限速 */
    private static final float AP_CLIMB_SPEED = 1.5F;
    private static final float AP_OVERHEAD_DIST = 6.0F; // 上空不推进，纯垂直降
    private static final int AP_ESCAPE_TICKS = 40;
    private static final float AP_ESCAPE_SPEED = 2.0F;
    private static final float AP_VY_GAIN = 0.3F;
    /** 死区，略小于 VERTICAL_ACCEL，避免每 tick 抖 */
    private static final float AP_VY_EPS = 0.08F;

    // ---- 自适应巡航高度（取代固定 300 格）----
    /** 巡航高度 = 目的地 + min(120, 距离 × 0.12)：短途贴着飞，远程才抬；0.12 是"抬升换时间"的性价比点 */
    private static final double AP_ALT_MAX = 120.0;
    private static final double AP_ALT_GAIN = 0.12;
    /** 巡航高度至少高出目的地的余量（越过 hoist 淡出时的抖动带） */
    private static final double AP_MIN_CLEARANCE = 12.0;
    /** 俯冲起点 = 落差 × 2.5，钳在 [50, 160]：落差小（短途）直接贴着目标飞，落差大才走"爬升-俯冲" */
    private static final double AP_DIVE_START_GAIN = 2.5;

    // ---- 推进调制（Σ-Δ，取代"点油门"脉冲）+ 持续按住 Ctrl ----
    /** 期望加速度 = 离上限的速度差 × 0.8：差得远每 tick 都推；匀速时刚好抵消摩擦（0.06/tick），
     *  平均速度停在上限 97.5% 左右。只能管住均值——单记推力的锯齿纹波是二值输入天生的 */
    private static final float AP_ACCEL_GAIN = 0.8F;
    /** 松 Ctrl 的阈值：速度冲到上限 110% 以上才松（否则只要直线畅通、没在刹车就一直按住）。
     *  推进是二值脉冲（单记 0.3 格/tick），速度天生有 ±0.15 的锯齿纹波——阈值若设在上限附近
     *  会被纹波反复触发、Ctrl 一闪一闪；放到纹波之上，稳态段就不再切换。 */
    private static final float AP_BOOST_RELEASE = 1.10F;
    /** 每 10 tick 探一次前方直线（沿航向、越长越快），有障碍就松 Ctrl 留刹车距离 */
    private static final int AP_BOOST_SCAN_TICKS = 10;
    private static final double AP_BOOST_LOOKAHEAD = 8.0; // 格 / (格·tick⁻¹)

    // ---- 电影感进场（高空 → 俯冲 → 刹停） ----
    /** 巡航垂直速度上限：快速爬升 / 俯冲下压共用（闭环控速，物理钳只是安全网；人工仍 0.5） */
    private static final float AP_DIVE_VY_CAP = 1.6F;
    /** 俯冲起点的上限/下限（随落差伸缩，见 AP_DIVE_START_GAIN） */
    private static final double AP_DIVE_START_MAX = 160.0;
    private static final double AP_DIVE_START_MIN = 50.0;
    /** 末端刹停带：40 格内闭环收敛"稳稳刹住" */
    private static final double AP_BRAKE_DIST = 40.0;
    /** 高空段垂直增益：大——快速爬到巡航高度，过冲靠死区 + 反压收敛 */
    private static final float AP_CLIMB_GAIN = 0.5F;
    /** 俯冲段垂直增益 */
    private static final float AP_DIVE_GAIN = 0.45F;
    /** 末端刹停增益：略快收敛，钳 ±0.5 温和 */
    private static final float AP_BRAKE_GAIN = 0.35F;

    // ---- 撞大运咯（服务端判定） ----
    /** 自定义伤害类型，JSON 见 data/doctor_m/damage_type/rwf_ram.json */
    public static final ResourceKey<DamageType> DAMAGE_RWF_RAM = ResourceKey.create(
            Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath("doctor_m", "rwf_ram"));
    private static final float RAM_MIN_SPEED = 1.0F; // 格/tick；1 档满速 1.4 够用
    private static final float RAM_BASE_DAMAGE = 6.0F; // 门槛速度 3 颗心
    private static final float RAM_DAMAGE_PER_SPEED = 8.0F; // 每 +1 格/tick 再 +4 颗心
    private static final float RAM_KNOCKBACK_BASE = 0.5F; // 撞飞力度 = 基础 + 速度 × 系数
    private static final float RAM_KNOCKBACK_PER_SPEED = 0.4F;
    private static final float RAM_KNOCKBACK_MAX = 4.0F;
    private static final int RAM_COOLDOWN_TICKS = 20; // 同一目标 1 秒只挨一下
    private static final float RAM_SWEEP_PAD = 0.2F; // 判定盒外扩

    /** 撞击冷却：目标实体 id → 可再撞的 tickCount。只服务端用，不存档 */
    private final Map<Integer, Integer> ramCooldown = new HashMap<>();

    // ---- 自转（客户端视觉） ----
    private static final float SPIN_BASE = 0.6F; // 悬停 12°/s
    private static final float SPIN_GAIN = (7.2F - 0.6F) / MAX_SPEED; // 全速 7.2°/tick = 2.5s 一圈
    private static final float SPIN_SPEED_CAP = SPIN_GAIN * MAX_SPEED; // 高速不再加转
    private static final float SPIN_ALIGN_RATE = 12.0F; // 贴地回正，最迟 0.75s
    private static final float SPIN_BOOST = 3.6F; // Ctrl 冲刺 ≈ 1.7s 一圈

    // ---- 摇晃 / 悬浮（客户端视觉） ----
    private static final float STILL_SPEED = 0.25F;
    private static final float BASE_WOBBLE = 1.5F;
    private static final float SWAY_DECEL_GAIN = 25.0F; // 急停：每 1 格/tick 骤降加的振幅
    private static final float MAX_SWAY = 10.0F;
    private static final float SWAY_DECAY = 0.94F; // 撞墙后 ~2s 平息
    private static final float SWAY_PHASE_SPEED = 9.0F; // 2s 一个来回
    private static final float BOB_AMPLITUDE = 0.08F;
    private static final float BOB_PHASE_SPEED = 3.6F; // 5s 一个来回

    // ---- 循环声 ----
    private static final SoundEvent RWF_LOOP_SOUND = DMSounds.FLY; // 与 TardisFlight 同款
    private static final int RWF_SOUND_INTERVAL = 50; // 同节奏
    private static final Component EXIT_PROMPT = Component.translatable("doctor_m.rwf.exit_prompt");

    /** 键名与坠落实体 DATA_PAYLOAD 对齐（渲染解析共用） */
    public static final EntityDataAccessor<CompoundTag> DATA_PAYLOAD =
            SynchedEntityData.defineId(RwfTardisEntity.class, DMEntityTypes.TARDIS_PAYLOAD_SERIALIZER);
    /** 油门档位（服务端每刻同步；1 = 原手感，0 = 悬停） */
    public static final EntityDataAccessor<Integer> DATA_THROTTLE =
            SynchedEntityData.defineId(RwfTardisEntity.class, EntityDataSerializers.INT);
    /** 手刹档位（拉满 3 = 原速，每松一档 ×2） */
    public static final EntityDataAccessor<Integer> DATA_HANDBRAKE =
            SynchedEntityData.defineId(RwfTardisEntity.class, EntityDataSerializers.INT);
    /** 巡航目的地 {x, y(=地面+50 且 ≥150), z, esc_* 绕行指令, hoist 抬升量}；非空 = 电脑接管 */
    public static final EntityDataAccessor<CompoundTag> DATA_AUTOPILOT =
            SynchedEntityData.defineId(RwfTardisEntity.class, DMEntityTypes.TARDIS_PAYLOAD_SERIALIZER);
    /** 半去物质化（穿墙） */
    public static final EntityDataAccessor<Boolean> DATA_PHASING =
            SynchedEntityData.defineId(RwfTardisEntity.class, EntityDataSerializers.BOOLEAN);

    /** 客户端钩子：客户端 mod init 注册（采样输入 + 发移动包 + 起停循环声）。服务端恒为 null。 */
    public static Consumer<RwfTardisEntity> clientTickHook;

    private final boolean[] input = new boolean[7]; // fwd back left right up shift ctrl
    private int noRiderTicks;
    private int settledTicks;
    private int soundTicks;
    private int airTicks;
    private double prevX, prevY, prevZ;
    private float startY = Float.NaN;

    // 服务端：巡航状态
    public int autopilotTicks;
    public double autopilotBestDist = Double.MAX_VALUE;
    public int autopilotStallTicks;
    public int autopilotEscapeCount;
    public int autopilotEscapeId;
    public double autopilotPhaseTravel;
    public int autopilotClearTicks;
    /** 这次穿墙是巡航电脑开的（巡航结束由它负责关） */
    public boolean phaseByAutopilot;
    /** 前瞻结果：反应圈内前方畅通——穿墙实体化快速通道的条件之一 */
    public boolean autopilotAheadClear;
    /** 临时抬升量（格）：越水 30 / 上坡 25，畅通后 2 秒淡出。随 tag 下发给客户端 */
    public int autopilotHoist;
    /** 穿墙实体化所需位移：前瞻开穿时含"到墙距离 + 墙厚"，防墙外提前实体化（默认 6 与 RwfManager 同值） */
    public double autopilotPhaseNeed = 6.0;
    /** 最近一次机动指令（绕行/穿墙）的 tickCount——自动档的"机动中"信号 */
    public int autopilotLastDodgeTick;

    // 客户端：绕行 / 航向 / 视觉（不存档）
    private int escapeSeenId;
    private int escapeTicksLeft;
    private float autoYaw;
    // 推进调制（Σ-Δ）：攒够"一记推力的加速度"才推一下，平均加速度 = 期望值
    private float apAccum;
    // 持续按住 Ctrl：直线畅通 + 没在刹车 + 没明显超速就按住（每 10 tick 决策一次，状态稳住不闪）
    private boolean apBoostClear = true;
    /** 巡航中是否正按着 Ctrl（给旋转特效等视觉用，input 只在推的那 tick 置位） */
    private boolean apBoostHeld;
    public float spinAngle;
    public float prevSpinAngle;
    public float swayIntensity;
    public float swayPhase;
    public float prevSwayPhase;
    public float bobPhase;
    public float prevBobPhase;
    public float wobbleAmp; // 度 = 悬停基础 + 急停窜高
    public float bobAmp; // 格
    public float hoverFactor; // 0~1 缓动
    private float prevHSpeed;
    /** 客户端循环声已起（RwfLoopSound）；骑手不是本地玩家时由钩子清掉 */
    public boolean loopSoundStarted;
    private UUID tardisIdCache;

    public RwfTardisEntity(EntityType<RwfTardisEntity> type, Level level) {
        super(type, level);
        this.blocksBuilding = true;
        // noGravity 才能豁免 ServerGamePacketListener 的"悬浮载具"踢人检查
        this.setNoGravity(true);
    }

    public void setup(BlockState lower, BlockState upper, CompoundTag lowerBe, CompoundTag upperBe, UUID tardisId, float startY) {
        CompoundTag payload = new CompoundTag();
        payload.store("lower_state", BlockState.CODEC, lower);
        payload.store("upper_state", BlockState.CODEC, upper);
        payload.store("lower_be", CompoundTag.CODEC, lowerBe);
        payload.store("upper_be", CompoundTag.CODEC, upperBe);
        payload.store("tardis_id", UUIDUtil.CODEC, tardisId);
        this.getEntityData().set(DATA_PAYLOAD, payload);
        this.startY = startY;
        this.soundTicks = RWF_SOUND_INTERVAL; // 首个服务端 tick 立即响
    }

    @Override
    protected void defineSynchedData(SynchedEntityData.Builder builder) {
        builder.define(DATA_PAYLOAD, new CompoundTag());
        builder.define(DATA_THROTTLE, 1); // 服务端首刻同步覆盖
        builder.define(DATA_HANDBRAKE, 3);
        builder.define(DATA_AUTOPILOT, new CompoundTag());
        builder.define(DATA_PHASING, false);
    }

    @Override
    public CompoundTag doctor_m$payload() {
        return this.getEntityData().get(DATA_PAYLOAD);
    }

    public UUID doctor_m$tardisId() {
        if (this.tardisIdCache == null) {
            this.tardisIdCache = this.doctor_m$payload().read("tardis_id", UUIDUtil.CODEC).orElse(null);
        }
        return this.tardisIdCache;
    }

    public boolean isAutopilotActive() {
        return !this.getEntityData().get(DATA_AUTOPILOT).isEmpty();
    }

    public boolean isPhasing() {
        return this.getEntityData().get(DATA_PHASING);
    }

    /** 目的地 {x, y, z}，没在巡航返回 null */
    public int[] autopilotTarget() {
        return readTarget(this.getEntityData().get(DATA_AUTOPILOT));
    }

    private static int[] readTarget(CompoundTag t) {
        return t.isEmpty() ? null : new int[]{t.getInt("x").orElse(0), t.getInt("y").orElse(0), t.getInt("z").orElse(0)};
    }

    // ================================================================
    // tick
    // ================================================================

    @Override
    public void tick() {
        this.baseTick();
        if (this.level().isClientSide()) {
            this.tickClient();
        } else if (this.level() instanceof ServerLevel server) {
            this.tickServer(server);
        }
    }

    private void tickClient() {
        if (!this.isLocalInstanceAuthoritative()) {
            this.setDeltaMovement(Vec3.ZERO); // 旁观：位置靠服务端同步
            this.prevSpinAngle = this.spinAngle;
            this.spinAngle += SPIN_BASE;
            this.prevSwayPhase = this.swayPhase;
            this.swayPhase += SWAY_PHASE_SPEED;
            this.prevBobPhase = this.bobPhase;
            this.bobPhase += BOB_PHASE_SPEED;
            this.wobbleAmp = BASE_WOBBLE;
            this.bobAmp = BOB_AMPLITUDE;
            return;
        }
        boolean phasing = this.isPhasing();
        this.noPhysics = phasing; // 船穿墙（move 跳过碰撞）
        LivingEntity pilot = this.getControllingPassenger();
        if (pilot != null) pilot.noPhysics = phasing; // 骑手是船的一部分，碰撞一起翻
        if (this.isAutopilotActive()) this.tickAutopilot();
        this.applyFlightPhysics();
        this.move(MoverType.SELF, this.getDeltaMovement());
        float h = (float) this.getDeltaMovement().horizontalDistance();
        this.tickSpin(h);
        this.tickSwayBob(h);
        // 采样下一 tick 输入（common 类不碰客户端类，全走钩子；巡航中键盘让给电脑）
        if (!this.isAutopilotActive() && clientTickHook != null) clientTickHook.accept(this);
    }

    /**
     * 电脑接管（客户端每 tick，物理之前跑）：算输入 + 目标航向。
     *
     * <p>巡航高度自适应（取代固定 300）：目的地 + min(120, 距离×0.12)，再加近端 hoist（水/坡）；
     * 目的地高度 = 地表方块上方固定格数（服务端设定航线时读真实地表，临门 160 格内再复查一次，
     * 所以这里是"贴着真实地面"的目标，不再有人为下限）；
     * 服务端沿途地形采样（tag.cruise_y，可选）更高就跟着抬——翻山一次抬够，不反复爬。
     *
     * <p>进场三段（电影感）：
     * - 高空段（距目的地 > 俯冲起点）：大增益快速爬到巡航高度满速赶路；
     * - 俯冲段（俯冲起点→40 格）：ease-in 曲线（p²，远端缓近端陡）"从上往下快速压"向目标高度；
     *   俯冲起点 = 落差 × 2.5 钳 [50, 160]：短途落差小，几乎贴着目标高度直接进场；
     * - 末端（<40 格）：闭环收敛"稳稳刹住"，温和上限 0.5。
     * 垂直：期望垂直速度 = -高度差 × 增益，闭环控制不会过冲；巡航上限 1.6/tick。
     * 水平：速度上限 = min(巡航 3.0, 0.35√距离, 0.06·距离)，末端提前 10% 收油；
     * 推进 = Σ-Δ 调制（期望加速度 = 速度差 × 0.8，攒够一记推力才推，均速 ≈ 上限 97.5%，不再超速过冲）；
     * 直线畅通 + 没在刹车时持续按住 Ctrl（推力 ×1.5；踩 Shift 的 tick 门控掉防全力俯冲；明显超速 / 有障碍才松），每 10 tick 探一次前方。
     * 绕行：每 5 tick 探一次直达线，畅通提前回正（不死等 40 tick）。
     */
    private void tickAutopilot() {
        CompoundTag tag = this.getEntityData().get(DATA_AUTOPILOT);
        int[] t = readTarget(tag);
        if (t == null) return;
        int hoist = tag.getInt("hoist").orElse(0); // 临时抬升（越水/上坡）

        // 绕行指令：换 id → 重新计时。0 = 无指令（服务端改写 hoist 等不会误触发）
        int escId = tag.getInt("esc_id").orElse(0);
        if (escId != 0 && escId != this.escapeSeenId) {
            this.escapeSeenId = escId;
            this.escapeTicksLeft = AP_ESCAPE_TICKS;
        }
        boolean escaping = this.escapeTicksLeft > 0;
        if (escaping) this.escapeTicksLeft--;

        // ★ 聪明回正：绕行开始 10 tick 后，每 5 tick 探直达线，畅通提前收尾
        if (escaping && this.escapeTicksLeft < AP_ESCAPE_TICKS - 10
                && this.tickCount % 5 == 0 && this.directLineClear(t)) {
            this.escapeTicksLeft = Math.min(this.escapeTicksLeft, 3); // 3 tick 缓动收尾
        }

        int ex = escaping ? tag.getInt("esc_x").orElse(0) : 0;
        int ey = escaping ? tag.getInt("esc_y").orElse(0) : 0;
        int ez = escaping ? tag.getInt("esc_z").orElse(0) : 0;

        // 行进方向（绕行时朝出口）
        double dx = t[0] - this.getX();
        double dz = t[2] - this.getZ();
        double dist = Math.hypot(dx, dz);
        double hx = escaping ? ex : dx;
        double hz = escaping ? ez : dz;
        boolean hasHorizontal = escaping ? (ex != 0 || ez != 0) : dist > 1.0e-3;
        if (hasHorizontal) {
            this.autoYaw = Mth.wrapDegrees((float) (Math.atan2(hz, hx) * 180.0 / Math.PI) - 90.0F);
        }

        // ===== 垂直：分段进场曲线 =====
        double ceiling = this.level().getMinY() + this.level().getHeight() - 20.0;
        // 自适应巡航高度：距离越远抬得越高；服务端沿途地形采样（cruise_y，可选）更高就翻山一次抬够
        double cruiseHint = escaping ? 0.0 : tag.getInt("cruise_y").orElse(0);
        double adaptive = Math.max(t[1] + Math.min(AP_ALT_MAX, AP_ALT_GAIN * dist), t[1] + AP_MIN_CLEARANCE);
        double highY = Math.min(ceiling, Math.max(adaptive, cruiseHint + AP_MIN_CLEARANCE) + hoist);
        // 俯冲起点随落差伸缩：落差大早俯冲，落差小直接贴着目标进场
        double diveStart = Mth.clamp((highY - t[1]) * AP_DIVE_START_GAIN,
                AP_DIVE_START_MIN, AP_DIVE_START_MAX);
        double targetY;
        float vyGain;
        float vyCap;
        if (escaping) {
            targetY = this.getY(); // 绕行垂直只听 ey，dy 无意义
            vyGain = AP_VY_GAIN;
            vyCap = MAX_VERTICAL;
        } else if (dist > diveStart) {
            targetY = highY; // 高空段：快速爬到巡航高度
            vyGain = AP_CLIMB_GAIN;
            vyCap = AP_DIVE_VY_CAP;
        } else if (dist > AP_BRAKE_DIST) {
            // 俯冲段：ease-in（先缓后陡）从 highY 压向目标高度
            double p = 1.0 - (dist - AP_BRAKE_DIST) / (diveStart - AP_BRAKE_DIST);
            p *= p;
            targetY = highY + (t[1] - highY) * p;
            vyGain = AP_DIVE_GAIN;
            vyCap = AP_DIVE_VY_CAP;
        } else {
            targetY = t[1]; // 末端：闭环收敛"稳稳刹住"
            vyGain = AP_BRAKE_GAIN;
            vyCap = MAX_VERTICAL;
        }
        double dy = escaping ? 0.0 : this.getY() - targetY;
        double vyNow = this.getDeltaMovement().y;
        float desiredVy = escaping ? (float) Math.signum(ey) * MAX_VERTICAL
                : (float) Mth.clamp(-dy * vyGain, -vyCap, vyCap);
        boolean up = desiredVy > vyNow + AP_VY_EPS;
        boolean down = desiredVy < vyNow - AP_VY_EPS;

        // ===== 水平：上限 + Σ-Δ 推进 + 持续按住 Ctrl =====
        float speed = (float) this.getDeltaMovement().horizontalDistance();
        float cap = escaping ? AP_ESCAPE_SPEED
                : Math.min(AP_CRUISE_SPEED, Math.min(0.35F * (float) Math.sqrt(dist), AP_TURN_CAP_GAIN * (float) dist));
        // 近端 hoist（水/坡）爬升时限速转得过来；远端高空爬升满速冲
        if (up && !escaping && dist <= diveStart) cap = Math.min(cap, AP_CLIMB_SPEED);
        boolean overhead = !escaping && dist < AP_OVERHEAD_DIST;
        // 刹车只在末端（<40 格）：提前 10% 收油 + Shift 刹停，"稳稳刹住"靠这个。
        // 远端不靠 Shift 刹超速——Σ-Δ 到上限自动停推，余速交给摩擦就够；
        // 旧版远端"速度一超上限就踩刹车"会和推进纹波打架，每 5 tick 一推一刹（点油门抖动的来源）。
        boolean braking = !escaping && dist < AP_BRAKE_DIST && speed > cap * 0.9F;
        boolean fwdIntent = hasHorizontal && !overhead && !braking;
        boolean shiftNow = down || braking;

        // ---- 持续按住 Ctrl（每 10 tick 决策一次，状态稳住不闪）：直线畅通、没在刹车、没明显超速就一直按住 ----
        // 垂直控制是乒乓式的（down 每 1~2 tick 翻转），不能把它写进按住条件，否则跟着抖；
        // 物理里 Ctrl+Shift = 全力俯冲，所以真踩 Shift 的 tick 由下面的门控掐掉 Ctrl。
        if (this.tickCount % AP_BOOST_SCAN_TICKS == 0) {
            this.apBoostClear = this.boostLineClear(speed);
            // 直线畅通、没在刹车、没明显超速 → 按住；刹车 / 有障碍 / 超速 → 松
            this.apBoostHeld = fwdIntent && this.apBoostClear && speed < cap * AP_BOOST_RELEASE;
        }
        boolean ctrlNow = this.apBoostHeld && !shiftNow; // 本 tick 实际能不能按 Ctrl

        // ---- Σ-Δ 推进：期望加速度按"离上限的速度差"给，攒够一记推力才推一下 → 平均速度平滑逼近上限，不再脉冲 ----
        boolean fwd = false;
        if (fwdIntent && speed < cap) {
            float accelAvail = ACCEL * this.currentThrustMult() * (ctrlNow ? BOOST_ACCEL_MULT : 1.0F);
            this.apAccum += (float) Mth.clamp((cap - speed) * AP_ACCEL_GAIN, 0.0, accelAvail);
            if (this.apAccum >= accelAvail) {
                this.apAccum -= accelAvail;
                fwd = true;
            }
        } else {
            this.apAccum = 0.0F; // 不推进时清空，别攒出一记大推力
        }
        // 全力俯冲：高于目标 30+ 且没在推进时 Ctrl+Shift 全压（巡航上限版），末端交给闭环
        this.setInput(fwd, false, false, false, up, shiftNow,
                (ctrlNow && fwd) || (!escaping && down && dy > 30.0 && !fwdIntent));
    }

    /**
     * ★ 客户端：沿当前航向的直线是否畅通（截 max(16, 速度×8) 格，船眼高度）——
     * 决定要不要按住 Ctrl：有障碍先松，留出刹车距离。每 10 tick 探一次，不每 tick 浪费。
     */
    private boolean boostLineClear(float speed) {
        Vec3 dir = Vec3.directionFromRotation(0.0F, this.autoYaw);
        Vec3 eye = this.position().add(0.0, 1.0, 0.0);
        Vec3 end = eye.add(dir.scale(Math.max(16.0, speed * AP_BOOST_LOOKAHEAD)));
        return this.level().clip(new ClipContext(eye, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, this)).getType() == HitResult.Type.MISS;
    }

    /** ★ 客户端：当前位置朝目的地的直线（截 32 格）是否畅通——绕行提前回正用。 */
    private boolean directLineClear(int[] t) {
        double dx = t[0] + 0.5 - this.getX();
        double dz = t[2] + 0.5 - this.getZ();
        double len = Math.hypot(dx, dz);
        if (len < 1.0e-3) return true;
        Vec3 dir = new Vec3(dx / len, 0.0, dz / len);
        Vec3 eye = this.position().add(0.0, 1.0, 0.0);
        Vec3 end = eye.add(dir.scale(Math.min(32.0, len)));
        return this.level().clip(new ClipContext(eye, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, this)).getType() == HitResult.Type.MISS;
    }

    /** 自转：空中 = 基础 + 速度加成（封顶全速值）；贴地停转并收回最近整圈（交棒坠落实体时视觉无缝）。 */
    private void tickSpin(float hSpeed) {
        this.prevSpinAngle = this.spinAngle;
        if (this.onGround()) {
            float target = Math.round(this.spinAngle / 360.0F) * 360.0F;
            float diff = target - this.spinAngle;
            this.spinAngle += Math.signum(diff) * Math.min(Math.abs(diff), SPIN_ALIGN_RATE);
        } else {
            // 巡航时用"按住 Ctrl"的持续状态（推进是 Σ-Δ 间歇推的，直接读 input 会一闪一闪）
            float boost = (this.input[6] && this.input[0])
                    || (this.isAutopilotActive() && this.apBoostHeld) ? SPIN_BOOST : 0.0F;
            this.spinAngle += SPIN_BASE + Math.min(SPIN_GAIN * hSpeed, SPIN_SPEED_CAP) + boost;
        }
    }

    /** 摇晃 = 悬停基础 + 急停窜高（0.94/tick 衰减）；悬停因子 0.15/tick 缓动，振幅不跳变。 */
    private void tickSwayBob(float h) {
        float decel = this.prevHSpeed - h;
        this.prevHSpeed = h;
        this.swayIntensity = Mth.clamp(this.swayIntensity + Math.max(decel, 0.0F) * SWAY_DECEL_GAIN, 0.0F, MAX_SWAY);
        this.swayIntensity *= SWAY_DECAY;
        float still = 1.0F - Mth.clamp(h / STILL_SPEED, 0.0F, 1.0F);
        float target = this.onGround() ? 0.0F : still;
        this.hoverFactor += (target - this.hoverFactor) * 0.15F;
        this.prevSwayPhase = this.swayPhase;
        this.swayPhase += SWAY_PHASE_SPEED;
        this.prevBobPhase = this.bobPhase;
        this.bobPhase += BOB_PHASE_SPEED;
        this.wobbleAmp = BASE_WOBBLE * this.hoverFactor + this.swayIntensity;
        this.bobAmp = BOB_AMPLITUDE * this.hoverFactor;
    }

    private void tickServer(ServerLevel server) {
        // 档位每刻自愈同步（所有变更源不用逐处通知）
        TardisData controls = TardisManager.get(server.getServer(), this.doctor_m$tardisId());
        if (controls != null) {
            int tier = controls.throttle();
            if (this.getEntityData().get(DATA_THROTTLE) != tier) this.getEntityData().set(DATA_THROTTLE, tier);
            int hb = controls.handbrake();
            if (this.getEntityData().get(DATA_HANDBRAKE) != hb) this.getEntityData().set(DATA_HANDBRAKE, hb);
        }
        this.noPhysics = this.isPhasing(); // 服务端自己的碰撞判定/解除合法性看它
        LivingEntity controller = this.getControllingPassenger();
        if (controller == null || controller.isRemoved()) {
            if (++this.noRiderTicks >= NO_RIDER_GRACE) this.swapToFalling(server);
            return;
        }
        this.noRiderTicks = 0;
        controller.noPhysics = this.isPhasing();
        if (controller instanceof ServerPlayer sp) {
            sp.resetFallDistance(); // 下坐骑瞬间没有累积坠落
            if (this.isPhasing()) {
                // 人在方块里原版每秒窒息 1 点；抗性 V（100% 减伤，无图标无粒子）兜底
                sp.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, 40, 4, false, false));
            }
        }
        this.tickRam(server, controller); // 撞大运咯
        if (this.isAutopilotActive()) {
            if (this.isPhasing() && this.phaseByAutopilot) {
                // 穿墙中累计位移（prevX 在 tickServer 末尾才更新）——RwfManager 判"穿过去了没"
                this.autopilotPhaseTravel += Math.sqrt(this.distanceToSqr(this.prevX, this.prevY, this.prevZ));
            }
            RwfManager.ensureAutopilotThrottle(server.getServer(), controls);
            RwfManager.tickAutopilot(this, controller instanceof ServerPlayer sp ? sp : null);
        }
        this.tickFlightSound(server);
        // 着地判定：脚下有碰撞 + 位置缓变 → 触地即开窗
        boolean slow = this.distanceToSqr(this.prevX, this.prevY, this.prevZ) < 1.0e-3; // < 0.03 格/tick
        boolean supported = !server.noCollision(this, this.getBoundingBox().move(0.0, -0.125, 0.0));
        if (supported) {
            if (this.airTicks >= LANDING_SOUND_MIN_AIR_TICKS) this.playLandingSound(server);
            this.airTicks = 0;
        } else {
            this.airTicks++;
        }
        if (slow && supported) {
            if (this.settledTicks < EXIT_WINDOW_TICKS) this.settledTicks = EXIT_WINDOW_TICKS;
            else this.settledTicks++;
        } else {
            this.settledTicks = Math.max(0, this.settledTicks - 2); // 离地 <1s 关严，防擦地闪烁
        }
        if (this.settledTicks >= EXIT_WINDOW_TICKS && this.settledTicks % 20 == 0 && controller instanceof ServerPlayer sp) {
            sp.sendOverlayMessage(EXIT_PROMPT);
        }
        this.prevX = this.getX();
        this.prevY = this.getY();
        this.prevZ = this.getZ();
    }

    /**
     * 撞大运咯：上一刻 → 这一刻的水平扫掠盒里有活物，且水平速度 ≥ 门槛 → 挨一下。
     * 伤害 = 基础 + (速度 − 门槛) × 系数；沿飞行方向撞飞，力度随速度。
     * 首刻 prev = 0 不算；穿墙（半去物质化）不撞。伤害源 = 骑手：PVP 规则、击杀归属跟原版走。
     */
    private void tickRam(ServerLevel server, LivingEntity rider) {
        if (!this.ramCooldown.isEmpty()) {
            this.ramCooldown.values().removeIf(t -> t <= this.tickCount);
        }
        if (this.tickCount < 2 || this.isPhasing()) return;
        double dx = this.getX() - this.prevX;
        double dz = this.getZ() - this.prevZ;
        double hs = Math.hypot(dx, dz);
        if (hs < RAM_MIN_SPEED) return;
        AABB swept = this.getBoundingBox().expandTowards(-dx, 0.0, -dz).inflate(RAM_SWEEP_PAD);
        List<LivingEntity> hits = server.getEntitiesOfClass(LivingEntity.class, swept, e -> this.canRam(e, rider));
        if (hits.isEmpty()) return;
        float damage = RAM_BASE_DAMAGE + ((float) hs - RAM_MIN_SPEED) * RAM_DAMAGE_PER_SPEED;
        float knock = Math.min(RAM_KNOCKBACK_MAX, RAM_KNOCKBACK_BASE + (float) hs * RAM_KNOCKBACK_PER_SPEED);
        DamageSource source = rider != null ? server.damageSources().source(DAMAGE_RWF_RAM, rider)
                : server.damageSources().source(DAMAGE_RWF_RAM);
        double nx = dx / hs;
        double nz = dz / hs;
        for (LivingEntity e : hits) {
            this.ramCooldown.put(e.getId(), this.tickCount + RAM_COOLDOWN_TICKS);
            if (e.hurtServer(server, source, damage)) {
                e.knockback(knock, -nx, -nz, source, 0.7F);
                server.sendParticles(ParticleTypes.CRIT, e.getX(), e.getY(0.5), e.getZ(), 12, 0.3, 0.3, 0.3, 0.3);
            }
        }
        server.playSound(null, this.getX(), this.getY(), this.getZ(),
                SoundEvents.PLAYER_ATTACK_STRONG, SoundSource.PLAYERS, 1.0F, 0.7F);
    }

    /** 撞击目标筛选：活的、非旁观；自己箱子里的骑手不算；别的 TARDIS 的驾驶员不撞；冷却中不撞 */
    private boolean canRam(LivingEntity e, LivingEntity rider) {
        if (e == rider || e.getVehicle() == this || !e.isAlive() || e.isSpectator()) return false;
        if (e.getVehicle() instanceof RwfTardisEntity) return false;
        Integer until = this.ramCooldown.get(e.getId());
        return until == null || until <= this.tickCount;
    }

    /** 循环声：每周期内外各一发；外声位置固定，给旁观者，骑手排除（他听客户端 RwfLoopSound）。 */
    private void tickFlightSound(ServerLevel server) {
        if (++this.soundTicks < RWF_SOUND_INTERVAL) return;
        this.soundTicks = 0;
        TardisData data = TardisManager.get(server.getServer(), this.doctor_m$tardisId());
        if (data == null) return;
        Entity rider = this.getControllingPassenger();
        TardisFlightEffects.playRwfLoop(server.getServer(), data, this.level().dimension(),
                this.position(), RWF_LOOP_SOUND, 0.8F, 1.0F, rider instanceof ServerPlayer sp ? sp : null);
    }

    /** 落地音效：复用内外播音工具，单发 */
    private void playLandingSound(ServerLevel server) {
        TardisData data = TardisManager.get(server.getServer(), this.doctor_m$tardisId());
        if (data == null) return;
        TardisFlightEffects.playRwfLoop(server.getServer(), data, this.level().dimension(),
                this.position(), DMSounds.FALL, 1.0F, 1.0F, null);
    }

    /**
     * 飞行物理（客户端跑）：创造飞行同款的"加速 + 摩擦"，惯性大。
     * 推力朝视线方向（往哪看按 W 推力立刻朝哪，不用等箱子转头），速度靠 DRAG 慢慢磨，
     * 转向时画弧线漂过去；A/D 平移。S 微倒 / Shift 刹车 / 垂直 / 贴地摩擦 / 钳速与原版一致。
     * 速度倍率 = 油门（0 悬停 / 1 原手感 / +35% 每档）× 手刹（拉满 ×1，每松一档 ×2）× 穿墙减半，钳在 HARD_MAX_SPEED。
     *
     * <p>巡航特化（isAutopilotActive）：垂直钳放宽到俯冲上限 1.6（速度由 tickAutopilot 闭环控，
     * 这里只是安全网）；水平上限交给巡航 cap 曲线——档位只调加速度（机动档小加速好控、
     * 冲刺档大加速快到速），不然精确档会把 3.0 瞬间钳到 1.4。
     */
    private void applyFlightPhysics() {
        boolean fwd = this.input[0], back = this.input[1];
        boolean left = this.input[2], right = this.input[3];
        boolean up = this.input[4], shift = this.input[5], ctrl = this.input[6];
        boolean anyDir = fwd || back || left || right;
        // 档位倍率（油门 × 手刹 × 穿墙）——和巡航调制器共用同一份算法，别各算各的
        float tierMult = this.currentThrustMult();
        // 航向 = 巡航时电脑的航向，人工 = 骑手视线
        float yaw = this.isAutopilotActive() ? this.autoYaw
                : this.getControllingPassenger() instanceof Player pilot ? pilot.getYHeadRot() : this.getYRot();
        // 推力：沿视线方向加速度，A/D 平移；速度靠惯性慢慢拐过来
        float accel = (fwd ? ACCEL * tierMult * (ctrl ? BOOST_ACCEL_MULT : 1.0F) : 0.0F)
                - (back ? REVERSE_ACCEL * tierMult : 0.0F);
        float strafe = ((right ? 1.0F : 0.0F) - (left ? 1.0F : 0.0F)) * STRAFE_ACCEL * tierMult;
        Vec3 forward = Vec3.directionFromRotation(0.0F, yaw);
        Vec3 rightDir = Vec3.directionFromRotation(0.0F, yaw + 90.0F);
        Vec3 vel = this.getDeltaMovement().add(
                forward.x * accel + rightDir.x * strafe, 0.0,
                forward.z * accel + rightDir.z * strafe);
        // Shift 单独 = 全力刹车，线性削减
        if (shift && !anyDir && !ctrl) {
            double h = vel.horizontalDistance();
            if (h > 1.0e-4) {
                double nh = Math.max(0.0, h - BRAKE_ACCEL);
                vel = new Vec3(vel.x * nh / h, vel.y, vel.z * nh / h);
            }
        }
        // 垂直：Space 升 / Shift 任何时候带降 / Ctrl+Shift 压满（巡航中 = 俯冲上限）
        double vy = vel.y + (up ? VERTICAL_ACCEL : 0.0) + (shift ? -VERTICAL_ACCEL : 0.0);
        if (shift && ctrl) vy = -(this.isAutopilotActive() ? AP_DIVE_VY_CAP : MAX_VERTICAL);
        vel = new Vec3(vel.x * DRAG, vy * DRAG, vel.z * DRAG);
        if (this.onGround()) vel = vel.multiply(GROUND_FRICTION, 1.0, GROUND_FRICTION);
        double h = vel.horizontalDistance();
        float maxSpeed = MAX_SPEED * tierMult;
        // 巡航速度由 tickAutopilot 的 cap 曲线管，不受档位钳
        if (this.isAutopilotActive()) maxSpeed = HARD_MAX_SPEED;
        if (h > maxSpeed && h > 1.0e-4) {
            if (tierMult <= 0.0F) { // 0 档收油线性滑行到停（急停留给 Shift）
                double nh = Math.max(0.0, h - BRAKE_ACCEL);
                vel = new Vec3(vel.x * nh / h, vel.y, vel.z * nh / h);
            } else {
                vel = vel.multiply(maxSpeed / h, 1.0, maxSpeed / h);
            }
        }
        // 垂直钳制：巡航放宽到俯冲上限（闭环控速，这里只是安全网）
        float vCap = this.isAutopilotActive() ? AP_DIVE_VY_CAP : MAX_VERTICAL;
        vel = new Vec3(vel.x, Mth.clamp(vel.y, -vCap, vCap), vel.z);
        this.setDeltaMovement(vel);
        // 箱子朝向平滑跟上视线（有方向输入时），纯视觉
        if (anyDir) {
            this.setYRot(this.getYRot() + Mth.wrapDegrees(yaw - this.getYRot()) * YAW_FOLLOW);
        }
    }

    /** 油门档位 → 水平速度/加速度倍率 */
    private static float tierMultiplier(int tier) {
        return tier <= 0 ? 0.0F : 1.0F + 0.35F * (tier - 1);
    }

    /** 当前推力倍率 = 油门 × 手刹（拉满 ×1，每松一档 ×2）× 穿墙减半，钳在硬上限倍率。 */
    private float currentThrustMult() {
        int hbTier = Mth.clamp(this.getEntityData().get(DATA_HANDBRAKE), 0, 3);
        float hbMult = 1 << (3 - hbTier); // 3→1 2→2 1→4 0→8
        float phaseMult = this.isPhasing() ? PHASE_SPEED_MULT : 1.0F;
        return Math.min(tierMultiplier(this.getEntityData().get(DATA_THROTTLE)) * hbMult * phaseMult,
                HARD_MAX_SPEED / MAX_SPEED);
    }

    // ================================================================
    // 退出 / 交棒
    // ================================================================

    /** Mixin 调：骑乘中按 Shift。窗口开着 → 退出；否则吞掉。 */
    public void handleShiftPress(ServerPlayer player) {
        if (this.settledTicks >= EXIT_WINDOW_TICKS) RwfManager.exit(player, this);
    }

    /** 断线/被踢下坐骑：交棒坠落实体 */
    private void swapToFalling(ServerLevel server) {
        if (FallingTardisExteriorEntity.spawnFromRwf(server, this.getX(), this.getY(), this.getZ(),
                this.getDeltaMovement(), this.startY, this.doctor_m$payload()) != null) {
            RwfManager.markExited(server.getServer(), this.doctor_m$tardisId());
            this.discard();
        }
        // spawn 失败下一 tick 重试——绝不丢 TARDIS
    }

    /** 主动退出：原地交棒（坠落实体下一两 tick 自己 tryLand） */
    public void handOffToLanding() {
        if (this.level() instanceof ServerLevel server
                && FallingTardisExteriorEntity.spawnFromRwf(server, this.getX(), this.getY(), this.getZ(),
                Vec3.ZERO, this.startY, this.doctor_m$payload()) != null) {
            this.discard();
        }
    }

    @Override
    protected void onBelowWorld() {
        // 虚空里也要交棒（坠落实体会冻结在 minY-8）
        if (this.level() instanceof ServerLevel server) this.swapToFalling(server);
        else this.discard();
    }

    // ================================================================
    // 骑乘
    // ================================================================

    @Override
    public LivingEntity getControllingPassenger() {
        Entity first = this.getFirstPassenger();
        return first instanceof Player p ? p : null;
    }

    @Override
    protected boolean canAddPassenger(Entity passenger) {
        return this.getPassengers().isEmpty() && passenger instanceof ServerPlayer;
    }

    @Override
    protected Vec3 getPassengerAttachmentPoint(Entity passenger, EntityDimensions dimensions, float scale) {
        // TARDIS 包着玩家：脚离箱底 0.1，眼高 1.72 仍在 2 格箱内，人的碰撞箱整体落在船里
        return new Vec3(0.0, 0.1, 0.0);
    }

    @Override
    public Vec3 getDismountLocationForPassenger(LivingEntity passenger) {
        // 强制下坐骑（死亡等）落在箱顶
        return new Vec3(this.getX(), this.getBoundingBox().maxY, this.getZ());
    }

    public void setInput(boolean forward, boolean backward, boolean left, boolean right,
                         boolean ascend, boolean shift, boolean boost) {
        this.input[0] = forward;
        this.input[1] = backward;
        this.input[2] = left;
        this.input[3] = right;
        this.input[4] = ascend;
        this.input[5] = shift;
        this.input[6] = boost;
    }

    // ================================================================
    // 伤害 / 存档
    // ================================================================

    @Override
    public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
        return false; // 飞行中的 TARDIS 不可击落
    }

    @Override
    protected void removePassenger(Entity passenger) {
        super.removePassenger(passenger);
        if (passenger instanceof ServerPlayer sp) sp.resetFallDistance(); // 速降后退出别当场摔死
        // 骑手的碰撞是跟船借的，下坐骑还回去
        passenger.noPhysics = passenger.isSpectator();
    }

    @Override
    protected void addAdditionalSaveData(ValueOutput output) {
        output.store("rwf_payload", CompoundTag.CODEC, this.doctor_m$payload());
        if (!Float.isNaN(this.startY)) output.store("start_y", Codec.FLOAT, this.startY);
        CompoundTag ap = this.getEntityData().get(DATA_AUTOPILOT);
        if (!ap.isEmpty()) output.store("rwf_autopilot", CompoundTag.CODEC, ap); // 重启续巡航
        if (this.isPhasing()) output.store("rwf_phasing", Codec.BOOL, true); // 穿墙中存档别变卡死
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        input.read("rwf_payload", CompoundTag.CODEC)
                .ifPresent(tag -> this.getEntityData().set(DATA_PAYLOAD, tag));
        this.startY = input.read("start_y", Codec.FLOAT).orElse(Float.NaN);
        input.read("rwf_autopilot", CompoundTag.CODEC).ifPresent(tag -> {
            this.getEntityData().set(DATA_AUTOPILOT, tag);
            this.autopilotHoist = tag.getInt("hoist").orElse(0); // 服务端镜像从 tag 恢复，不然第一次写 tag 会把抬升抹了
        });
        this.getEntityData().set(DATA_PHASING, input.read("rwf_phasing", Codec.BOOL).orElse(false));
    }
}