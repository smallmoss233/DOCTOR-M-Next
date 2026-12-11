package mosslib.core.bedrock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基岩版几何 / 动画的按需缓存（<b>客户端专属</b>）。
 *
 * <h2>为什么在客户端源集</h2>
 * 它读的是客户端资源管理器，只服务渲染。旧版把它放在双端通用的 {@code src/main}
 * 里，同时又提供服务端入口，于是同一份静态 map 被客户端重载线程与服务端逻辑
 * 共同读写 —— 在集成服务器上就是一个真实的竞态。边界划在源集上，这类问题
 * 不会再出现。
 *
 * <h2>惰性加载取代预加载</h2>
 * 旧版在资源重载时扫描全部外观并预读资源，隐含依赖"外观注册表必须先于本缓存
 * 完成重载"，而两者的重载时机分属不同 Fabric 回调，顺序并无保证。现在改为首次
 * 请求时读取，监听器只负责清空，顺序依赖消失。
 *
 * <h2>失败可诊断</h2>
 * 加载失败不再只是"打一行日志然后模型凭空消失"，而是记录在案，可用
 * {@link #report()} 与 {@link #warmUp(Identifier, Identifier, String...)} 查询。
 *
 * <h2>与模组解耦</h2>
 * 本类属于技术库，不携带任何模组命名空间：日志来源走类名，重载监听器的
 * Fabric ID 由调用方通过 {@link #register(Identifier)} 提供。
 */
public final class BedrockCache {

    /** logger 名 = 类全名（{@code mosslib.core.bedrock.BedrockCache}），不含模组命名空间。 */
    private static final Logger LOGGER = LoggerFactory.getLogger(BedrockCache.class);

    private BedrockCache() {}

    /**
     * 生产使用的坐标定式（含 cube 的固定 {@code XYZ} 定序）。
     *
     * <p>定序与几何镜像、动画转换一起固定在 {@link BedrockAxes#DEFAULT}，
     * 不再按模型区分。
     */
    private static final BedrockAxes BASE_AXES = BedrockAxes.DEFAULT;

    // ============================================================
    //                        缓存
    // ============================================================

    private static final Map<Identifier, BedrockGeometryModel> GEOMETRY =
            new ConcurrentHashMap<>();
    private static final Map<Identifier, Map<String, BedrockAnimationModel.Animation>> ANIMATIONS =
            new ConcurrentHashMap<>();

    /** 已确认不可用的资源，避免每帧重复读取并重复刷日志。 */
    private static final Set<Identifier> FAILED_GEOMETRY = ConcurrentHashMap.newKeySet();
    private static final Set<Identifier> FAILED_ANIMATION = ConcurrentHashMap.newKeySet();

    /** 本次加载过程中的问题，按资源 ID 归档。 */
    private static final Map<Identifier, String> DIAGNOSTICS = new ConcurrentHashMap<>();

    /**
     * 取几何体。未加载且未被判定为失败时，尝试即时从客户端资源包读取。
     *
     * @return 几何体；不可用时返回 {@code null}，调用方应跳过渲染而不是抛异常
     */
    public static BedrockGeometryModel geometry(Identifier id) {
        if (id == null) return null;

        BedrockGeometryModel cached = GEOMETRY.get(id);
        if (cached != null) return cached;
        if (FAILED_GEOMETRY.contains(id)) return null;

        return loadGeometry(id);
    }

    /**
     * 取动画。与 {@link #geometry} 同为按需加载。
     *
     * @return 动画片段；不存在时返回 {@code null}
     */
    public static BedrockAnimationModel.Animation animation(Identifier id, String animName) {
        if (id == null || animName == null) return null;

        Map<String, BedrockAnimationModel.Animation> map = animations(id);
        return map == null ? null : map.get(animName);
    }

    /** 取某个动画文件的全部片段；不可用时返回 null。 */
    public static Map<String, BedrockAnimationModel.Animation> animations(Identifier id) {
        if (id == null) return null;

        Map<String, BedrockAnimationModel.Animation> map = ANIMATIONS.get(id);
        if (map != null) return map;
        if (FAILED_ANIMATION.contains(id)) return null;

        return loadAnimations(id);
    }

    // ============================================================
    //                        加载
    // ============================================================

    private static BedrockGeometryModel loadGeometry(Identifier id) {
        ResourceManager rm = resourceManager();
        if (rm == null) {
            // 资源管理器尚未就绪。不要标记为失败，下次请求再试。
            return null;
        }

        JsonObject json = loadJson(rm, id);
        if (json == null) {
            markGeometryFailed(id, "file not found or not valid JSON");
            return null;
        }

        BedrockParser.Diagnostics diag = new BedrockParser.Diagnostics();
        BedrockGeometryModel model = BedrockParser.parseGeometry(json, BASE_AXES, diag);
        if (model == null) {
            markGeometryFailed(id, "parser rejected geometry: " + diag.summary());
            return null;
        }

        if (!diag.isClean()) {
            // "能渲染但有问题"是最需要被看见的一类情况，旧版在这里完全静默。
            DIAGNOSTICS.put(id, diag.summary());
            LOGGER.warn("[bedrock] geometry {} parsed with issues: {}", id, diag.summary());
        }

        GEOMETRY.put(id, model);
        return model;
    }

    private static Map<String, BedrockAnimationModel.Animation> loadAnimations(Identifier id) {
        ResourceManager rm = resourceManager();
        if (rm == null) return null;

        JsonObject json = loadJson(rm, id);
        if (json == null) {
            FAILED_ANIMATION.add(id);
            DIAGNOSTICS.put(id, "animation file not found or not valid JSON");
            LOGGER.warn("[bedrock] animation {} not found", id);
            return null;
        }

        BedrockParser.Diagnostics diag = new BedrockParser.Diagnostics();
        Map<String, BedrockAnimationModel.Animation> parsed =
                BedrockParser.parseAnimations(json, BASE_AXES, diag);

        if (!diag.isClean()) {
            DIAGNOSTICS.put(id, diag.summary());
            LOGGER.warn("[bedrock] animation {} parsed with issues: {}", id, diag.summary());
        }
        if (parsed.isEmpty()) {
            // 空表也要入缓存：这是"文件存在但没有动画片段"，不该反复重读。
            LOGGER.warn("[bedrock] animation {} contains no animations", id);
        }

        ANIMATIONS.put(id, parsed);
        return parsed;
    }

    private static void markGeometryFailed(Identifier id, String reason) {
        FAILED_GEOMETRY.add(id);
        DIAGNOSTICS.put(id, reason);
        LOGGER.warn("[bedrock] geometry {} unavailable: {}", id, reason);
    }

    /** 客户端资源管理器；不可用时返回 null。 */
    private static ResourceManager resourceManager() {
        Minecraft mc = Minecraft.getInstance();
        return mc == null ? null : mc.getResourceManager();
    }

    // ============================================================
    //                        诊断
    // ============================================================

    /** 一次加载报告的快照，用于排查"模型 / 动画没出来"。 */
    public record Report(int geometryCount, int animationCount,
                         Set<Identifier> failedGeometry,
                         Set<Identifier> failedAnimation,
                         Map<Identifier, String> issues) {

        public boolean hasProblems() {
            return !failedGeometry.isEmpty() || !failedAnimation.isEmpty() || !issues.isEmpty();
        }

        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append("geometry=").append(geometryCount)
                    .append(" animation=").append(animationCount);
            if (!failedGeometry.isEmpty()) {
                sb.append("\n  failed geometry:");
                for (Identifier id : failedGeometry) sb.append("\n    ").append(id);
            }
            if (!failedAnimation.isEmpty()) {
                sb.append("\n  failed animation:");
                for (Identifier id : failedAnimation) sb.append("\n    ").append(id);
            }
            if (!issues.isEmpty()) {
                sb.append("\n  parsed with issues:");
                for (Map.Entry<Identifier, String> e : issues.entrySet()) {
                    sb.append("\n    ").append(e.getKey()).append(" -> ").append(e.getValue());
                }
            }
            return sb.toString();
        }
    }

    /** 取当前缓存与诊断的快照。 */
    public static Report report() {
        return new Report(
                GEOMETRY.size(),
                ANIMATIONS.size(),
                Set.copyOf(FAILED_GEOMETRY),
                Set.copyOf(FAILED_ANIMATION),
                Collections.unmodifiableMap(new LinkedHashMap<>(DIAGNOSTICS)));
    }

    /**
     * 主动加载一组资源，把问题一次性暴露出来（动画名拼错、几何文件缺失……）。
     *
     * <p><b>刻意不认识"外观"这个概念</b>：本类属于技术库，不应依赖任何模组内容。
     * 调用方（模组）自己把外观解析成"几何 / 动画 / 需要的片段名"再传进来。
     *
     * @param geometry  几何资源；null 表示不检查
     * @param animation 动画资源；null 表示不检查
     * @param clipNames 期望存在于该动画文件中的片段名；可传空
     * @return 问题描述；一切正常时为空
     */
    public static List<String> warmUp(Identifier geometry,
                                      Identifier animation,
                                      String... clipNames) {
        List<String> problems = new ArrayList<>();

        if (geometry != null && geometry(geometry) == null) {
            problems.add("geometry " + geometry + " unavailable");
        }

        if (animation != null) {
            Map<String, BedrockAnimationModel.Animation> all = animations(animation);
            if (all == null) {
                problems.add("animation " + animation + " unavailable");
            } else if (clipNames != null) {
                for (String name : clipNames) {
                    if (name != null && !name.isEmpty() && !all.containsKey(name)) {
                        problems.add("animation " + animation
                                + " has no clip named '" + name + "'");
                    }
                }
            }
        }
        return problems;
    }

    // ============================================================
    //                        重载
    // ============================================================

    /**
     * 注册资源重载监听器。
     *
     * <p>监听器只清空缓存与失败标记；真正的读取推迟到首次请求，
     * 因此不再依赖"外观注册表已先完成重载"这一隐式前提。
     *
     * <p><b>Fabric ID 由调用方提供</b>：本类是技术库，不自带模组命名空间。
     * 通常调用方传入 {@code Identifier.fromNamespaceAndPath("<modid>", "tardis_bedrock")}
     * 之类的稳定 ID；同一模组内多次调用请用同一个 ID，重复注册会由 Fabric
     * 自身去重（相同 ID 的 listener 只保留一个）。
     *
     * @param reloadListenerId 该监听器的 Fabric 全局 ID，非 null
     */
    public static void register(Identifier reloadListenerId) {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(
                new SimpleSynchronousResourceReloadListener() {
                    @Override
                    public Identifier getFabricId() {
                        return reloadListenerId;
                    }

                    @Override
                    public void onResourceManagerReload(ResourceManager rm) {
                        invalidateAll();
                    }
                });
    }

    /** 清空全部缓存。资源重载与调试命令都走这里。 */
    public static void invalidateAll() {
        GEOMETRY.clear();
        ANIMATIONS.clear();
        FAILED_GEOMETRY.clear();
        FAILED_ANIMATION.clear();
        DIAGNOSTICS.clear();
    }

    // ============================================================
    //                        工具
    // ============================================================

    private static JsonObject loadJson(ResourceManager rm, Identifier id) {
        Identifier file = Identifier.fromNamespaceAndPath(
                id.getNamespace(), id.getPath() + ".json");
        Optional<Resource> r = rm.getResource(file);
        if (r.isEmpty()) return null;
        try (Reader reader = r.get().openAsReader()) {
            var element = JsonParser.parseReader(reader);
            if (element == null || !element.isJsonObject()) {
                LOGGER.warn("[bedrock] {} is not a JSON object", file);
                return null;
            }
            return element.getAsJsonObject();
        } catch (Exception e) {
            LOGGER.warn("[bedrock] failed to parse {}", file, e);
            return null;
        }
    }
}