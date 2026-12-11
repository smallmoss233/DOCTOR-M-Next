package doctor_m.tardis.stp;

import java.util.*;

/**
 * 服务端 STP 去重账本（纯内存）：记录「哪个玩家已对哪个 TARDIS 发起过预加载」，
 * 供 {@link StpTrigger} 判断 request / release 是否需要真正执行，避免重复请求。
 *
 * <p>只做去重，不承载区块/票据状态——暖机票据在 {@link StpDeltaStream}，
 * 排队档位在 {@link StpChunkPump}，跟踪集合在 {@link StpShadowSync}。
 *
 * <p>服务器重启 = 状态清空 = 下次靠近重新预加载，这是正确行为。
 */
public final class StpServerState {
    private StpServerState() {}

    private static final Map<UUID, Set<UUID>> PLAYER_TO_TARDIS = new HashMap<>();

    /** 记一笔预载。@return 是否新增——false 表示已在账上，调用方跳过重复 request */
    public static boolean addPreloaded(UUID playerId, UUID tardisId) {
        return PLAYER_TO_TARDIS.computeIfAbsent(playerId, k -> new HashSet<>()).add(tardisId);
    }

    /** 销一笔预载。@return 是否真的移除了——false 表示本就不在账上 */
    public static boolean removePreloaded(UUID playerId, UUID tardisId) {
        Set<UUID> set = PLAYER_TO_TARDIS.get(playerId);
        if (set == null) return false;
        boolean removed = set.remove(tardisId);
        if (set.isEmpty()) PLAYER_TO_TARDIS.remove(playerId);
        return removed;
    }

    /** 某玩家当前账上的全部 TARDIS（只读快照，可安全遍历/持有；无记录返回空集）。 */
    public static Set<UUID> getPreloaded(UUID playerId) {
        Set<UUID> set = PLAYER_TO_TARDIS.get(playerId);
        return set == null ? Set.of() : Set.copyOf(set);
    }

    /** 玩家断线时清理。 */
    public static void clearPlayer(UUID playerId) {
        PLAYER_TO_TARDIS.remove(playerId);
    }

    /** TARDIS 被删除时清理所有玩家对它的引用（顺带摘掉因此变空的玩家条目）。 */
    public static void clearTardis(UUID tardisId) {
        for (Set<UUID> set : PLAYER_TO_TARDIS.values()) {
            set.remove(tardisId);
        }
        PLAYER_TO_TARDIS.entrySet().removeIf(e -> e.getValue().isEmpty());
    }

    public static void clearAll() {
        PLAYER_TO_TARDIS.clear();
    }
}