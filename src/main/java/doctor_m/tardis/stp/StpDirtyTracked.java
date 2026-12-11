package doctor_m.tardis.stp;

/**
 * {@code LevelChunk} 的鸭子接口（由 LevelChunkMixin 注入实现）：
 * 区块内容最后变更时刻——增量重灌的数据源。
 *
 * <p>实现见 {@code LevelChunkMixin}；消费见 {@code StpChunkPump.enqueueDirty}。
 * 用接口而不是直接访问 mixin 字段：普通代码对 vanilla 类做 instanceof 鸭子转型，
 * 是 Fabric Mixin 的标准姿势，零 accesswidener、零反射。
 */
public interface StpDirtyTracked {
    /** 最后一次内容变更的墙钟时刻（ms）；0 = 加载以来从未变更。 */
    long stp$lastModifiedMs();

    void stp$markModified();
}
