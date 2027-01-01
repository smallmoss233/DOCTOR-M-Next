package doctor_m.client.tardis.stp;

import doctor_m.client.tardis.portal.PortalDimRenderContext;
import doctor_m.tardis.stp.StpConfig;
import doctor_m.tardis.stp.StpPackets;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.List;
import java.util.Map;

/**
 * STP 客户端门面 + 交接协议。
 *
 * <p>职责只剩两块：<b>交接意图状态机</b>（上膛 / 一次性消费 / 宽限窗 / 跳屏标志）与
 * <b>prepare 包的会话路由</b>。维度池的存储与机制全部在 {@link StpDimensionPool}。
 * 对外保持原有静态入口不变：DOCTOR_MClient / PortalViewManager / 各 Mixin 零改动。
 *
 * <p><b>交接契约</b>：{@link #consumePreparedLevel} 只在「STP 穿门意图」上膛时交出
 * prepared level。意图由 prepare 的 enterNow 上膛，交接即消费（一次性）；指令 tp /
 * 其他 mod 传送 / 死亡重生碰到池条目 → 弃条目走 vanilla。时序：handleRespawn HEAD
 * 上膛跳屏标志（vanilla 前半段就开加载屏，晚一步就失败）→ new ClientLevel 过五关
 * （意图/条目/过期/就绪）→ startWaitingForNewLevel 吞屏 → RETURN 作废未消费标志
 * （防挂窗期误吞玩家主动 UI）。
 *
 * <p><b>交接宽限窗</b>：交接后 {@link #HANDOVER_GRACE_MS} 内本 mod 主线程重活让路
 * （区块写入泵 + 门户离屏刷新），让给 vanilla 首波 section 编译。与 CommitGate 同一条
 * 纪律：拦花钱的，不拦记账的。
 */
public final class StpClientState {

    // ---- 固定常量：评审过的既定值，不是配置项 ----
    /** STP 交接意图有效期：防陈旧意图误放行无关 respawn。 */
    private static final long STP_INTENT_WINDOW_MS = 10_000L;
    /** 交接宽限窗：交接后让 vanilla 首波 section 编译先跑，与 CommitGate 同一条纪律（拦花钱的，不拦记账的）。 */
    private static final long HANDOVER_GRACE_MS = 50L;

    /** 唯一协作者：维度池（存储 + 机制）。 */
    static final StpDimensionPool POOL = new StpDimensionPool();

    // ---- 交接意图状态机（协议层，全部留在这里）----
    /** 交接门只认它，不认「池里有没有条目」（否则劫持非 STP 传送）。 */
    private static volatile ResourceKey<Level> stpIntentDim;
    private static volatile long stpIntentMs;
    /** 已交接的 level：观察窗锚点 + 队列残留区块的直写目标。 */
    private static volatile ClientLevel handedOver;
    private static volatile long handedOverMs;
    private static volatile long handoverGraceUntilMs;

    /** 跳屏标志：handleRespawn HEAD 上膛、startWaitingForNewLevel 内消费。三层防泄漏。 */
    private static volatile boolean pendingOverlaySkip;
    /** 预载 viewCenter（chunkKey 打包，0 = 未设）：交接瞬间打进重置后的新 cache。 */
    private static volatile long pendingHandoverCenter;

    private StpClientState() {}

    public static boolean inHandoverGrace() {
        return System.currentTimeMillis() < handoverGraceUntilMs;
    }

    public static boolean consumeOverlaySkip() {
        boolean v = pendingOverlaySkip;
        pendingOverlaySkip = false;
        return v;
    }

    public static long consumeHandoverCenter() {
        long v = pendingHandoverCenter;
        pendingHandoverCenter = 0;
        return v;
    }

    /** handleRespawn HEAD：新鲜意图 → 提前上膛跳屏标志 + viewCenter（必须早于 vanilla 开屏）。 */
    public static void armOverlayForPendingHandover() {
        ResourceKey<Level> dim = stpIntentDim;
        if (dim == null || System.currentTimeMillis() - stpIntentMs >= STP_INTENT_WINDOW_MS) return;
        pendingOverlaySkip = true;
        StpDimensionPool.Prepared p = POOL.entry(dim);
        if (p != null && p.viewCenterSet) {
            pendingHandoverCenter = StpDimensionPool.chunkKey(p.centerChunkX, p.centerChunkZ);
        }
    }

    /** handleRespawn 退出点：标志无人消费 → 立即作废，防挂窗期误吞玩家 UI。 */
    public static void discardUnconsumedOverlaySkip() {
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
    }

    // ---- prepare 包：会话路由（池）+ 意图上膛（协议）----
    public static void onPrepare(StpPackets.StpPrepareS2C payload) {
        ResourceKey<Level> dim = StpDimensionPool.keyOf(payload.dimensionId());
        if (!POOL.reuseOrRebuild(payload, dim)) {
            if (payload.enterNow()) abandonStpIntent(); // build 失败不留半上膛状态
            return;
        }
        if (payload.enterNow()) {
            stpIntentDim = POOL.contains(dim) ? dim : null;
            stpIntentMs = System.currentTimeMillis();
        }
    }

