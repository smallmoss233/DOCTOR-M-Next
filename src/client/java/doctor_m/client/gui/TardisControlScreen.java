package doctor_m.client.gui;

import doctor_m.client.gui.pip.GuiBedrockModelRenderState;
import doctor_m.client.network.DMClientNetwork;
import doctor_m.client.tardis.appearance.TardisAppearanceAssets;
import doctor_m.network.SetTardisAppearancePayload;
import doctor_m.network.SetTardisInteriorPayload;
import doctor_m.tardis.appearance.TardisAppearance;
import doctor_m.tardis.appearance.TardisAppearanceRegistry;
import doctor_m.tardis.appearance.TardisAsset;
import mosslib.api.Gui;
import mosslib.api.Gui.Book;
import mosslib.api.Gui.Painter;
import mosslib.api.Gui.Rect;
import mosslib.core.bedrock.BedrockModelRef;
import mosslib.core.render.BedrockRenderPipeline;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * TARDIS 控制台：主页 + 内饰 + 外观 + 自动巡航，一个类四个页。
 * 主页按钮打开各页，各页底部返回主页（主页不可用时直接关屏）。
 */
public class TardisControlScreen extends Gui.PagedScreen {

    private static final Logger LOGGER = LoggerFactory.getLogger("TARDIS");

    // 内嵌面板配色（与 VectorSpec.TARDIS 同一套）
    private static final int C_PANEL_INNER = 0x25FFFFFF;
    private static final int C_PANEL_BORDER = 0x40FFFFFF;
    private static final int C_DIVIDER = 0x30FFFFFF;

    // ===== 输入 =====
    private final UUID tardisId;
    private final Identifier originalInteriorId;
    private final List<Identifier> availableInteriors;
    private final Identifier originalAppearanceId;
    private final double curX, curZ;

    // ===== 页内状态 =====
    private Identifier previewingInterior;
    private int interiorIndex;
    private Identifier previewingAppearance;
    private String currentCategory;
    private int categoryIndex;
    private List<String> allCategories = List.of();
    private List<TardisAppearance> currentGroupList = List.of();
    private Component autopilotError;

    private final boolean interiorProvided;
    private final boolean appearanceProvided;
    private final boolean autopilotProvided;
    private final String initialPage;
    private final boolean homeUsable;

    public TardisControlScreen(UUID tardisId, Identifier originalInteriorId, List<Identifier> availableInteriors,
                               Identifier originalAppearanceId, double curX, double curZ, String initialPage) {
        super(Component.translatable("doctor_m.screen.home.title"));
        this.tardisId = tardisId;
        this.availableInteriors = availableInteriors != null ? availableInteriors : List.of();
        this.originalInteriorId = originalInteriorId;
        this.originalAppearanceId = originalAppearanceId;
        this.curX = curX;
        this.curZ = curZ;
        this.initialPage = initialPage;

        this.interiorProvided = availableInteriors != null;
        this.appearanceProvided = originalAppearanceId != null;
        this.autopilotProvided = !Double.isNaN(curX);
        int available = (interiorProvided ? 1 : 0) + (appearanceProvided ? 1 : 0) + (autopilotProvided ? 1 : 0);
        this.homeUsable = available >= 2 || "home".equals(initialPage);

        this.previewingInterior = originalInteriorId;
        this.previewingAppearance = originalAppearanceId;
        for (int i = 0; i < this.availableInteriors.size(); i++) {
            if (Objects.equals(this.availableInteriors.get(i), originalInteriorId)) {
                this.interiorIndex = i;
                break;
            }
        }
    }

    /** 内饰入口：只有内饰数据 */
    public static TardisControlScreen forInterior(UUID tardisId, Identifier current, List<Identifier> available) {
        return new TardisControlScreen(tardisId, current, available, null, Double.NaN, Double.NaN, "interior");
    }

    /** 外观入口：只有外观数据 */
    public static TardisControlScreen forAppearance(UUID tardisId, Identifier appearanceId) {
        return new TardisControlScreen(tardisId, null, null, appearanceId, Double.NaN, Double.NaN, "appearance");
    }

    /** 自动巡航入口：只有坐标 */
    public static TardisControlScreen forAutopilot(double x, double z) {
        return new TardisControlScreen(null, null, null, null, x, z, "autopilot");
    }

