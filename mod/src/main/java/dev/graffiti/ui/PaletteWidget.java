package dev.graffiti.ui;

import dev.graffiti.canvas.ColorUtils;
import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.config.GraffitiConfig;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.Optional;

/**
 * Палитра мапарт-цветов выживания для панелей рисования (на стенах и в редакторе шаблонов):
 * превью активного цвета, три тона, сетка 9×7 и ряд из 9 избранных слотов под ней.
 *
 * Клик по цвету сразу выбирает его. Цвет (с текущим тоном) можно перетащить из сетки или из другого
 * слота в любой слот — это сохраняет или перезаписывает слот. Клик по слоту выбирает сохранённый цвет
 * вместе с тоном, Shift+клик записывает в слот активный цвет, ПКМ очищает слот. Слоты хранятся в конфиге.
 */
public final class PaletteWidget {
    public enum ClickResult {
        /** Клик не по палитре. */
        NONE,
        /** Клик обработан, активный цвет не менялся. */
        CONSUMED,
        /** Выбран новый активный цвет. */
        COLOR_CHOSEN
    }

    private static final MapArtPalette.Tone[] TONES = MapArtPalette.Tone.values();
    private static final int COLS = 9;
    private static final int CELL_W = 13;
    private static final int CELL_H = 11;
    private static final double DRAG_START_PX = 3.0;

    private final GraffitiConfig config;
    private MapArtPalette.Entry entry = MapArtPalette.getEntryByMapId(1);
    private MapArtPalette.Tone tone = MapArtPalette.Tone.NORMAL;

    private int previewX;
    private int previewY;
    private final Rect[] toneRects = new Rect[TONES.length];
    private final Rect[] swatchRects = new Rect[MapArtPalette.baseColorCount()];
    private final Rect[] slotRects = new Rect[GraffitiConfig.SAVED_COLOR_SLOTS];
    private Rect gridRect = Rect.EMPTY;
    private Rect slotsRect = Rect.EMPTY;

    // Перетаскивание цвета в слот: нажатие «взводит» перенос, движение дальше порога его начинает.
    private boolean tracking = false;
    private boolean dragging = false;
    private int dragArgb = 0;
    private double pressX;
    private double pressY;

    public PaletteWidget(GraffitiConfig config) {
        this.config = config;
        for (int i = 0; i < toneRects.length; i++) {
            toneRects[i] = Rect.EMPTY;
        }
        for (int i = 0; i < swatchRects.length; i++) {
            swatchRects[i] = Rect.EMPTY;
        }
        for (int i = 0; i < slotRects.length; i++) {
            slotRects[i] = Rect.EMPTY;
        }
    }

    public int activeArgb() {
        return entry.argb(tone);
    }

    public MapArtPalette.Tone tone() {
        return tone;
    }

    /** Выбирает ближайший цвет палитры (с тоном) — для пипетки и слотов. */
    public void pick(int argb) {
        MapArtPalette.ColorSelection match = MapArtPalette.nearest(argb);
        entry = match.entry();
        tone = match.tone();
    }

    public void lighter() {
        tone = tone.lighter();
    }

    public void darker() {
        tone = tone.darker();
    }

    public boolean isTracking() {
        return tracking;
    }

    /** Раскладывает палитру сверху вниз начиная с y; возвращает y под последним рядом. */
    public int layout(int innerX, int innerW, int centerX, int y) {
        previewX = innerX;
        previewY = y;
        y += 17;

        int toneGap = 3;
        int toneW = (innerW - toneGap * 2) / 3;
        for (int i = 0; i < TONES.length; i++) {
            toneRects[i] = new Rect(innerX + i * (toneW + toneGap), y, toneW, 16);
        }
        y += 16 + 3;

        int gridW = COLS * CELL_W;
        int rows = (swatchRects.length + COLS - 1) / COLS;
        int gridX = centerX - gridW / 2;
        gridRect = new Rect(gridX, y, gridW, rows * CELL_H);
        for (int i = 0; i < swatchRects.length; i++) {
            swatchRects[i] = new Rect(gridX + (i % COLS) * CELL_W, y + (i / COLS) * CELL_H, CELL_W, CELL_H);
        }
        y += gridRect.h() + 4;

        slotsRect = new Rect(gridX, y, gridW, CELL_H);
        for (int i = 0; i < slotRects.length; i++) {
            slotRects[i] = new Rect(gridX + i * CELL_W, y, CELL_W, CELL_H);
        }
        return y + CELL_H;
    }