    // ---- 交接门：策略在这里，机制在池 ----
    /**
     * 判定顺序（每条 vanilla 回退路径都作废意图 + 撤销无缝标志）：
     * 无条目 → vanilla；已过期 → 弃条目；无 STP 意图（指令 tp / 其他 mod 传送 /
     * 死亡重生）→ 弃条目；零区块数据 → 弃意图但条目保留（下次 prepare 可复用）。
     * 全过 → 交接：意图一次性消费，宽限窗上膛（只挂成功路径）。
     */
    public static ClientLevel consumePreparedLevel(ResourceKey<Level> requestedDimension) {
        StpDimensionPool.Prepared p = POOL.entry(requestedDimension);
        if (p == null) {
            abandonStpIntent();
            PortalDimRenderContext.closeFor(requestedDimension);
            return null;
        }
        long now = System.currentTimeMillis();
        if (p.isExpired(now)) {
            PortalDimRenderContext.closeFor(requestedDimension);
            POOL.dispose(p);
            abandonStpIntent();
            return null;
        }
        boolean stpIntent = requestedDimension.equals(stpIntentDim)
                && now - stpIntentMs < STP_INTENT_WINDOW_MS;
        if (!stpIntent) {
            PortalDimRenderContext.closeFor(requestedDimension);
            POOL.dispose(p);
            abandonStpIntent();
            return null;
        }
        // 就绪门槛：零区块数据就交接 = 裸掉白屏（窗口内门附近的块在，crc 就非空）
        if (!POOL.hasChunkData(p)) {
            StpConfig.warn("prepared level for {} has no chunk data yet; falling back to vanilla loading",
                    p.dimension.identifier());
            PortalDimRenderContext.closeFor(requestedDimension);
            abandonStpIntent();
            return null;
        }
        stpIntentDim = null;
        ClientLevel level = POOL.detach(p); // 摘实体 + 出池，交出 level
        PortalDimRenderContext.closeFor(requestedDimension);
        handedOver = level;
        handedOverMs = now;
        handoverGraceUntilMs = now + HANDOVER_GRACE_MS;
        // 关键调用点：无缝交接成功（全类唯一必留的成功日志）
        StpConfig.debug("handed over prepared ClientLevel for {} (seamless)", p.dimension.identifier());
        return level;
    }

    /** 放弃 STP 交接意图。所有 vanilla 回退路径必调。 */
    private static void abandonStpIntent() {
        stpIntentDim = null;
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
    }

    // ---- 主线程 tick：阶段编排（顺序与原实现逐条一致）----
    public static void tick() {
        long now = System.currentTimeMillis();
        POOL.expire(); // 过期清扫必须在早退判定之前：30s 过期是池唯一回收器
        // 交接观察窗撤单：观察窗过期统一作废 handedOver 与无缝标志
        ClientLevel ho = handedOver;
        if (ho != null && now - handedOverMs > STP_INTENT_WINDOW_MS) {
            handedOver = null;
            pendingOverlaySkip = false;
            pendingHandoverCenter = 0;
        }
        POOL.sweep(); // 出窗释放也必须在早退判定之前：记账类工作，宽限窗不拦
        // 宽限窗只拦「花钱」的应用段，簿记已在上方跑完
        if (inHandoverGrace()) return;
        POOL.apply(handedOver);
    }

    // ---- 全局清理（断线，渲染线程调）----
    public static void clear() {
        POOL.clearAll();
        stpIntentDim = null;
        handedOver = null;
        pendingOverlaySkip = false;
        pendingHandoverCenter = 0;
        handoverGraceUntilMs = 0;
    }

    // ---- 纯委托：外部调用点零改动 ----
    public static void onChunkData(StpPackets.StpChunkS2C payload) { POOL.onChunkData(payload); }
    public static void onEntitySnapshot(StpPackets.StpEntitiesS2C payload) { POOL.onEntitySnapshot(payload); }
    public static void onEntityDelta(StpPackets.StpEntityDeltaS2C payload) { POOL.onEntityDelta(payload); }
    public static void tickShadowWorld() { POOL.tickShadowWorld(); }
    public static void setPriorityAnchors(Map<Identifier, List<BlockPos>> anchorsByDim) { POOL.setPriorityAnchors(anchorsByDim); }
    public static ClientLevel portalLevelFor(Identifier dimensionId) { return POOL.portalLevelFor(dimensionId); }
    public static long dayTimeFor(Identifier dimensionId) { return POOL.dayTimeFor(dimensionId); }
    public static float rainStrengthFor(Identifier dimensionId) { return POOL.rainStrengthFor(dimensionId); }
    public static float thunderStrengthFor(Identifier dimensionId) { return POOL.thunderStrengthFor(dimensionId); }
    public static void keepAliveFor(Identifier dimensionId) { POOL.keepAliveFor(dimensionId); }
    public static boolean isPoolLevel(ClientLevel level) { return POOL.isPoolLevel(level); }
    public static boolean redirectParticleToPool(ClientLevel particleLevel, Particle particle) { return POOL.redirectParticleToPool(particleLevel, particle); }
    public static boolean tryAddParticleToPool(ClientLevel level, ParticleOptions options,
                                               double x, double y, double z,
                                               double xSpeed, double ySpeed, double zSpeed) {
        return POOL.tryAddParticleToPool(level, options, x, y, z, xSpeed, ySpeed, zSpeed);
    }
    public static ParticleEngine poolParticleEngineFor(ClientLevel level) { return POOL.poolParticleEngineFor(level); }
}