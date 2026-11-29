package dev.graffiti.ui;

import dev.graffiti.i18n.GraffitiText;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Модальное подтверждение поверх экрана рисования: Enter или кнопка «Да» — подтвердить,
 * Esc, кнопка «Нет» или клик мимо окна — закрыть без действия. Пока открыто, перехватывает весь ввод.
 */
final class ConfirmDialog {
    private static final int W = 230;
    private static final int H = 62;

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
        gui.centeredText(font, ellipsize(font, message, W - 12), box.x() + W / 2, box.y() + 21, 0xFFD1D5DB);
        button(gui, font, confirmBtn, confirmLabel + " [Enter]", mx, my, 0xFF691920, 0xFFDC2626);
        button(gui, font, cancelBtn, GraffitiText.tr("graffiti.dialog.cancel") + " [Esc]", mx, my, 0xFF1E2025, 0xFF454952);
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
        confirmBtn = new Rect(x + 6, y + H - 22, bw, 16);
        cancelBtn = new Rect(x + W - 6 - bw, y + H - 22, bw, 16);
    }

    private static void button(GuiGraphicsExtractor gui, Font font, Rect r, String text, int mx, int my, int bg, int accent) {
        boolean hovered = r.contains(mx, my);
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), hovered ? (bg | 0x00202020) : bg);
        UiDraw.border(gui, r.x(), r.y(), r.right(), r.bottom(), hovered ? 0xFFE5E7EB : accent);
        gui.centeredText(font, text, r.x() + r.w() / 2, r.y() + 4, 0xFFF3F4F6);
    }

    private static String ellipsize(Font font, String text, int maxW) {
        if (font.width(text) <= maxW) {
            return text;
        }
        int end = text.length();
        while (end > 0 && font.width(text.substring(0, end) + "…") > maxW) {
            end--;
        }
        return text.substring(0, end) + "…";
    }
}
