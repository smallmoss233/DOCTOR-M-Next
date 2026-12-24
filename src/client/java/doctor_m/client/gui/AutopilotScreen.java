package doctor_m.client.gui;

import doctor_m.client.network.DMClientNetwork;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * RWF 自动巡航目的地：X/Z 两个输入框（~ = 当前坐标，~+200 = 相对；纯数字 = 绝对），"开始巡航" → C2S。
 * 面板样式照 {@link TardisAppearanceScreen}（同配色、同头部、同按钮组）。
 */
public class AutopilotScreen extends Screen {

    // ===== 布局常量 =====
    private static final int PANEL_W = 260;
    private static final int PANEL_H = 184;
    private static final int HEADER_H = 26;
    private static final int PAD = 16;
    private static final int LABEL_W = 64;
    private static final int EDIT_H = 16;
    private static final int ROW_STEP = 24;
    private static final int BTN_H = 20;

    // ===== 配色（与外观 UI 同一套） =====
    private static final int C_BG = 0xF0000000;
    private static final int C_BORDER = 0xFFB088FF;
    private static final int C_BORDER_GLOW = 0x50B088FF;
    private static final int C_ACCENT = 0xFFD0A8FF;
    private static final int C_HEADER_BG = 0x60000000;
    private static final int C_PANEL_INNER = 0x25FFFFFF;
    private static final int C_PANEL_BORDER = 0x40FFFFFF;
    private static final int C_DIVIDER = 0x30FFFFFF;

    // ===== 输入 =====
    private final double curX, curZ; // 服务端随 UI 下发的当前位置——"~" 相对坐标的基准

    // ===== 状态 =====
    private EditBox xBox, zBox;
    private Component error;

    // ===== 运行布局 =====
    private int innerX, innerW;
    private int row0Y, boxX, boxW;
    private int hint1Y, hint2Y, bottomBtnY;

    public AutopilotScreen(double curX, double curZ) {
        super(Component.translatable("doctor_m.autopilot.title"));
        this.curX = curX;
        this.curZ = curZ;
    }

