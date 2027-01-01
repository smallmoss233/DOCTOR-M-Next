package doctor_m.tardis.console.control;

import doctor_m.tardis.console.control.behavior.*;
import doctor_m.tardis.console.control.handler.TierMode;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 控件类型的<b>唯一</b>注册表。
 *
 * <h2>档数声明的含义</h2>
 * <ul>
 * <li><b>1 档 = 脉冲式按钮</b>：点一次触发一次（维度切换、电脑、RWF、坐标增减、随机漂移）。
 * 框架会在 {@code ConsoleControlEntity#setControlConfig} 里把 1 档归一化成 2 档 CYCLE
 * ——因为框架只在“档位变化”时调 {@code onTierChanged}，1 档自身永远变不了。
 * 行为内部<b>不读</b> {@code oldTier}/{@code newTier}（方向靠 {@code click}，状态靠 TardisData），
 * 所以档数不是玩法上限，只是触发机制。</li>
 * <li><b>多档 = 真实挡位</b>：油门 5 档、手刹 4 档、罗盘 4 档、增量器 6 档……档位本身就是状态，
 * 存在 TardisData 里跨控制台共享。</li>
 * </ul>
 * 换句话说：<b>只声明你想要的玩法，触发机制交给框架。</b>以前坐标控件手写的
 * {@code 2 档 CYCLE} 老写法与新写法等价，已经全部统一成 1 档。
 *
 * <h2>加新控件</h2>
 * <pre>{@code
 * // 1. 写一个 handler/XxxBehavior.java（实现 ControlBehavior）
 * // 2. 在这里注册一行：
 *
 * // 脉冲式按钮（点一次触发一次）—— 声明 1 档
 * public static final ControlType XXX = register(
 *         new ControlType("xxx", 1, 0.2f, TierMode.CYCLE)
 *                 .behavior(new XxxBehavior()));
 *
 * // 真实挡位（档位即状态）—— 声明实际档数
 * public static final ControlType YYY = register(
 *         new ControlType("yyy", 5, 5.0f, TierMode.CLAMP)
 *                 .behavior(new YyyBehavior()));
 * }</pre>
 *
 * <p>别的模组也可以在初始化时调 {@link #register} 注册自己的类型。
 */
public final class ControlTypes {

    private ControlTypes() {}

    private static final Map<String, ControlType> REGISTRY = new LinkedHashMap<>();

    /** 油门：5 档长行程，带起飞/降落业务（受驻车制动联锁）。 */
    public static final ControlType THROTTLE = register(
            new ControlType("throttle", 5, 5.0f, TierMode.CLAMP)
                    .behavior(new ThrottleBehavior()));

    /** 手刹：3 档拉紧 + 0 档松开（共 4 个位置），每拉一档飞行航速减半。 */
    public static final ControlType HANDBRAKE = register(
            new ControlType("handbrake", 4, 1.2f, TierMode.CLAMP)
                    .behavior(new HandbrakeBehavior()));

    /** 驻车制动：2 档开关（拉起禁起飞，飞行中拉起坠机）。 */
    public static final ControlType PARKING_BRAKE = register(
            new ControlType("parking_brake", 2, 0.4f, TierMode.CLAMP)
                    .behavior(new ParkingBrakeBehavior()));

    /** 数值增量器：6 档 CYCLE，单次点击增量 1 → 100 000（上限）。 */
    public static final ControlType COORD_STEP = register(
            new ControlType("coord_step", 6, 0.8f, TierMode.CYCLE)
                    .behavior(new IncrementBehavior()));

    /** 降落朝向罗盘：4 档 CYCLE，档位 = 外壳下次降落的朝向（北→东→南→西顺时针）。 */
    public static final ControlType LANDING_FACING = register(
            new ControlType("landing_facing", 4, 0.6f, TierMode.CYCLE)
                    .behavior(new LandingFacingBehavior()));

    /** 稳定器：2 档开关。开启 = 手刹拉到顶且锁死，油门封顶第三档。 */
    public static final ControlType STABILIZER = register(
            new ControlType("stabilizer", 2, 0.4f, TierMode.CLAMP)
                    .behavior(new StabilizerBehavior()));

    /** 目的地 X 坐标：脉冲，每次点击 ±增量（方向由 click 决定）。 */
    public static final ControlType COORD_X = register(
            new ControlType("coord_x", 1, 0.15f, TierMode.CYCLE)
                    .behavior(new CoordinateBehavior(CoordinateBehavior.Axis.X)));

    /** 目的地 Y 坐标：同上。 */
    public static final ControlType COORD_Y = register(
            new ControlType("coord_y", 1, 0.15f, TierMode.CYCLE)
                    .behavior(new CoordinateBehavior(CoordinateBehavior.Axis.Y)));

    /** 目的地 Z 坐标：同上。 */
    public static final ControlType COORD_Z = register(
            new ControlType("coord_z", 1, 0.15f, TierMode.CYCLE)
                    .behavior(new CoordinateBehavior(CoordinateBehavior.Axis.Z)));

    /** 控制台电脑：脉冲，点击打开控制台主页面（外观 / 内饰 / 自动巡航）。 */
    public static final ControlType COMPUTER = register(
            new ControlType("computer", 1, 0.2f, TierMode.CYCLE)
                    .behavior(new ComputerBehavior()));

    /** 控制台 RWF：脉冲，点击进入/退出真实世界飞行（骑乘中回舱，不在骑乘则强制降落）。 */
    public static final ControlType RWF = register(
            new ControlType("rwf", 1, 0.2f, TierMode.CYCLE)
                    .behavior(new RwfBehavior()));

    /**
     * 维度切换：脉冲，左键 = 上一个、右键 = 下一个，在可前往维度列表里循环。
     * <p>可前往维度 = 已加载维度 − {@code doctor_m:tardis/<uuid>} 内部维度，按 ID 排序：
     */
    public static final ControlType DIMENSION = register(
            new ControlType("dimension", 1, 0.2f, TierMode.CYCLE)
                    .behavior(new DimensionBehavior()));

    /** 随机发生器：脉冲，点击在当前目标坐标基础上随机漂移；潜行右键撤回到外门坐标。 */
    public static final ControlType RANDOMIZER = register(
            new ControlType("randomizer", 1, 0.3f, TierMode.CYCLE)
                    .behavior(new RandomizerBehavior()));

    /** 注册一个类型。id 重复会抛异常。 */
    public static ControlType register(ControlType type) {
        ControlType prev = REGISTRY.putIfAbsent(type.id(), type);
        if (prev != null) {
            throw new IllegalStateException("Duplicate control type id: " + type.id());
        }
        return type;
    }

    /** 按 id 查找；未注册返回 null。 */
    public static @Nullable ControlType byId(String id) {
        return id == null ? null : REGISTRY.get(id);
    }

    /** 已注册的全部类型（不可变视图）。 */
    public static Map<String, ControlType> all() {
        return Collections.unmodifiableMap(REGISTRY);
    }
}