    /** 控制台电脑入口：完整主页（外观 + 内饰 + 自动巡航） */
    public static TardisControlScreen forControl(UUID tardisId, Identifier appearanceId,
                                                 List<Identifier> availableInteriors,
                                                 double x, double z) {
        Identifier currentInterior = availableInteriors == null || availableInteriors.isEmpty()
                ? null : availableInteriors.get(0);
        return new TardisControlScreen(tardisId, currentInterior, availableInteriors,
                appearanceId, x, z, "home");
    }

    /** 返回主页；主页不可用就关屏（保持原来的行为） */
    private void backOrClose() {
        if (homeUsable) show("home");
        else onClose();
    }

    // ============================================================
    // 声明
    // ============================================================

    @Override
    protected void define(Book book) {
        // ================= 主页 =================
        if (homeUsable) {
            int n = (interiorProvided ? 1 : 0) + (appearanceProvided ? 1 : 0) + (autopilotProvided ? 1 : 0);
            int[] ys = n >= 3 ? new int[]{70, 96, 122} : new int[]{83, 109, 135};

            var home = book.page("home", 440, 260)
                    .skin(Gui.vector(Gui.VectorSpec.TARDIS))
                    .layout("default", l -> {
                        l.put("home_div", 16, 42, 408, 1)
                                .put("home_hint", 0, 152, 440, 10)
                                .put("home_div2", 16, 214, 408, 1)
                                .put("home_close", 150, 224, 140, 20);
                        int slot = 0;
                        if (interiorProvided) l.put("home_interior", 110, ys[slot++], 220, 20);
                        if (appearanceProvided) l.put("home_appearance", 110, ys[slot++], 220, 20);
                        if (autopilotProvided) l.put("home_autopilot", 110, ys[slot++], 220, 20);
                    });

            home.divider("home_div", C_DIVIDER);
            if (interiorProvided) {
                home.button("home_interior", Component.translatable("doctor_m.screen.home.interior"),
                        () -> show("interior"));
            }
            if (appearanceProvided) {
                home.button("home_appearance", Component.translatable("doctor_m.screen.home.appearance"),
                        () -> show("appearance"));
            }
            if (autopilotProvided) {
                home.button("home_autopilot", Component.translatable("doctor_m.screen.home.autopilot"),
                        () -> show("autopilot"));
            }

            home.draw("home_hint", (g, r, t) -> g.centeredText(
                            Component.translatable("doctor_m.screen.home.hint").withStyle(ChatFormatting.GRAY),
                            r.centerX(), r.top(), 0xFFFFFFFF))
                    .divider("home_div2", C_DIVIDER)
                    .button("home_close", Component.translatable("gui.done"), this::onClose);
        }

        // ================= 内饰 =================
        book.page("interior", 440, 260)
                .skin(Gui.vector(Gui.VectorSpec.TARDIS))
                .title(Component.translatable("doctor_m.screen.interior.title"))
                .layout("default", l -> l
                        .put("interior_preview", 16, 42, 190, 190)
                        .put("interior_name", 222, 42, 202, 10)
                        .put("interior_id", 222, 58, 202, 10)
                        .put("interior_div", 222, 76, 202, 1)
                        .put("interior_switch", 222, 104, 202, 10)
                        .put("interior_cycle", 372, 98, 52, 20)
                        .put("interior_info", 222, 124, 202, 90)
                        .put("interior_bottomdiv", 222, 214, 202, 1)
                        .put("interior_apply", 222, 224, 95, 20)
                        .put("interior_done", 329, 224, 95, 20)
                        .put("interior_empty", 0, 130, 440, 10))
                .draw("interior_preview", this::drawInteriorPreview)
                .draw("interior_name", this::drawInteriorName)
                .draw("interior_id", this::drawInteriorId)
                .divider("interior_div", C_DIVIDER)
                .label("interior_switch", Component.translatable("doctor_m.screen.interior.switch").withStyle(ChatFormatting.GRAY))
                .cycle("interior_cycle", this::cycleInterior)
                .draw("interior_info", this::drawInteriorInfo)
                .divider("interior_bottomdiv", C_DIVIDER)
                .button("interior_apply", Component.translatable("doctor_m.screen.interior.apply")
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD), this::applyInterior)
                .button("interior_done", Component.translatable("gui.done"), this::backOrClose)
                .draw("interior_empty", (g, r, t) -> {
                    if (!availableInteriors.isEmpty()) return;
                    g.centeredText(
                            Component.translatable("doctor_m.screen.interior.empty").withStyle(ChatFormatting.RED),
                            r.centerX(), r.top(), 0xFFFFFFFF);
                });