    @Override
    protected void init() {
        super.init();
        int panelX = (width - PANEL_W) / 2;
        int panelY = (height - PANEL_H) / 2;
        innerX = panelX + PAD;
        innerW = PANEL_W - PAD * 2;
        row0Y = panelY + HEADER_H + PAD;
        boxX = innerX + LABEL_W;
        boxW = innerW - LABEL_W;
        hint1Y = row0Y + ROW_STEP + EDIT_H + 16;
        hint2Y = hint1Y + 12;
        bottomBtnY = panelY + PANEL_H - PAD - BTN_H;

        // ===== 两行输入 =====
        xBox = new EditBox(this.font, boxX, row0Y, boxW, EDIT_H, Component.translatable("doctor_m.autopilot.x"));
        zBox = new EditBox(this.font, boxX, row0Y + ROW_STEP, boxW, EDIT_H, Component.translatable("doctor_m.autopilot.z"));
        for (EditBox box : new EditBox[]{xBox, zBox}) {
            box.setMaxLength(16);
            addRenderableWidget(box);
        }

        xBox.setValue("~");
        zBox.setValue("~");

        // ===== 底部按钮（两组统一宽度） =====
        int btnW = (innerW - 12) / 2;
        addRenderableWidget(Button.builder(
                        Component.translatable("doctor_m.autopilot.start").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD),
                        b -> start())
                .pos(innerX, bottomBtnY).size(btnW, BTN_H).build());
        addRenderableWidget(Button.builder(
                        Component.translatable("doctor_m.autopilot.back"),
                        b -> onClose())
                .pos(innerX + btnW + 12, bottomBtnY).size(btnW, BTN_H).build());
    }

    // ============================================================
    // 逻辑
    // ============================================================

    private void start() {
        Integer x = parse(xBox.getValue(), curX);
        Integer z = parse(zBox.getValue(), curZ);
        if (x == null || z == null) {
            error = Component.translatable("doctor_m.autopilot.bad_coord").withStyle(ChatFormatting.RED);
            return;
        }
        DMClientNetwork.sendSetAutopilot(x, z);
        onClose();
    }

    /** "~" = 当前坐标，"~+200" = 当前 + 200，纯数字 = 绝对坐标。解析不了返回 null（屏幕红字提示）。 */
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
            return Double.isFinite(v) ? (int) Math.round(v) : null; // 挡掉 NaN / Infinity
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ============================================================
    // 渲染
    // ============================================================

    @Override
    public void extractBackground(GuiGraphicsExtractor ctx, int mouseX, int mouseY, float partialTick) {
        // 留空
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor ctx, int mouseX, int mouseY, float partialTick) {
        int px = (width - PANEL_W) / 2;
        int py = (height - PANEL_H) / 2;
        int pr = px + PANEL_W;
        int pb = py + PANEL_H;

        // ===== 阴影 =====
        ctx.fill(px - 3, py - 3, pr + 3, pb + 3, 0x40000000);
        ctx.fill(px - 2, py - 2, pr + 2, pb + 2, 0x50000000);
        ctx.fill(px - 1, py - 1, pr + 1, pb + 1, 0x80000000);

        // ===== 背景 + 边框 =====
        ctx.fill(px, py, pr, pb, C_BG);
        ctx.fill(px, py, pr, py + 1, C_BORDER);
        ctx.fill(px, pb - 1, pr, pb, C_BORDER);
        ctx.fill(px, py, px + 1, pb, C_BORDER);
        ctx.fill(pr - 1, py, pr, pb, C_BORDER);

        // ===== 内发光 =====
        ctx.fill(px + 1, py + 1, pr - 1, py + 2, C_BORDER_GLOW);
        ctx.fill(px + 1, py + 1, px + 2, pb - 1, C_BORDER_GLOW);
        ctx.fill(pr - 2, py + 1, pr - 1, pb - 1, C_BORDER_GLOW);
        ctx.fill(px + 1, pb - 2, pr - 1, pb - 1, C_BORDER_GLOW);

        // ===== 标题栏 =====
        ctx.fill(px + 1, py + 1, pr - 1, py + HEADER_H, C_HEADER_BG);
        ctx.fill(px + 1, py + HEADER_H, pr - 1, py + HEADER_H + 1, C_ACCENT);
        MutableComponent titleText = Component.literal("✦ ").withStyle(ChatFormatting.LIGHT_PURPLE)
                .append(this.title.copy().withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" ✦").withStyle(ChatFormatting.LIGHT_PURPLE));
        ctx.centeredText(this.font, titleText, px + PANEL_W / 2, py + 8, 0xFFFFFFFF);

        // ===== 输入区（内面板 + 左侧标签，输入框本身是控件，由 super 渲染在面板之上） =====
        drawInnerPanel(ctx, innerX, row0Y - 8, innerW, ROW_STEP + EDIT_H + 16);
        ctx.text(this.font, Component.translatable("doctor_m.autopilot.x").withStyle(ChatFormatting.GRAY), innerX + 8, row0Y + 4, 0xFFFFFFFF);
        ctx.text(this.font, Component.translatable("doctor_m.autopilot.z").withStyle(ChatFormatting.GRAY), innerX + 8, row0Y + ROW_STEP + 4, 0xFFFFFFFF);

        // ===== 提示 / 错误（错误顶掉第一行提示） =====
        if (error != null) {
            ctx.centeredText(this.font, error, px + PANEL_W / 2, hint1Y, 0xFFFFFFFF);
        } else {
            ctx.centeredText(this.font, Component.translatable("doctor_m.autopilot.hint_pos", (int) curX, (int) curZ).withStyle(ChatFormatting.GRAY),
                    px + PANEL_W / 2, hint1Y, 0xFFFFFFFF);
        }
        ctx.centeredText(this.font, Component.translatable("doctor_m.autopilot.hint_tilde").withStyle(ChatFormatting.DARK_GRAY),
                px + PANEL_W / 2, hint2Y, 0xFFFFFFFF);

        // ===== 底部分隔线 =====
        ctx.fill(innerX, bottomBtnY - 10, pr - PAD, bottomBtnY - 9, C_DIVIDER);

        // 渲染控件（自动）
        super.extractRenderState(ctx, mouseX, mouseY, partialTick);
    }

    private void drawInnerPanel(GuiGraphicsExtractor ctx, int x, int y, int w, int h) {
        ctx.fill(x, y, x + w, y + h, C_PANEL_INNER);
        ctx.fill(x, y, x + w, y + 1, C_PANEL_BORDER);
        ctx.fill(x, y + h - 1, x + w, y + h, C_PANEL_BORDER);
        ctx.fill(x, y, x + 1, y + h, C_PANEL_BORDER);
        ctx.fill(x + w - 1, y, x + w, y + h, C_PANEL_BORDER);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}