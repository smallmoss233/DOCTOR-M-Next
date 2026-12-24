package doctor_m.client.tardis;

/** 挂在 EntityRenderState 上的标记：这一帧该实体是否骑着 RWF（渲染器 submit 时据此整条跳过）。 */
public interface RwfRenderStateDuck {
    boolean doctor_m$skipRwf();
    void doctor_m$setSkipRwf(boolean skip);
}
