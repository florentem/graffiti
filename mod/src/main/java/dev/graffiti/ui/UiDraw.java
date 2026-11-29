package dev.graffiti.ui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Общие примитивы отрисовки панелей граффити. */
final class UiDraw {
    private UiDraw() {
    }

    static void border(GuiGraphicsExtractor gui, int x1, int y1, int x2, int y2, int color) {
        gui.fill(x1, y1, x2, y1 + 1, color);
        gui.fill(x1, y2 - 1, x2, y2, color);
        gui.fill(x1, y1, x1 + 1, y2, color);
        gui.fill(x2 - 1, y1, x2, y2, color);
    }
}
