package doctor_m.tardis.data;

import com.mojang.serialization.Codec;
import net.minecraft.util.StringRepresentable;

/**
 * TARDIS 相位状态机 —— 相位类状态，互斥，驱动每 tick 推进。
 *
 * <pre>
 * POWER_OFF ──通电──► STANDBY ──油门>0──► TAKEOFF(去物质化) ──► FLYING
 * ▲                                        │
 * │                                   油门==0 / 稳定器抵达
 * │                                        ▼
 * └──物质化完成──────────── LANDING(物质化) ◄┘
 *
 * FLYING + 驻车制动拉起 ──► CRASHING(重力坠落，目的地/原地上空 64 格快速现形)
 *                              │ 撞地：砸半径 3 的坑，外门坐进坑底
 *                              ▼
 *                        CRASHED(维修 24000t = 1 游戏日，控制台冒烟冒火花)
 *                              │ 倒计时结束
 *                              ▼
 *                           STANDBY
 * </pre>
 *
 * <p>表现类修饰（警报等）不进本枚举：它们要能与任意相位叠加（坠毁+警报），
 * 做成 TardisData 上的独立标志位（待实现）。
 *
 * <h2>序列化兼容</h2>
 * {@link #CODEC} 对未知名字（含旧档的 {@code "landed"} —— 已由 STANDBY 取代，
 * 语义等价：通电且已着陆）一律回落 STANDBY，旧存档无损加载。相位序列化名
 * （takeoff/flying/landing/crashing/crashed）保持不变，中断的飞行/坠机重载后照常续跑。
 */
public enum TardisState implements StringRepresentable {

    /** 关机：断电。门锁死、控制台无响应（游戏内电源开关待实现，枚举先行占位）。 */
    POWER_OFF("power_off"),
    /** 待机：电源接通、已着陆。一切操作的起点。 */
    STANDBY("standby"),
    /** 起飞阶段 = 去物质化（DEMAT）：关门 → 外壳脉冲淡出 → 移除外壳。 */
    TAKEOFF("takeoff"),
    /** 飞行：推进位移、循环音效。 */
    FLYING("flying"),
    /** 降落阶段 = 物质化（MAT）：提前放外壳 → 脉冲淡入 → 落地回待机。 */
    LANDING("landing"),
    /** 坠机坠落：重力加速下坠，撞地砸坑。飞行相位——门锁、遥控器 busy。 */
    CRASHING("crashing"),
    /** 坠毁维修：撞地后维修 1 游戏日（24000t）。控制台冒烟冒火花，一切起飞被拒；门可开（人能出去）。 */
    CRASHED("crashed"),
    /** RWF（真实世界飞行）：实体化飞行中。属于飞行相位（门锁/传送同款约束）*/
    RWF("rwf");

    /**
     * 名字 → 状态：未知名字（含旧档 {@code "landed"}）一律回落 {@link #STANDBY}，
     * 解码永不失败 —— 兼容不依赖外层 optional 默认值是否吞错的行为。
     */
    public static final Codec<TardisState> CODEC = Codec.STRING.xmap(
            TardisState::bySerializedName,
            TardisState::getSerializedName);

    private final String name;

    TardisState(String name) { this.name = name; }

    @Override
    public String getSerializedName() { return name; }

    public static TardisState bySerializedName(String name) {
        for (TardisState s : values()) {
            if (s.name.equals(name)) return s;
        }
        return STANDBY;
    }

    /** 电源是否接通（关机 false；待机、飞行相位、坠毁维修均视为通电）。 */
    public boolean isPowered() { return this != POWER_OFF; }

    /**
     * 是否处于「活动相位」——驱动状态机 tick 与内饰维度保活。
     *
     * <p>★ 坠机两态也在内：CRASHING 要 tick 推进坠落，CRASHED 要 tick 走维修倒计时、
     * 且玩家可能蹲在舱里等修——内饰维度不能被卸载。
     * 语义已从「飞行相位」扩为「需要持续 tick 的相位」，消费方注意。
     */
    public boolean isFlightPhase() {
        return this == TAKEOFF || this == FLYING || this == LANDING
                || this == CRASHING || this == CRASHED;
    }

    /** 门是否可以打开 / 玩家是否可以穿门。坠毁维修期门必须能开——维修锁的是飞行，不是门。 */
    public boolean canOpenDoors() {
        return this == STANDBY || this == CRASHED;
    }
}