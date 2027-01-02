package doctor_m.client.tardis;

import doctor_m.network.DMPayloads;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 客户端缓存的 TARDIS 实时状态；主页每帧从这里读。网络线程写、渲染线程读。 */
public final class TardisStatusClientState {
    private TardisStatusClientState() {}

    private static final Map<UUID, DMPayloads.SyncTardisStatus> LAST = new ConcurrentHashMap<>();

    public static void update(DMPayloads.SyncTardisStatus s) { LAST.put(s.tardisId(), s); }
    public static DMPayloads.SyncTardisStatus get(UUID id) { return id == null ? null : LAST.get(id); }
    public static void clear() { LAST.clear(); }
}
