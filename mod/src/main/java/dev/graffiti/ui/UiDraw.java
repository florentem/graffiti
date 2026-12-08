package dev.graffiti.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Общие примитивы отрисовки и расчёта геометрии UI-компонентов граффити. */
public final class UiDraw {
    private UiDraw() {
    }

    public static void border(GuiGraphicsExtractor gui, int x1, int y1, int x2, int y2, int color) {
        gui.fill(x1, y1, x2, y1 + 1, color);
        gui.fill(x1, y2 - 1, x2, y2, color);
        gui.fill(x1, y1, x1 + 1, y2, color);
        gui.fill(x2 - 1, y1, x2, y2, color);
    }

    public static int lightenRgb(int argb, int delta) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, ((argb >> 16) & 0xFF) + delta);
        int g = Math.min(255, ((argb >> 8) & 0xFF) + delta);
        int b = Math.min(255, (argb & 0xFF) + delta);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    public static String ellipsize(Font font, String text, int maxWidth) {
        if (text == null || text.isEmpty() || maxWidth <= 0) {
            return "";
        }
        if (font.width(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "…";
        int ellipsisW = font.width(ellipsis);
        if (maxWidth <= ellipsisW) {
            return "";
        }
        int avail = maxWidth - ellipsisW;
        int end = text.length();
        while (end > 0 && font.width(text.substring(0, end)) > avail) {
            end--;
        }
        return text.substring(0, end) + ellipsis;
    }
}