    public void render(GuiGraphicsExtractor gui, Font font, int mx, int my) {
        int current = activeArgb();
        gui.fill(previewX, previewY, previewX + 18, previewY + 14, current);
        UiDraw.border(gui, previewX, previewY, previewX + 18, previewY + 14, 0xFFE5E7EB);
        gui.text(font, ColorUtils.toHexRgb(current), previewX + 23, previewY + 3, 0xFFD1D5DB, false);

        for (int i = 0; i < TONES.length; i++) {
            MapArtPalette.Tone t = TONES[i];
            Rect r = toneRects[i];
            boolean selected = tone == t;
            gui.fill(r.x(), r.y(), r.right(), r.y() + 5, entry.argb(t));
            gui.fill(r.x(), r.y() + 5, r.right(), r.bottom(), selected ? 0xFF2B2E36 : 0xFF17191D);
            UiDraw.border(gui, r.x(), r.y(), r.right(), r.bottom(),
                    selected ? 0xFFF3F4F6 : (r.contains(mx, my) ? 0xFF7B808C : 0xFF32353D));
            gui.centeredText(font, t.shortLabel(), r.x() + r.w() / 2, r.y() + 6, selected ? 0xFFF9FAFB : 0xFFB8BDC7);
        }

        gui.fill(gridRect.x(), gridRect.y(), gridRect.right(), gridRect.bottom(), 0xFF0E0F12);
        List<MapArtPalette.Entry> entries = MapArtPalette.entries();
        int selectedIdx = -1;
        int hoveredIdx = -1;
        for (int i = 0; i < entries.size(); i++) {
            MapArtPalette.Entry e = entries.get(i);
            Rect r = swatchRects[i];
            gui.fill(r.x(), r.y(), r.right(), r.bottom(), e.argb(tone));
            if (e.mapColorId() == entry.mapColorId()) {
                selectedIdx = i;
            }
            if (r.contains(mx, my)) {
                hoveredIdx = i;
            }
        }
        UiDraw.border(gui, gridRect.x() - 1, gridRect.y() - 1, gridRect.right() + 1, gridRect.bottom() + 1, 0xFF282B31);
        if (hoveredIdx >= 0 && hoveredIdx != selectedIdx) {
            Rect hr = swatchRects[hoveredIdx];
            UiDraw.border(gui, hr.x(), hr.y(), hr.right(), hr.bottom(), 0xFFE5E7EB);
        }
        if (selectedIdx >= 0) {
            Rect sr = swatchRects[selectedIdx];
            UiDraw.border(gui, sr.x() - 1, sr.y() - 1, sr.right() + 1, sr.bottom() + 1, 0xFF000000);
            UiDraw.border(gui, sr.x(), sr.y(), sr.right(), sr.bottom(), 0xFFFFFFFF);
        }

        int hoveredSlot = -1;
        for (int i = 0; i < slotRects.length; i++) {
            Rect r = slotRects[i];
            int argb = config.getSavedColor(i);
            boolean hovered = r.contains(mx, my);
            if (hovered) {
                hoveredSlot = i;
            }
            if (argb != 0) {
                gui.fill(r.x() + 1, r.y() + 1, r.right() - 1, r.bottom() - 1, argb);
            } else {
                gui.fill(r.x() + 1, r.y() + 1, r.right() - 1, r.bottom() - 1, 0xFF15171B);
                gui.fill(r.x() + 6, r.y() + 3, r.x() + 7, r.bottom() - 3, 0xFF3A3E47);
                gui.fill(r.x() + 4, r.y() + 5, r.right() - 4, r.y() + 6, 0xFF3A3E47);
            }
            int border = 0xFF2B2E35;
            if (dragging && hovered) {
                border = 0xFFFDE68A;
            } else if (argb != 0 && argb == current) {
                border = 0xFFFFFFFF;
            } else if (hovered) {
                border = 0xFF9CA3AF;
            }
            UiDraw.border(gui, r.x(), r.y(), r.right(), r.bottom(), border);
        }
        if (hoveredSlot >= 0 && !dragging) {
            String key = config.getSavedColor(hoveredSlot) != 0
                    ? "graffiti.palette.slot.tooltip_filled"
                    : "graffiti.palette.slot.tooltip_empty";
            gui.setTooltipForNextFrame(font, List.of(Component.translatable(key, hoveredSlot + 1)), Optional.empty(), mx, my);
        }
    }