        // ================= 外观 =================
        book.page("appearance", 440, 260)
                .skin(Gui.vector(Gui.VectorSpec.TARDIS))
                .title(Component.translatable("doctor_m.screen.appearance.title"))
                .layout("default", l -> l
                        .put("app_preview", 16, 42, 190, 190)
                        .put("app_name", 222, 42, 202, 10)
                        .put("app_cat", 222, 58, 202, 10)
                        .put("app_div", 222, 76, 202, 1)
                        .put("app_grouplabel", 222, 104, 202, 10)
                        .put("app_cyclecat", 372, 98, 52, 20)
                        .put("app_cyclelabel", 222, 126, 202, 10)
                        .put("app_cyclegrp", 372, 120, 52, 20)
                        .put("app_info", 222, 146, 202, 60)
                        .put("app_bottomdiv", 222, 214, 202, 1)
                        .put("app_apply", 222, 224, 95, 20)
                        .put("app_close", 329, 224, 95, 20)
                        .put("app_empty", 0, 130, 440, 10))
                .draw("app_preview", this::drawAppearancePreview)
                .draw("app_name", this::drawAppearanceName)
                .draw("app_cat", this::drawAppearanceCategory)
                .divider("app_div", C_DIVIDER)
                .label("app_grouplabel", Component.translatable("doctor_m.screen.appearance.group_switch").withStyle(ChatFormatting.GRAY))
                .cycle("app_cyclecat", this::cycleCategory)
                .label("app_cyclelabel", Component.translatable("doctor_m.screen.appearance.group_cycle").withStyle(ChatFormatting.GRAY))
                .cycle("app_cyclegrp", this::cycleInGroup)
                .draw("app_info", this::drawAppearanceInfo)
                .divider("app_bottomdiv", C_DIVIDER)
                .button("app_apply", Component.translatable("doctor_m.screen.appearance.apply")
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD), this::applyAppearance)
                .button("app_close", Component.translatable("doctor_m.screen.appearance.close"), this::backOrClose)
                .draw("app_empty", (g, r, t) -> {
                    if (!allCategories.isEmpty()) return;
                    g.centeredText(
                            Component.translatable("doctor_m.screen.appearance.empty").withStyle(ChatFormatting.RED),
                            r.centerX(), r.top(), 0xFFFFFFFF);
                });

        // ================= 自动巡航 =================
        book.page("autopilot", 260, 184)
                .skin(Gui.vector(Gui.VectorSpec.TARDIS))
                .title(Component.translatable("doctor_m.autopilot.title"))
                .layout("default", l -> l
                        .put("auto_panel", 16, 34, 228, 56)
                        .put("auto_x", 80, 42, 164, 16)
                        .put("auto_z", 80, 66, 164, 16)
                        .put("auto_labelx", 24, 46, 56, 10)
                        .put("auto_labelz", 24, 70, 56, 10)
                        .put("auto_hint1", 0, 98, 260, 10)
                        .put("auto_hint2", 0, 110, 260, 10)
                        .put("auto_bottomdiv", 16, 138, 228, 1)
                        .put("auto_start", 16, 148, 108, 20)
                        .put("auto_back", 136, 148, 108, 20))
                .draw("auto_panel", (g, r, t) -> drawInnerPanel(g, r.left(), r.top(), r.w, r.h))
                .label("auto_labelx", Component.translatable("doctor_m.autopilot.x").withStyle(ChatFormatting.GRAY))
                .label("auto_labelz", Component.translatable("doctor_m.autopilot.z").withStyle(ChatFormatting.GRAY))
                .edit("auto_x", "~", 16)
                .edit("auto_z", "~", 16)
                .draw("auto_hint1", this::drawAutopilotHint)
                .draw("auto_hint2", (g, r, t) -> g.centeredText(
                        Component.translatable("doctor_m.autopilot.hint_tilde").withStyle(ChatFormatting.DARK_GRAY),
                        r.centerX(), r.top(), 0xFFFFFFFF))
                .divider("auto_bottomdiv", C_DIVIDER)
                .button("auto_start", Component.translatable("doctor_m.autopilot.start")
                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD), this::startAutopilot)
                .button("auto_back", Component.translatable("doctor_m.autopilot.back"), this::backOrClose);

        // 直达指定页（此时 host 还是 null，只改 currentId）
        if (initialPage != null && book.has(initialPage)) {
            show(initialPage);
        }
    }

    // ============================================================
    // 生命周期
    // ============================================================

    @Override
    protected void init() {
        // 外观分类同步（原 TardisAppearanceScreen.init 的逻辑）
        allCategories = TardisAppearanceRegistry.allCategories();
        if (!allCategories.isEmpty()) {
            TardisAppearance original = TardisAppearanceRegistry.get(originalAppearanceId);
            // category 现在带 :leader 之类后缀，要提取纯分类名再比对
            String rawCategory = original != null ? original.category() : null;
            String extracted = TardisAppearanceRegistry.extractCategoryName(rawCategory);
            int idx = allCategories.indexOf(extracted);
            categoryIndex = idx >= 0 ? idx : 0;
            currentCategory = allCategories.get(categoryIndex);
            currentGroupList = TardisAppearanceRegistry.byCategory(currentCategory);
        }

        boolean noInterior = availableInteriors.isEmpty();
        boolean noAppearance = allCategories.isEmpty();

        super.init();

        if (noInterior) {
            page("interior").element("interior_apply").setEnabled(false);
            page("interior").element("interior_done").setEnabled(false);
        }
        if (noAppearance) {
            page("appearance").element("app_apply").setEnabled(false);
            page("appearance").element("app_close").setEnabled(false);
        }
    }

    // ============================================================
    // 内饰逻辑
    // ============================================================

    private void cycleInterior(int dir) {
        if (availableInteriors.isEmpty()) return;
        interiorIndex = (interiorIndex + dir + availableInteriors.size()) % availableInteriors.size();
        previewingInterior = availableInteriors.get(interiorIndex);
    }

    private void applyInterior() {
        if (previewingInterior == null) return;
        ClientPlayNetworking.send(new SetTardisInteriorPayload(tardisId, previewingInterior));
        backOrClose();
    }

    private Component getLocalizedName(Identifier id) {
        String key = "doctor_m.interior." + id.getNamespace() + "." + id.getPath().replace("/", ".");
        return Component.translatableWithFallback(key, id.getPath());
    }

    // ============================================================
    // 外观逻辑
    // ============================================================

    private void cycleInGroup(int dir) {
        if (currentGroupList.isEmpty()) return;
        int idx = 0;
        for (int i = 0; i < currentGroupList.size(); i++) {
            if (Objects.equals(currentGroupList.get(i).id(), previewingAppearance)) {
                idx = i;
                break;
            }
        }
        idx = (idx + dir + currentGroupList.size()) % currentGroupList.size();
        previewingAppearance = currentGroupList.get(idx).id();
    }

    private void cycleCategory(int dir) {
        if (allCategories.isEmpty()) return;
        categoryIndex = (categoryIndex + dir + allCategories.size()) % allCategories.size();
        currentCategory = allCategories.get(categoryIndex);
        currentGroupList = TardisAppearanceRegistry.byCategory(currentCategory);
        if (!currentGroupList.isEmpty()) {
            previewingAppearance = currentGroupList.get(0).id();
        }
    }

    private void applyAppearance() {
        TardisAppearance app = TardisAppearanceRegistry.get(previewingAppearance);
        if (app == null) return;
        List<String> problems = TardisAppearanceAssets.warmUp(previewingAppearance);
        if (!problems.isEmpty()) {
            LOGGER.warn("[TARDIS] appearance {} applied with asset problems: {}", previewingAppearance, String.join("; ", problems));
        }
        ClientPlayNetworking.send(new SetTardisAppearancePayload(tardisId, previewingAppearance));
        backOrClose();
    }

    // ============================================================
    // 自动巡航逻辑
    // ============================================================

    private void startAutopilot() {
        Integer x = parse(page("autopilot").element("auto_x").value(), curX);
        Integer z = parse(page("autopilot").element("auto_z").value(), curZ);
        if (x == null || z == null) {
            autopilotError = Component.translatable("doctor_m.autopilot.bad_coord").withStyle(ChatFormatting.RED);
            return;
        }
        DMClientNetwork.sendSetAutopilot(x, z);
        backOrClose();
    }

    /** "~" = 当前坐标，"~+200" = 当前 + 200，纯数字 = 绝对坐标。 */
    private static Integer parse(String s, double cur) {
        try {
            s = s.trim();
            double v;
            if (s.startsWith("~")) {
                String rest = s.substring(1);
                v = cur + (rest.isEmpty() ? 0.0 : Double.parseDouble(rest));
            } else {
                v = Double.parseDouble(s);
            }
            return Double.isFinite(v) ? (int) Math.round(v) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ============================================================
    // 绘制
    // ============================================================

    private static void drawInnerPanel(Painter g, int x, int y, int w, int h) {
        g.fill(x, y, x + w, y + h, C_PANEL_INNER);
        g.fill(x, y, x + w, y + 1, C_PANEL_BORDER);
        g.fill(x, y + h - 1, x + w, y + h, C_PANEL_BORDER);
        g.fill(x, y, x + 1, y + h, C_PANEL_BORDER);
        g.fill(x + w - 1, y, x + w, y + h, C_PANEL_BORDER);
    }

    // ---------- 内饰 ----------

    private void drawInteriorPreview(Painter g, Rect r, float tick) {
        if (availableInteriors.isEmpty() || previewingInterior == null) return;

        Identifier texturePath = Identifier.fromNamespaceAndPath(
                previewingInterior.getNamespace(), "textures/gui/interior_preview/" + previewingInterior.getPath() + ".png");
        var mc = Minecraft.getInstance();
        if (!mc.getResourceManager().getResource(texturePath).isPresent()) {
            g.centeredText(
                    Component.translatable("doctor_m.screen.interior.no_preview").withStyle(ChatFormatting.DARK_GRAY),
                    r.centerX(), r.centerY(), 0xFFFFFFFF);
            return;
        }
        if (mc.getTextureManager().getTexture(texturePath) != null) {
            g.blitFull(texturePath, r.left() + 2, r.top() + 2, r.w - 4, r.h - 4);
        } else {
            g.centeredText(
                    Component.translatable("doctor_m.screen.interior.texture_unloaded").withStyle(ChatFormatting.YELLOW),
                    r.centerX(), r.centerY() - 4, 0xFFFFFFFF);
        }
    }

    private void drawInteriorName(Painter g, Rect r, float tick) {
        if (availableInteriors.isEmpty()) return;

        Component displayName = previewingInterior != null
                ? getLocalizedName(previewingInterior)
                : Component.translatable("doctor_m.screen.interior.unknown");
        MutableComponent nameText = Component.translatable("doctor_m.screen.interior.current")
                .append(displayName.copy().withStyle(ChatFormatting.WHITE));

        if (Objects.equals(previewingInterior, originalInteriorId)) {
            nameText.append(Component.translatable("doctor_m.screen.interior.applied")
                    .withStyle(ChatFormatting.GREEN));
        }
        g.text(nameText, r.left(), r.top(), 0xFFFFFFFF);
    }

    private void drawInteriorId(Painter g, Rect r, float tick) {
        if (availableInteriors.isEmpty()) return;

        String idStr = previewingInterior != null ? previewingInterior.toString() : "null";
        g.text(Component.translatable("doctor_m.screen.interior.id", idStr)
                .withStyle(ChatFormatting.DARK_GRAY), r.left(), r.top(), 0xFFFFFFFF);
    }

    private void drawInteriorInfo(Painter g, Rect r, float tick) {
        if (availableInteriors.isEmpty()) return;

        drawInnerPanel(g, r.left(), r.top(), r.w, r.h);

        int x = r.left() + 8;
        int y = r.top() + 8;
        g.text(Component.translatable("doctor_m.screen.interior.tips").withStyle(ChatFormatting.GOLD), x, y, 0xFFFFFFFF);
        y += 14;
        g.text(Component.translatable("doctor_m.screen.interior.tip1").withStyle(ChatFormatting.GRAY), x, y, 0xFFFFFFFF);
        y += 12;
        g.text(Component.translatable("doctor_m.screen.interior.tip2").withStyle(ChatFormatting.GRAY), x, y, 0xFFFFFFFF);
        y += 12;
        g.text(Component.translatable("doctor_m.screen.interior.tip3").withStyle(ChatFormatting.GRAY), x, y, 0xFFFFFFFF);
    }

    // ---------- 外观 ----------

    private void drawAppearancePreview(Painter g, Rect r, float tick) {
        if (allCategories.isEmpty()) return;

        TardisAppearance previewApp = TardisAppearanceRegistry.get(previewingAppearance);
        if (previewApp == null || !(previewApp.exterior() instanceof TardisAsset.Bedrock b)) return;

        BedrockModelRef ref = BedrockRenderPipeline.resolve(b.geometry(), b.texture());
        if (ref == null) return;

        float yaw = (System.currentTimeMillis() % 20000L) / 20000f * 360f;
        g.raw().guiRenderState.addPicturesInPictureState(new GuiBedrockModelRenderState(
                ref.geometry(), ref.sprite(), yaw,
                r.left() + 4, r.top() + 4, r.right() - 4, r.bottom() - 4,
                1.0f, null));
    }

    private void drawAppearanceName(Painter g, Rect r, float tick) {
        if (allCategories.isEmpty()) return;
        TardisAppearance preview = TardisAppearanceRegistry.get(previewingAppearance);
        Component displayName = preview != null ? preview.getDisplayName() : Component.literal("?");
        boolean isOriginal = Objects.equals(previewingAppearance, originalAppearanceId);
        MutableComponent nameText = Component.translatable("doctor_m.screen.appearance.current")
                .withStyle(ChatFormatting.GRAY)
                .append(displayName.copy().withStyle(ChatFormatting.WHITE));
        if (isOriginal) {
            // 空格由翻译键 " (已应用)" 提供，不要在这里手动加
            nameText.append(Component.translatable("doctor_m.screen.appearance.applied")
                    .withStyle(ChatFormatting.GREEN));
        }
        g.text(nameText, r.left(), r.top(), 0xFFFFFFFF);
    }

    private void drawAppearanceCategory(Painter g, Rect r, float tick) {
        if (allCategories.isEmpty()) return;

        Component catLabel = TardisAppearanceRegistry.getCategoryComponent(currentCategory);
        g.text(Component.translatable("doctor_m.screen.appearance.category").withStyle(ChatFormatting.GRAY)
                .append(catLabel.copy().withStyle(ChatFormatting.WHITE)), r.left(), r.top(), 0xFFFFFFFF);
    }

    private void drawAppearanceInfo(Painter g, Rect r, float tick) {
        if (allCategories.isEmpty()) return;

        drawInnerPanel(g, r.left(), r.top(), r.w, r.h);

        TardisAppearance preview = TardisAppearanceRegistry.get(previewingAppearance);
        boolean isVariant = preview != null && preview.variant();

        int x = r.left() + 8;
        int y = r.top() + 8;
        if (isVariant) {
            g.text(Component.translatable("doctor_m.screen.appearance.variant").withStyle(ChatFormatting.GOLD), x, y, 0xFFFFFFFF);
            y += 14;
        }
        g.text(Component.translatable("doctor_m.screen.appearance.id", previewingAppearance.toString())
                .withStyle(ChatFormatting.GRAY), x, y, 0xFFFFFFFF);
        y += 14;
        g.text(Component.translatable("doctor_m.screen.appearance.info_placeholder")
                .withStyle(ChatFormatting.DARK_GRAY), x, y, 0xFFFFFFFF);
    }

    // ---------- 自动巡航 ----------

    private void drawAutopilotHint(Painter g, Rect r, float tick) {
        if (autopilotError != null) {
            g.centeredText(autopilotError, r.centerX(), r.top(), 0xFFFFFFFF);
        } else {
            g.centeredText(Component.translatable("doctor_m.autopilot.hint_pos", (int) curX, (int) curZ)
                    .withStyle(ChatFormatting.GRAY), r.centerX(), r.top(), 0xFFFFFFFF);
        }
    }
}