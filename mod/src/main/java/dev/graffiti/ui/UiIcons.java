package dev.graffiti.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Optional;

/** Реестр 16×16 текстур GUI-иконок граффити и единые хелперы отрисовки кнопок с иконками и тултипами. */
public final class UiIcons {
    public static final int ICON_SIZE = 16;

    public static final Identifier TOOL_ROUND_BRUSH = gui("tool_round_brush.png");
    public static final Identifier PANEL_HIDE = gui("panel_hide.png");
    public static final Identifier PANEL_SHOW = gui("panel_show.png");
    public static final Identifier TAB_BRUSHES = gui("tab_brushes.png");
    public static final Identifier TAB_LAYERS = gui("tab_layers.png");
    public static final Identifier TAB_TEMPLATES = gui("tab_templates.png");
    public static final Identifier ACTION_UNDO = gui("action_undo.png");
    public static final Identifier ACTION_REDO = gui("action_redo.png");
    public static final Identifier ACTION_DELETE = gui("action_delete.png");
    public static final Identifier LAYER_NEW = gui("layer_new.png");
    public static final Identifier LAYER_EDIT = gui("layer_edit.png");
    public static final Identifier TEMPLATE_PLACE = gui("template_place.png");
    public static final Identifier ACTION_CONFIRM = gui("action_confirm.png");
    public static final Identifier ACTION_REFRAME = gui("action_reframe.png");
    public static final Identifier ACTION_EXIT = gui("action_exit.png");

    private UiIcons() {
    }

    private static Identifier gui(String fileName) {
        return Identifier.fromNamespaceAndPath("graffiti", "textures/gui/" + fileName);
    }

    /** Рисует 16×16 текстуру строго 1:1 с ARGB-оттенком (без искажения пикселей). */
    public static void drawIcon(GuiGraphicsExtractor gui, Identifier icon, int x, int y, int tintArgb) {
        gui.blit(RenderPipelines.GUI_TEXTURED, icon, x, y, 0.0f, 0.0f, ICON_SIZE, ICON_SIZE, ICON_SIZE, ICON_SIZE, tintArgb);
    }

    public static void drawIconCentered(GuiGraphicsExtractor gui, Identifier icon, int x, int y, int w, int h, int tintArgb) {
        drawIcon(gui, icon, x + (w - ICON_SIZE) / 2, y + (h - ICON_SIZE) / 2, tintArgb);
    }

    /**
     * Рисует центрированную пару [иконка 16×16 + отступ + подпись] внутри прямоугольника.
     * Если подпись не помещается рядом с иконкой, она обрезается многоточием (а при совсем узкой кнопке
     * остаётся одна центрированная иконка).
     */
    public static void drawIconAndText(
            GuiGraphicsExtractor gui,
            Font font,
            Identifier icon,
            String text,
            int x,
            int y,
            int w,
            int h,
            int tintArgb,
            int textColor,
            boolean textShadow) {
        if (text == null || text.isEmpty()) {
            drawIconCentered(gui, icon, x, y, w, h, tintArgb);
            return;
        }
        int gap = 3;
        int maxContentW = Math.max(0, w - 6);
        int textMaxW = maxContentW - ICON_SIZE - gap;
        String fitted = textMaxW >= 10 ? UiDraw.ellipsize(font, text, textMaxW) : "";
        if (fitted.isEmpty()) {
            drawIconCentered(gui, icon, x, y, w, h, tintArgb);
            return;
        }
        int totalW = ICON_SIZE + gap + font.width(fitted);
        int startX = x + (w - totalW) / 2;
        drawIcon(gui, icon, startX, y + (h - ICON_SIZE) / 2, tintArgb);
        gui.text(font, fitted, startX + ICON_SIZE + gap, y + (h - 8) / 2, textColor, textShadow);
    }

    /** Кнопка с фоном, рамкой, иконкой (и опциональной подписью) и мгновенным тултипом при наведении. */
    public static void renderActionButton(
            GuiGraphicsExtractor gui,
            Font font,
            Rect r,
            Identifier icon,
            String text,
            Component tooltip,
            int mx,
            int my,
            boolean enabled,
            int baseBg,
            int accentBorder) {
        boolean hovered = enabled && r.contains(mx, my);
        int bg = !enabled ? 0xFF15171B : (hovered ? UiDraw.lightenRgb(baseBg, 18) : baseBg);
        int border = !enabled ? 0xFF23262C : (hovered ? 0xFFE5E7EB : accentBorder);
        int fg = enabled ? 0xFFF3F4F6 : 0xFF6B7280;
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), bg);
        UiDraw.border(gui, r.x(), r.y(), r.right(), r.bottom(), border);

        if (icon != null && text != null && !text.isEmpty()) {
            drawIconAndText(gui, font, icon, text, r.x(), r.y(), r.w(), r.h(), fg, fg, false);
        } else if (icon != null) {
            drawIconCentered(gui, icon, r.x(), r.y(), r.w(), r.h(), fg);
        } else if (text != null) {
            String fitted = UiDraw.ellipsize(font, text, Math.max(0, r.w() - 6));
            gui.centeredText(font, fitted, r.x() + r.w() / 2, r.y() + (r.h() - 8) / 2, fg);
        }

        if (tooltip != null && r.contains(mx, my)) {
            gui.setTooltipForNextFrame(font, List.of(tooltip), Optional.empty(), mx, my);
        }
    }
}
