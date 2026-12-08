package dev.graffiti.ui;

import dev.graffiti.i18n.GraffitiText;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/**
 * Модальное подтверждение поверх экрана рисования: Enter или кнопка «Да» — подтвердить,
 * Esc, кнопка «Нет» или клик мимо окна — закрыть без действия. Пока открыто, перехватывает весь ввод.
 */
final class ConfirmDialog {
    private static final int W = 252;
    private static final int H = 70;
    private static final int BTN_H = 20;

    private final String title;
    private final String message;
    private final String confirmLabel;
    private final Runnable onConfirm;

    private Rect box = Rect.EMPTY;
    private Rect confirmBtn = Rect.EMPTY;
    private Rect cancelBtn = Rect.EMPTY;

    ConfirmDialog(String title, String message, String confirmLabel, Runnable onConfirm) {
        this.title = title;
        this.message = message;
        this.confirmLabel = confirmLabel;
        this.onConfirm = onConfirm;
    }

    void render(GuiGraphicsExtractor gui, Font font, int screenW, int screenH, int mx, int my) {
        layout(screenW, screenH);
        gui.fill(0, 0, screenW, screenH, 0x88000000);
        gui.fill(box.x(), box.y(), box.right(), box.bottom(), 0xF2121316);
        UiDraw.border(gui, box.x(), box.y(), box.right(), box.bottom(), 0xFFF59E0B);
        gui.centeredText(font, title, box.x() + W / 2, box.y() + 7, 0xFFFDE68A);
        gui.centeredText(font, UiDraw.ellipsize(font, message, W - 12), box.x() + W / 2, box.y() + 22, 0xFFD1D5DB);
        button(gui, font, confirmBtn, UiIcons.ACTION_CONFIRM, confirmLabel + " [Enter]", mx, my, 0xFF691920, 0xFFDC2626);
        button(gui, font, cancelBtn, UiIcons.ACTION_EXIT, GraffitiText.tr("graffiti.dialog.cancel") + " [Esc]", mx, my, 0xFF1E2025, 0xFF454952);
    }

    /** Всегда true: модальное окно поглощает клики. Возвращает, закрыть ли диалог, через {@link #isDone()}. */
    boolean mouseClicked(double mx, double my) {
        if (confirmBtn.contains(mx, my)) {
            done = true;
            onConfirm.run();
        } else if (cancelBtn.contains(mx, my) || !box.contains(mx, my)) {
            done = true;
        }
        return true;
    }

    void confirm() {
        done = true;
        onConfirm.run();
    }

    void cancel() {
        done = true;
    }

    boolean isDone() {
        return done;
    }

    private boolean done = false;

    private void layout(int screenW, int screenH) {
        int x = (screenW - W) / 2;
        int y = (screenH - H) / 2;
        box = new Rect(x, y, W, H);
        int bw = (W - 18) / 2;
        confirmBtn = new Rect(x + 6, y + H - BTN_H - 6, bw, BTN_H);
        cancelBtn = new Rect(x + W - 6 - bw, y + H - BTN_H - 6, bw, BTN_H);
    }

    private static void button(
            GuiGraphicsExtractor gui,
            Font font,
            Rect r,
            Identifier icon,
            String text,
            int mx,
            int my,
            int bg,
            int accent) {
        boolean hovered = r.contains(mx, my);
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), hovered ? UiDraw.lightenRgb(bg, 18) : bg);
        UiDraw.border(gui, r.x(), r.y(), r.right(), r.bottom(), hovered ? 0xFFE5E7EB : accent);
        UiIcons.drawIconAndText(gui, font, icon, text, r.x(), r.y(), r.w(), r.h(), 0xFFF3F4F6, 0xFFF3F4F6, false);
    }
}