    /** Цвет, «прилипший» к курсору при перетаскивании (рисуется поверх всего экрана). */
    public void renderDragOverlay(GuiGraphicsExtractor gui, int mx, int my) {
        if (!dragging) {
            return;
        }
        gui.fill(mx + 4, my + 4, mx + 16, my + 14, dragArgb);
        UiDraw.border(gui, mx + 3, my + 3, mx + 17, my + 15, 0xFFFFFFFF);
    }

    public ClickResult mouseClicked(double mx, double my, int button, boolean shift) {
        int slot = indexOf(slotRects, mx, my);
        if (button == 1) {
            if (slot >= 0) {
                config.setSavedColor(slot, 0);
                return ClickResult.CONSUMED;
            }
            return ClickResult.NONE;
        }
        if (button != 0) {
            return ClickResult.NONE;
        }
        if (slot >= 0) {
            int saved = config.getSavedColor(slot);
            if (shift || saved == 0) {
                config.setSavedColor(slot, activeArgb());
                return ClickResult.CONSUMED;
            }
            pick(saved);
            startTracking(saved, mx, my);
            return ClickResult.COLOR_CHOSEN;
        }
        for (int i = 0; i < toneRects.length; i++) {
            if (toneRects[i].contains(mx, my)) {
                tone = TONES[i];
                return ClickResult.COLOR_CHOSEN;
            }
        }
        int swatch = indexOf(swatchRects, mx, my);
        if (swatch >= 0) {
            entry = MapArtPalette.entries().get(swatch);
            startTracking(activeArgb(), mx, my);
            return ClickResult.COLOR_CHOSEN;
        }
        return ClickResult.NONE;
    }

    /** true, пока виджет ведёт нажатие (экран не должен трактовать его как мазок или перенос панели). */
    public boolean mouseDragged(double mx, double my) {
        if (!tracking) {
            return false;
        }
        if (!dragging && Math.hypot(mx - pressX, my - pressY) >= DRAG_START_PX) {
            dragging = true;
        }
        return true;
    }

    public boolean mouseReleased(double mx, double my) {
        if (!tracking) {
            return false;
        }
        if (dragging) {
            int slot = indexOf(slotRects, mx, my);
            if (slot >= 0) {
                config.setSavedColor(slot, dragArgb);
            }
        }
        tracking = false;
        dragging = false;
        return true;
    }

    public void cancelDrag() {
        tracking = false;
        dragging = false;
    }

    private void startTracking(int argb, double mx, double my) {
        tracking = true;
        dragging = false;
        dragArgb = argb;
        pressX = mx;
        pressY = my;
    }

    private static int indexOf(Rect[] rects, double mx, double my) {
        for (int i = 0; i < rects.length; i++) {
            if (rects[i].contains(mx, my)) {
                return i;
            }
        }
        return -1;
    }
}
