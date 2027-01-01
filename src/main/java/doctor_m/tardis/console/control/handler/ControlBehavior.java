package doctor_m.tardis.console.control.handler;

import doctor_m.tardis.data.TardisData;
import doctor_m.tardis.entities.ConsoleControlEntity;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * 控件的行为（合并自原 {@code ControlBehavior} + 抽象类 {@code ControlHandler}）。
 *
 * <p>合并后的接口既是 {@code @FunctionalInterface}（保留 lambda 一行注册），
 * 又通过 default 方法支持覆写 {@link #canInteract}。
 *
 * <h2>加新控件</h2>
 * <pre>{@code
 * public static final ControlType TELEPORT = ControlTypes.register(
 *         new ControlType("teleport", 1, 0.3f, TierMode.CLAMP)
 *                 .behavior((level, data, entity, player, click, oldTier, newTier) -> {
 *                     // 挡位变化时做什么
 *                 }));
 * }</pre>
 *
 * <h2>回调参数</h2>
 * <ul>
 *   <li>{@code entity} —— 触发变化的控件实体（可读骨骼名 / 挡位）</li>
 *   <li>{@code player} —— 触发交互的玩家。用于动作栏 / 聊天反馈；
 *       广播类回调（如多控制台同步）里它只是"操作者"，不是唯一的观察者</li>
 *   <li>{@code click}  —— 本次交互类型。坐标类控件靠它区分加/减；
 *       普通控件用不到时忽略即可（挡位变化本身已含方向信息）</li>
 * </ul>
 */
@FunctionalInterface
public interface ControlBehavior {

    /**
     * 挡位变化时的业务回调。<b>只在服务端调用。</b>
     *
     * @param level   服务端世界
     * @param data    该控件所属的 TARDIS
     * @param entity  触发变化的控件实体
     * @param player  触发交互的玩家
     * @param click   本次交互类型（右/左、是否潜行）
     * @param oldTier 变化前的挡位
     * @param newTier 变化后的挡位
     */
    void onTierChanged(ServerLevel level, TardisData data, ConsoleControlEntity entity,
                       @Nullable ServerPlayer player,
                       ClickType click, int oldTier, int newTier);

    /**
     * 交互前置检查。<b>返回 false 则挡位不推进、动画不播放。</b>
     *
     * <p>典型用途：燃料不够、TARDIS 正在飞行、玩家不是主人……默认放行。
     *
     * @return true 表示可以交互
     */
    default boolean canInteract(ServerPlayer player, ConsoleControlEntity entity, TardisData data) {
        return true;
    }

    /**
     * 点击交互时调用。<b>只在服务端调用。</b>
     *
     * <p>默认空实现：绝大多数控件只靠挡位变化（{@link #onTierChanged}）驱动业务，
     * 不需要额外的点击回调。无档位变化的控件（如单档"电脑"按钮）可覆写本方法，
     * 在 {@code ConsoleControlHandler} 检测到挡位未变时被调用。
     *
     * @param player  操作者
     * @param entity  被点击的控件实体
     * @param console 所属控制台方块实体（可读 appearanceId / tardisId）
     * @param data    该控件所属的 TARDIS
     */
    default void onClick(ServerPlayer player, ConsoleControlEntity entity,
                         doctor_m.block.entity.TardisConsoleBlockEntity console, TardisData data) {}

    /**
     * 目标档位夹取钩子：在 handler 算出新档位之后、写档位表之前，把目标档位
     * 夹回本控件此刻允许的范围。<b>只在服务端调用。</b>
     *
     * <p>夹取后的值若等于 {@code oldTier}，本次点击按「无变化」处理——
     * 不播动画、不触发 {@link #onTierChanged}（走 handler 的去重闸）。
     *
     * <p>典型用途：稳定器开启时手刹只许紧不许松（{@code HandbrakeBehavior}）、
     * 油门封顶第三档（{@code ThrottleBehavior}）。约束是<b>实时查</b>稳定器档位生效的，
     * 稳定器一关下一击自动恢复，无需清理。
     *
     * @param data 该控件所属的 TARDIS（跨控件约束查它，如 {@code data.stabilizer()}）
     * @param player 操作者；夹取被挡时可用动作栏反馈（广播类调用可能为 null）
     * @param click 本次点击类型
     * @param oldTier 当前档位
     * @param targetTier 按点击规则（±1 / 拉到顶 / 拉到底）算出的目标档位
     * @return 夹取后的目标档位；默认原样返回
     */
    default int limitTargetTier(TardisData data, @Nullable ServerPlayer player, ClickType click,
                                int oldTier, int targetTier) {
        return targetTier;
    }

    /**
     * ★ 动作栏反馈统一入口。sendOverlayMessage 走的是 overlay 通道，实测弹不出来
     * （维度控件一开始就是这么哑的）。所有点击反馈一律走这里，别再各写各的。
     */
    default void sendActionBar(@Nullable ServerPlayer player, Component message) {
        if (player != null) {
            player.connection.send(new ClientboundSetActionBarTextPacket(message));
        }
    }

    /** 空行为：控件只有动画、没有业务。 */
    ControlBehavior NONE = (level, data, entity, player, click, oldTier, newTier) -> {};
}
