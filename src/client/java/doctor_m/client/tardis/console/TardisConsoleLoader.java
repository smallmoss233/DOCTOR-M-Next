package doctor_m.client.tardis.console;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import doctor_m.client.tardis.render.TardisConsoleRenderer;          // ★ 客户端类，Loader 本身纯客户端，安全
import doctor_m.tardis.console.TardisConsoleAppearance;
import doctor_m.tardis.console.TardisConsoleRegistry;
import doctor_m.tardis.console.control.Click.ConsoleBoneMatcher;
import doctor_m.tardis.console.control.ControlConfig;
import doctor_m.tardis.console.control.ControlType;
import doctor_m.tardis.console.control.ControlTypes;
import doctor_m.tardis.console.control.handler.TierMode;
import mosslib.core.bedrock.BedrockCache;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.util.ArrayList;                                         // ★
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;                                              // ★
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 扫描 assets/doctor_m/tardis/console/*.json 并填充 TardisConsoleRegistry。
 *
 * <h2>BedrockCache 预热</h2>
 * 注册表刷新后，本批外观用到的几何 / 动画会交给后台线程灌入
 * {@link BedrockCache}。渲染器每帧向缓存查询，命中是纯内存读；首次 miss
 * 会在渲染线程同步做磁盘 IO（见 {@link BedrockCache} 类头的线程契约）。
 * 在这里提前加载，控制台首次进入视距时即可全命中。
 *
 * <p>预热完成后会跑一遍 clip 名自检（idle / takeoff）：clip 拼错时渲染器
 * 只会静默回落，靠这里在日志里暴露。
 */
