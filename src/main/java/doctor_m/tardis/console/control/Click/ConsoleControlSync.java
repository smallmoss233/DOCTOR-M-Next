package doctor_m.tardis.console.control.Click;

import doctor_m.network.DMPayloads;
import doctor_m.tardis.console.control.ControlConfig;
import doctor_m.tardis.entities.ConsoleControlEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 控件实体对账：把服务端现有实体对齐到客户端发来的控件列表。
 * 按骨骼名认领旧实体、只刷新 AABB 与配置，不全删重建——重建会丢客户端动画状态（转个方向控件跳回 0 档）。
 * 未被认领的实体说明该控件已不存在，discard。
 */
public final class ConsoleControlSync {

    private ConsoleControlSync() {}

    /**
     * @param tracked 服务端当前登记的实体列表；会被原地改写
     * @param entries 客户端发来的控件列表
     */
    public static void reconcile(ServerLevel level, BlockPos consolePos,
                                 List<ConsoleControlEntity> tracked,
                                 List<DMPayloads.SyncConsoleControls.Entry> entries) {
        // 1. 收集候选实体（tracked + 世界扫描，按实例去重），再按骨骼名分组
        Set<ConsoleControlEntity> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ConsoleControlEntity c : tracked) {
            if (!c.isRemoved()) candidates.add(c);
        }
        candidates.addAll(level.getEntitiesOfClass(
                ConsoleControlEntity.class, new AABB(consolePos).inflate(8),
                e -> consolePos.equals(e.getConsolePos())));
        tracked.clear();

        Map<String, Deque<ConsoleControlEntity>> byBone = new HashMap<>();
        for (ConsoleControlEntity c : candidates) {
            byBone.computeIfAbsent(c.getBoneName(), k -> new ArrayDeque<>()).add(c);
        }

        // 2. 按客户端列表认领：同名复用并刷新，没有则新建
        for (DMPayloads.SyncConsoleControls.Entry e : entries) {
            ControlConfig config = e.toConfig();
            if (config == null) continue; // 未注册的控件类型

            Deque<ConsoleControlEntity> sameBone = byBone.get(e.boneName());
            ConsoleControlEntity entity = sameBone == null ? null : sameBone.poll();
            if (entity == null) {
                ConsoleControlLayout.ControlBounds bounds =
                        new ConsoleControlLayout.ControlBounds(e.boneName(), config, e.box());
                entity = ConsoleControlEntity.spawn(level, consolePos, bounds, 0);
            } else {
                entity.applyConfig(config);
                entity.applyBounds(e.box());
            }
            tracked.add(entity);
        }

        // 3. 剩余的（含同名重复的旧实体）全部 discard
        for (Deque<ConsoleControlEntity> leftovers : byBone.values()) {
            for (ConsoleControlEntity leftover : leftovers) {
                leftover.discard();
            }
        }
    }
}