public final class TardisConsoleLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger("doctor_m/console");

    private TardisConsoleLoader() {}

    private static final String DIR = "tardis/console";

    public static void register() {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(
                new SimpleSynchronousResourceReloadListener() {
                    @Override
                    public Identifier getFabricId() {
                        return Identifier.fromNamespaceAndPath("doctor_m", "tardis_console");
                    }

                    @Override
                    public void onResourceManagerReload(ResourceManager rm) {
                        Map<Identifier, TardisConsoleAppearance> loaded = new HashMap<>();
                        Map<Identifier, Resource> files = rm.listResources(
                                DIR, id -> id.getPath().endsWith(".json"));
                        for (var entry : files.entrySet()) {
                            Identifier fileId = entry.getKey();
                            String path = fileId.getPath();
                            String name = path.substring(DIR.length() + 1, path.length() - ".json".length());
                            Identifier appearanceId = Identifier.fromNamespaceAndPath(fileId.getNamespace(), name);
                            try (Reader r = entry.getValue().openAsReader()) {
                                JsonObject json = JsonParser.parseReader(r).getAsJsonObject();
                                TardisConsoleAppearance app = parse(appearanceId, json, rm);
                                if (app != null) loaded.put(appearanceId, app);
                            } catch (Exception ex) {
                                LOGGER.warn("failed to load console appearance {}", fileId, ex);
                            }
                        }
                        TardisConsoleRegistry.setAll(Map.copyOf(loaded));
                        // ★ 重载后动画时长可能已变 → 渲染器的循环周期探测缓存全部作废
                        TardisConsoleRenderer.invalidateAnimCaches();
                        warmUpBedrock(loaded);
                    }
                });
    }

    /**
     * 把一批外观用到的几何 / 动画交给后台线程灌入 {@link BedrockCache}。
     *
     * <p>本方法是<b>尽力而为</b>：只负责"让首次渲染时尽量命中"，即便因资源
     * 管理器时序、后台线程调度等原因没灌进去，最坏也只是退化为首次可见时同步
     * 加载（即未预热前的现状），不会更糟。
     *
     * <p>后台线程：{@link BedrockCache#preload} 内部逐条加载，已缓存的跳过。
     * 多次重载触发的并发预热彼此独立且幂等，无需串行化。
     *
     * <p>★ preload 完成后接 clip 名自检——此时缓存已热，全是内存读。
     */
    private static void warmUpBedrock(Map<Identifier, TardisConsoleAppearance> appearances) {
        if (appearances.isEmpty()) return;
        Set<Identifier> geos = new HashSet<>();
        Set<Identifier> anims = new HashSet<>();
        for (TardisConsoleAppearance a : appearances.values()) {
            if (a.geometry() != null) geos.add(a.geometry());
            if (a.animation() != null) anims.add(a.animation());
        }
        if (geos.isEmpty() && anims.isEmpty()) return;
        CompletableFuture
                .runAsync(() -> BedrockCache.preload(geos, anims))
                .thenRun(() -> verifyClipNames(appearances))        // ★
                .exceptionally(t -> {
                    LOGGER.warn("bedrock preload failed", t);
                    return null;
                });
    }

    /** ★ 自检：验证每个外观的 idle / takeoff clip 真实存在于动画文件，问题打日志。 */
    private static void verifyClipNames(Map<Identifier, TardisConsoleAppearance> appearances) {
        for (TardisConsoleAppearance a : appearances.values()) {
            List<String> clips = new ArrayList<>();
            if (a.idleAnimation() != null) clips.add(a.idleAnimation());
            if (a.takeoffAnimation() != null) clips.add(a.takeoffAnimation());
            if (clips.isEmpty()) continue;
            try {
                List<String> problems = BedrockCache.warmUp(
                        a.geometry(), a.animation(), clips.toArray(new String[0]));
                if (problems != null && !problems.isEmpty()) {
                    LOGGER.warn("console appearance {} clip problems: {}", a.id(), problems);
                }
            } catch (RuntimeException e) {
                LOGGER.warn("console appearance {} verify failed", a.id(), e);
            }
        }
    }

    // =========================================================
    // 解析入口
    // =========================================================

    private static TardisConsoleAppearance parse(Identifier id, JsonObject json, ResourceManager rm) {
        Identifier geometry = readId(json, "geometry");
        if (geometry == null) return null;
        Identifier animation = readId(json, "animation");
        Identifier texture = readId(json, "texture");
        String displayName = json.has("display_name") ? json.get("display_name").getAsString() : id.getPath();
        String idle = json.has("idle") && !json.get("idle").isJsonNull() ? json.get("idle").getAsString() : null;
        // ★ 起飞循环动画（可选）：渲染器在飞行相位用它当主循环；没配则回落到 idle
        String takeoff = json.has("takeoff") && !json.get("takeoff").isJsonNull()
                ? json.get("takeoff").getAsString() : null;
        Direction modelFacing = Direction.NORTH;
        if (json.has("model_facing") && !json.get("model_facing").isJsonNull()) {
            try {
                modelFacing = Direction.valueOf(
                        json.get("model_facing").getAsString().toUpperCase());
            } catch (IllegalArgumentException ignored) {}
        }
        float ox = 0f, oy = 0f, oz = 0f, scale = 1f;
        if (json.has("offset") && json.get("offset").isJsonArray()) {
            var arr = json.getAsJsonArray("offset");
            if (arr.size() >= 3) {
                ox = arr.get(0).getAsFloat();
                oy = arr.get(1).getAsFloat();
                oz = arr.get(2).getAsFloat();
            }
        }
        if (json.has("scale") && !json.get("scale").isJsonNull()) {
            scale = json.get("scale").getAsFloat();
        }
        return new TardisConsoleAppearance(                              // ★ 用新全参构造器，takeoff 插在 idle 后
                id, displayName, geometry, animation, texture,
                idle, takeoff,
                modelFacing, ox, oy, oz, scale, parseControls(json, rm));
    }

    // =========================================================
    // controls 解析（原样，未动）
    // =========================================================

    private static Map<String, ControlConfig> parseControls(JsonObject json, ResourceManager rm) {
        if (!json.has("controls") || !json.get("controls").isJsonObject()) {
            return Map.of();
        }
        Identifier animFileId = readId(json, "animation");
        Map<String, Float> animLengths = animFileId == null ? Map.of() : readAnimationLengths(rm, animFileId);
        JsonObject controls = json.getAsJsonObject("controls");
        Map<String, ControlConfig> out = new HashMap<>();
        for (var entry : controls.entrySet()) {
            String boneName = entry.getKey();
            if (!entry.getValue().isJsonObject()) continue;
            JsonObject cfg = entry.getValue().getAsJsonObject();
            String typeId = readString(cfg, "type");
            if (typeId == null) {
                typeId = ConsoleBoneMatcher.typeId(boneName);
            }
            if (typeId == null) continue;
            ControlType type = ControlTypes.byId(typeId);
            if (type == null) continue;
            int tiers = cfg.has("tiers") ? cfg.get("tiers").getAsInt() : type.defaultTiers();
            TierMode mode = cfg.has("tier_mode") ? TierMode.valueOf(cfg.get("tier_mode").getAsString().toUpperCase()) : type.defaultTierMode();
            String animationId = readString(cfg, "animation");
            float duration = type.defaultDuration();
            if (animationId != null) {
                Float auto = animLengths.get(animationId);
                if (auto != null) duration = auto;
            }
            if (cfg.has("duration")) {
                duration = cfg.get("duration").getAsFloat();
            }
            out.put(boneName, new ControlConfig(type, tiers, duration, mode, animationId));
        }
        return Map.copyOf(out);
    }

    private static Map<String, Float> readAnimationLengths(ResourceManager rm, Identifier animFileId) {
        Identifier file = Identifier.fromNamespaceAndPath(
                animFileId.getNamespace(), animFileId.getPath() + ".json");
        var res = rm.getResource(file);
        if (res.isEmpty()) return Map.of();
        try (Reader r = res.get().openAsReader()) {
            JsonObject root = JsonParser.parseReader(r).getAsJsonObject();
            JsonObject animations = root.getAsJsonObject("animations");
            if (animations == null) return Map.of();
            Map<String, Float> out = new HashMap<>();
            for (var entry : animations.entrySet()) {
                JsonObject anim = entry.getValue().isJsonObject() ? entry.getValue().getAsJsonObject() : null;
                if (anim == null) continue;
                if (anim.has("animation_length")) {
                    out.put(entry.getKey(), anim.get("animation_length").getAsFloat());
                }
            }
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    // =========================================================
    // 工具（原样，未动）
    // =========================================================

    private static Identifier readId(JsonObject json, String key) {
        if (!json.has(key) || json.get(key).isJsonNull()) return null;
        return Identifier.tryParse(json.get(key).getAsString());
    }

    private static String readString(JsonObject json, String key) {
        if (!json.has(key) || json.get(key).isJsonNull()) return null;
        try {
            return json.get(key).getAsString();
        } catch (RuntimeException e) {
            return null;
        }
    }
}