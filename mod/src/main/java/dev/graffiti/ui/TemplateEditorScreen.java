package dev.graffiti.ui;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import dev.graffiti.canvas.BrushTool;
import dev.graffiti.canvas.GraffitiCanvas;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.i18n.GraffitiText;
import dev.graffiti.selection.SelectionController;
import dev.graffiti.template.GraffitiTemplate;
import dev.graffiti.template.TemplateStore;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Полноэкранный 2D-редактор шаблонов граффити (G → Enter без рамки или T в режиме выделения).
 *
 * Чёрный фон, холст 320×320 пикселей (20×20 блоков по 16) с сеткой блоков и — при приближении — пикселей.
 * Те же инструменты, палитра и избранные цвета, что и на стенах; Ctrl+колесо — зум к курсору, СКМ — панорама.
 * Enter спрашивает название и сохраняет PNG без фона с обрезкой пустых полей. Esc снимает временные
 * состояния и только потом спрашивает подтверждение выхода (назад к выбору области).
 */
public final class TemplateEditorScreen extends Screen {
    public static final int CANVAS_SIZE = 320;
    private static final int BLOCK_PX = 16;
    private static final int PANEL_W = 152;
    private static final double MAX_SCALE = 40.0;
    private static final double ZOOM_STEP = 1.25;
    private static final AtomicInteger TEX_SEQ = new AtomicInteger();

    private enum Drag {
        NONE,
        STROKE,
        LINE,
        SLIDER,
        PAN
    }

    private final SelectionController controller;
    private final GraffitiCanvas canvas = new GraffitiCanvas(CANVAS_SIZE, CANVAS_SIZE, null);
    private final PaletteWidget palette;
    private final TemplateStore store = TemplateStore.createDefault();

    private final Identifier texId = Identifier.fromNamespaceAndPath("graffiti", "template_editor/canvas_" + TEX_SEQ.incrementAndGet());
    private DynamicTexture texture;

    private BrushTool tool = BrushTool.ROUND_BRUSH;
    private GraffitiCanvas.BrushShape shape = GraffitiCanvas.BrushShape.ROUND;
    private int brushSize = 2;

    // Вид: экранная позиция угла холста и размер пикселя холста в GUI-пикселях.
    private double scale = -1.0;
    private double offX;
    private double offY;

    private Drag drag = Drag.NONE;
    private double lastX;
    private double lastY;
    private double lineOriginX;
    private double lineOriginY;

    private int[] lastSavedPixels = new int[CANVAS_SIZE * CANVAS_SIZE];
    private ConfirmDialog dialog;
    private EditBox nameBox;
    private String bannerText;
    private long bannerUntilMs;

    private Rect panel = Rect.EMPTY;
    private Rect area = Rect.EMPTY;
    private int dividerY;
    private int bottomDividerY;
    private final Rect[] toolRects = new Rect[BrushTool.values().length];
    private Rect sizeSlider = Rect.EMPTY;
    private Rect undoBtn = Rect.EMPTY;
    private Rect redoBtn = Rect.EMPTY;
    private Rect clearBtn = Rect.EMPTY;
    private Rect saveBtn = Rect.EMPTY;
    private Rect exitBtn = Rect.EMPTY;

    public TemplateEditorScreen(GraffitiConfig config, SelectionController controller) {
        super(Component.translatable("graffiti.template.editor.title"));
        this.controller = controller;
        this.palette = new PaletteWidget(config);
        Arrays.fill(toolRects, Rect.EMPTY);
    }

    @Override
    protected void init() {
        super.init();
        if (texture == null && minecraft != null) {
            texture = new DynamicTexture(() -> "graffiti_template_editor", CANVAS_SIZE, CANVAS_SIZE, true);
            minecraft.getTextureManager().register(texId, texture);
            uploadCanvas();
        }
        layout();
        if (scale < 0) {
            resetView();
        }
        if (nameBox != null) {
            // Смена размера окна пересоздаёт виджеты — возвращаем открытый ввод имени.
            String value = nameBox.getValue();
            openNamePrompt();
            nameBox.setValue(value);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        gui.fill(0, 0, width, height, 0xFF000000);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mx, int my, float partialTick) {
        layout();
        if (canvas.consumeDirtyFlag()) {
            uploadCanvas();
        }
        int uiMx = (dialog == null && nameBox == null) ? mx : -1;
        int uiMy = (dialog == null && nameBox == null) ? my : -1;
        renderCanvas(gui, mx, my);
        renderPanel(gui, uiMx, uiMy);
        renderBanner(gui);
        if (nameBox != null) {
            renderNamePromptBackdrop(gui);
        }
        super.extractRenderState(gui, mx, my, partialTick);
        palette.renderDragOverlay(gui, mx, my);
        if (dialog != null) {
            dialog.render(gui, font, width, height, mx, my);
        }
    }

    @Override
    public void removed() {
        if (texture != null && minecraft != null) {
            minecraft.getTextureManager().release(texId);
            texture = null;
        }
        controller.onFrozenScreenRemoved();
        super.removed();
    }

    @Override
    public void onClose() {
        requestExit();
    }

    // ---------------------------------------------------------------- ввод

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x();
        double my = event.y();
        int button = event.button();
        if (dialog != null) {
            if (button == InputConstants.MOUSE_BUTTON_LEFT) {
                dialog.mouseClicked(mx, my);
                closeDialogIfDone();
            }
            return true;
        }
        if (nameBox != null) {
            return super.mouseClicked(event, doubleClick);
        }
        if (button == InputConstants.MOUSE_BUTTON_MIDDLE) {
            if (drag == Drag.NONE && !panel.contains(mx, my)) {
                drag = Drag.PAN;
                lastX = mx;
                lastY = my;
            }
            return true;
        }
        if (button == InputConstants.MOUSE_BUTTON_RIGHT) {
            if (palette.mouseClicked(mx, my, 1, false) != PaletteWidget.ClickResult.NONE) {
                return true;
            }
            if (drag == Drag.STROKE || drag == Drag.LINE) {
                canvas.cancelActiveStroke();
                drag = Drag.NONE;
                return true;
            }
            if (insideCanvas(mx, my)) {
                pickColor(mx, my);
            }
            return true;
        }
        if (button != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }
        if (panel.contains(mx, my)) {
            handlePanelClick(mx, my);
            return true;
        }
        if (!area.contains(mx, my)) {
            return true;
        }
        if (event.hasAltDown() || tool == BrushTool.EYEDROPPER) {
            pickColor(mx, my);
            return true;
        }
        if (tool == BrushTool.FILL) {
            if (insideCanvas(mx, my) && canvas.floodFill(toCanvasX(mx), toCanvasY(my), palette.activeArgb()) == 0) {
                setBanner(GraffitiText.tr("graffiti.drawing.banner.fill_nothing"), 1600L);
            }
            return true;
        }
        canvas.beginStroke(tool == BrushTool.ERASER);
        drag = event.hasShiftDown() ? Drag.LINE : Drag.STROKE;
        lineOriginX = mx;
        lineOriginY = my;
        lastX = mx;
        lastY = my;
        strokeTo(mx, my, mx, my);
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (dialog != null || nameBox != null) {
            return true;
        }
        double mx = event.x();
        double my = event.y();
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE && drag == Drag.PAN) {
            offX += mx - lastX;
            offY += my - lastY;
            lastX = mx;
            lastY = my;
            return true;
        }
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }
        if (palette.mouseDragged(mx, my)) {
            return true;
        }
        switch (drag) {
            case SLIDER -> updateSize(mx);
            case STROKE -> {
                strokeTo(lastX, lastY, mx, my);
                lastX = mx;
                lastY = my;
            }
            case LINE -> {
                canvas.resetActiveStrokePreview();
                strokeTo(lineOriginX, lineOriginY, mx, my);
                lastX = mx;
                lastY = my;
            }
            default -> {
            }
        }
        return true;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && palette.mouseReleased(event.x(), event.y())) {
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE && drag == Drag.PAN) {
            drag = Drag.NONE;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && drag != Drag.NONE) {
            if (drag == Drag.STROKE) {
                strokeTo(lastX, lastY, event.x(), event.y());
                canvas.endStroke();
            } else if (drag == Drag.LINE) {
                canvas.resetActiveStrokePreview();
                strokeTo(lineOriginX, lineOriginY, event.x(), event.y());
                canvas.endStroke();
            }
            drag = Drag.NONE;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double scrollX, double scrollY) {
        if (dialog != null || nameBox != null || scrollY == 0.0) {
            return true;
        }
        if (minecraft != null && minecraft.hasControlDown()) {
            if (drag == Drag.NONE && !panel.contains(mx, my)) {
                zoomAt(mx, my, scrollY > 0 ? ZOOM_STEP : 1.0 / ZOOM_STEP);
            }
            return true;
        }
        if (minecraft != null && minecraft.hasShiftDown()) {
            if (scrollY > 0) {
                palette.lighter();
            } else {
                palette.darker();
            }
            return true;
        }
        brushSize = Math.max(1, Math.min(32, brushSize + (scrollY > 0 ? 1 : -1)));
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (dialog != null) {
            if (event.isEscape()) {
                dialog.cancel();
            } else if (event.isConfirmation() || event.key() == InputConstants.KEY_RETURN) {
                dialog.confirm();
            }
            closeDialogIfDone();
            return true;
        }
        if (nameBox != null) {
            if (event.isEscape()) {
                closeNamePrompt();
                return true;
            }
            if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
                submitName();
                return true;
            }
            return super.keyPressed(event);
        }
        if (event.isEscape()) {
            handleEscape();
            return true;
        }
        if (event.hasControlDownWithQuirk()) {
            if (event.key() == InputConstants.KEY_Z) {
                if (event.hasShiftDown()) {
                    canvas.redo();
                } else {
                    canvas.undo();
                }
                return true;
            }
            if (event.key() == InputConstants.KEY_Y) {
                canvas.redo();
                return true;
            }
        }
        if (event.isConfirmation() || event.key() == InputConstants.KEY_RETURN) {
            requestSave();
            return true;
        }
        if (event.key() == InputConstants.KEY_LBRACKET) {
            brushSize = Math.max(1, brushSize - 1);
            return true;
        }
        if (event.key() == InputConstants.KEY_RBRACKET) {
            brushSize = Math.min(32, brushSize + 1);
            return true;
        }
        if (event.isUp()) {
            palette.lighter();
            return true;
        }
        if (event.isDown()) {
            palette.darker();
            return true;
        }
        switch (event.key()) {
            case InputConstants.KEY_1 -> selectTool(BrushTool.ROUND_BRUSH);
            case InputConstants.KEY_2 -> selectTool(BrushTool.SQUARE_BRUSH);
            case InputConstants.KEY_3 -> selectTool(BrushTool.ERASER);
            case InputConstants.KEY_4, InputConstants.KEY_I -> selectTool(BrushTool.EYEDROPPER);
            case InputConstants.KEY_5, InputConstants.KEY_B -> selectTool(BrushTool.FILL);
            case InputConstants.KEY_0 -> resetView();
            default -> {
                return super.keyPressed(event);
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- действия

    private void handleEscape() {
        if (drag == Drag.STROKE || drag == Drag.LINE) {
            canvas.cancelActiveStroke();
            drag = Drag.NONE;
            return;
        }
        if (palette.isTracking()) {
            palette.cancelDrag();
            return;
        }
        if (drag != Drag.NONE) {
            drag = Drag.NONE;
            return;
        }
        requestExit();
    }

    private void requestExit() {
        boolean unsaved = canvas.hasPaintedPixels() && !Arrays.equals(canvas.exportPixelsCopy(), lastSavedPixels);
        dialog = new ConfirmDialog(
                GraffitiText.tr("graffiti.template.exit.title"),
                GraffitiText.tr(unsaved ? "graffiti.template.exit.message_unsaved" : "graffiti.template.exit.message"),
                GraffitiText.tr("graffiti.template.exit.confirm"),
                () -> controller.returnToFraming(minecraft, null));
    }

    private void requestSave() {
        if (!canvas.hasPaintedPixels()) {
            setBanner(GraffitiText.tr("graffiti.template.banner.empty"), 2000L);
            return;
        }
        openNamePrompt();
    }

    private void openNamePrompt() {
        if (nameBox != null) {
            removeWidget(nameBox);
        }
        nameBox = new EditBox(font, width / 2 - 100, height / 2 - 4, 200, 18, Component.translatable("graffiti.template.name.title"));
        nameBox.setMaxLength(TemplateStore.MAX_NAME_LENGTH);
        nameBox.setHint(Component.translatable("graffiti.template.name.hint"));
        addRenderableWidget(nameBox);
        setFocused(nameBox);
    }

    private void closeNamePrompt() {
        if (nameBox != null) {
            removeWidget(nameBox);
            nameBox = null;
        }
    }

    private void submitName() {
        String name = TemplateStore.sanitizeName(nameBox.getValue());
        if (name.isEmpty()) {
            setBanner(GraffitiText.tr("graffiti.template.banner.name_required"), 2000L);
            return;
        }
        closeNamePrompt();
        if (store.exists(name)) {
            dialog = new ConfirmDialog(
                    GraffitiText.tr("graffiti.template.overwrite.title"),
                    GraffitiText.tr("graffiti.template.overwrite.message", name),
                    GraffitiText.tr("graffiti.template.overwrite.confirm"),
                    () -> save(name));
            return;
        }
        save(name);
    }

    private void save(String name) {
        int[] pixels = canvas.exportPixelsCopy();
        GraffitiTemplate template = GraffitiTemplate.cropToContent(name, CANVAS_SIZE, CANVAS_SIZE, pixels);
        if (template == null) {
            setBanner(GraffitiText.tr("graffiti.template.banner.empty"), 2000L);
            return;
        }
        try {
            store.save(template);
            lastSavedPixels = pixels;
            setBanner(GraffitiText.tr("graffiti.template.banner.saved", name, template.width(), template.height()), 3000L);
        } catch (IOException | RuntimeException e) {
            setBanner(GraffitiText.tr("graffiti.template.banner.save_failed", e.getMessage()), 4000L);
        }
    }

    private void pickColor(double mx, double my) {
        if (!insideCanvas(mx, my)) {
            return;
        }
        int argb = canvas.getPixel(toCanvasX(mx), toCanvasY(my));
        if ((argb >>> 24) == 0) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.eyedropper_miss"), 1400L);
            return;
        }
        palette.pick(argb);
    }

    private void strokeTo(double sx0, double sy0, double sx1, double sy1) {
        canvas.strokeSegment(
                toCanvasExact(sx0, offX), toCanvasExact(sy0, offY),
                toCanvasExact(sx1, offX), toCanvasExact(sy1, offY),
                brushSize / 2.0f, shape, palette.activeArgb());
    }

    private void selectTool(BrushTool next) {
        tool = next;
        if (next == BrushTool.ROUND_BRUSH) {
            shape = GraffitiCanvas.BrushShape.ROUND;
        } else if (next == BrushTool.SQUARE_BRUSH) {
            shape = GraffitiCanvas.BrushShape.SQUARE;
        }
    }

    private void handlePanelClick(double mx, double my) {
        BrushTool[] tools = BrushTool.values();
        for (int i = 0; i < tools.length; i++) {
            if (toolRects[i].contains(mx, my)) {
                selectTool(tools[i]);
                return;
            }
        }
        if (sizeSlider.contains(mx, my)) {
            drag = Drag.SLIDER;
            updateSize(mx);
            return;
        }
        if (undoBtn.contains(mx, my)) {
            canvas.undo();
            return;
        }
        if (redoBtn.contains(mx, my)) {
            canvas.redo();
            return;
        }
        if (clearBtn.contains(mx, my)) {
            canvas.clear();
            return;
        }
        if (saveBtn.contains(mx, my)) {
            requestSave();
            return;
        }
        if (exitBtn.contains(mx, my)) {
            requestExit();
            return;
        }
        PaletteWidget.ClickResult click = palette.mouseClicked(mx, my, 0, minecraft != null && minecraft.hasShiftDown());
        if (click == PaletteWidget.ClickResult.COLOR_CHOSEN && (tool == BrushTool.ERASER || tool == BrushTool.EYEDROPPER)) {
            selectTool(shape == GraffitiCanvas.BrushShape.SQUARE ? BrushTool.SQUARE_BRUSH : BrushTool.ROUND_BRUSH);
        }
    }

    private void updateSize(double mx) {
        double t = Math.max(0.0, Math.min(1.0, (mx - sizeSlider.x()) / Math.max(1.0, sizeSlider.w())));
        brushSize = 1 + (int) Math.round(t * 31.0);
    }

    // ---------------------------------------------------------------- вид

    private void resetView() {
        double fit = Math.min(area.w(), area.h()) / (double) CANVAS_SIZE;
        scale = Math.max(0.25, fit);
        offX = area.x() + (area.w() - CANVAS_SIZE * scale) / 2.0;
        offY = area.y() + (area.h() - CANVAS_SIZE * scale) / 2.0;
    }

    private void zoomAt(double mx, double my, double factor) {
        double fit = Math.min(area.w(), area.h()) / (double) CANVAS_SIZE;
        double next = Math.max(Math.max(0.25, fit * 0.5), Math.min(MAX_SCALE, scale * factor));
        offX = mx - (mx - offX) * next / scale;
        offY = my - (my - offY) * next / scale;
        scale = next;
    }

    /** Экранный прямоугольник холста; мышь переводится в пиксели ровно через него же. */
    private int canvasX0() {
        return (int) Math.round(offX);
    }

    private int canvasY0() {
        return (int) Math.round(offY);
    }

    private int canvasPx() {
        return Math.max(1, (int) Math.round(CANVAS_SIZE * scale));
    }

    private double toCanvasExact(double screen, double off) {
        int origin = (int) Math.round(off);
        return (screen - origin) * CANVAS_SIZE / (double) canvasPx();
    }

    private int toCanvasX(double mx) {
        return (int) Math.floor(toCanvasExact(mx, offX));
    }

    private int toCanvasY(double my) {
        return (int) Math.floor(toCanvasExact(my, offY));
    }

    private boolean insideCanvas(double mx, double my) {
        if (!area.contains(mx, my)) {
            return false;
        }
        int cx = toCanvasX(mx);
        int cy = toCanvasY(my);
        return cx >= 0 && cx < CANVAS_SIZE && cy >= 0 && cy < CANVAS_SIZE;
    }

    // ---------------------------------------------------------------- отрисовка

    private void uploadCanvas() {
        if (texture == null) {
            return;
        }
        NativeImage img = texture.getPixels();
        for (int y = 0; y < CANVAS_SIZE; y++) {
            for (int x = 0; x < CANVAS_SIZE; x++) {
                img.setPixel(x, y, canvas.getPixel(x, y));
            }
        }
        texture.upload();
    }

    private void renderCanvas(GuiGraphicsExtractor gui, int mx, int my) {
        int x0 = canvasX0();
        int y0 = canvasY0();
        int size = canvasPx();
        gui.enableScissor(area.x(), area.y(), area.right(), area.bottom());
        gui.fill(x0, y0, x0 + size, y0 + size, 0xFF101114);
        gui.blit(texId, x0, y0, x0 + size, y0 + size, 0.0f, 1.0f, 0.0f, 1.0f);

        double px = size / (double) CANVAS_SIZE;
        if (px >= 6.0) {
            for (int i = 1; i < CANVAS_SIZE; i++) {
                if (i % BLOCK_PX == 0) {
                    continue;
                }
                int gx = x0 + (int) Math.round(i * px);
                int gy = y0 + (int) Math.round(i * px);
                if (gx >= area.x() && gx < area.right()) {
                    gui.fill(gx, Math.max(y0, area.y()), gx + 1, Math.min(y0 + size, area.bottom()), 0x22FFFFFF);
                }
                if (gy >= area.y() && gy < area.bottom()) {
                    gui.fill(Math.max(x0, area.x()), gy, Math.min(x0 + size, area.right()), gy + 1, 0x22FFFFFF);
                }
            }
        }
        for (int i = 0; i <= CANVAS_SIZE; i += BLOCK_PX) {
            int gx = x0 + (int) Math.round(i * px);
            int gy = y0 + (int) Math.round(i * px);
            gui.fill(gx, y0, gx + 1, y0 + size, 0x55FFFFFF);
            gui.fill(x0, gy, x0 + size, gy + 1, 0x55FFFFFF);
        }

        if (drag == Drag.LINE) {
            drawGuideLine(gui, lineOriginX, lineOriginY, lastX, lastY);
        }
        if (dialog == null && nameBox == null && drag != Drag.PAN && insideCanvas(mx, my)) {
            renderBrushCursor(gui, mx, my, px);
        }
        gui.disableScissor();
    }

    private void renderBrushCursor(GuiGraphicsExtractor gui, int mx, int my, double px) {
        if (!tool.usesRadius()) {
            gui.fill(mx - 5, my, mx - 1, my + 1, 0xFFF3F4F6);
            gui.fill(mx + 2, my, mx + 6, my + 1, 0xFFF3F4F6);
            gui.fill(mx, my - 5, mx + 1, my - 1, 0xFFF3F4F6);
            gui.fill(mx, my + 2, mx + 1, my + 6, 0xFFF3F4F6);
            return;
        }
        int r = Math.max(1, (int) Math.round(brushSize / 2.0 * px));
        int col = tool == BrushTool.ERASER ? 0xEEFFFFFF : palette.activeArgb();
        if (shape == GraffitiCanvas.BrushShape.SQUARE) {
            UiDraw.border(gui, mx - r - 1, my - r - 1, mx + r + 2, my + r + 2, 0xAA000000);
            UiDraw.border(gui, mx - r, my - r, mx + r + 1, my + r + 1, col);
        } else {
            int segments = Math.max(16, Math.min(64, r * 3));
            for (int i = 0; i < segments; i++) {
                double a = Math.PI * 2.0 * i / segments;
                int sx = mx + (int) Math.round(Math.cos(a) * r);
                int sy = my + (int) Math.round(Math.sin(a) * r);
                gui.fill(sx - 1, sy - 1, sx + 2, sy + 2, 0xAA000000);
                gui.fill(sx, sy, sx + 1, sy + 1, col);
            }
        }
    }

    private static void drawGuideLine(GuiGraphicsExtractor gui, double x0, double y0, double x1, double y1) {
        double dist = Math.hypot(x1 - x0, y1 - y0);
        int steps = Math.max(2, (int) Math.ceil(dist / 2.0));
        for (int i = 0; i <= steps; i++) {
            double t = i / (double) steps;
            int px = (int) Math.round(x0 + (x1 - x0) * t);
            int py = (int) Math.round(y0 + (y1 - y0) * t);
            gui.fill(px, py, px + 1, py + 1, (i & 1) == 0 ? 0xAAFFFFFF : 0x88000000);
        }
    }

    private void renderPanel(GuiGraphicsExtractor gui, int mx, int my) {
        gui.fill(panel.x(), panel.y(), panel.right(), panel.bottom(), 0xE6121316);
        UiDraw.border(gui, panel.x(), panel.y(), panel.right(), panel.bottom(), 0xFF2E3138);
        gui.centeredText(font, GraffitiText.tr("graffiti.template.editor.title"), panel.x() + PANEL_W / 2, panel.y() + 5, 0xFFF3F4F6);

        BrushTool[] tools = BrushTool.values();
        BrushTool hovered = null;
        for (int i = 0; i < tools.length; i++) {
            Rect r = toolRects[i];
            boolean selected = tool == tools[i];
            boolean hover = r.contains(mx, my);
            if (hover) {
                hovered = tools[i];
            }
            gui.fill(r.x(), r.y(), r.right(), r.bottom(), selected ? 0xFF33363E : (hover ? 0xFF24272D : 0xFF191B1F));
            UiDraw.border(gui, r.x(), r.y(), r.right(), r.bottom(), selected ? 0xFFF3F4F6 : (hover ? 0xFF6B707C : 0xFF2B2E35));
            UiIcons.drawIconCentered(gui, tools[i].iconTexture(), r.x(), r.y(), r.w(), r.h(), selected || hover ? 0xFFFFFFFF : 0xFFD4D7DD);
        }
        if (hovered != null) {
            gui.setTooltipForNextFrame(font, List.of(Component.translatable(hovered.translationKey())), Optional.empty(), mx, my);
        }

        gui.text(font, GraffitiText.tr("graffiti.template.size_label", brushSize), sizeSlider.x(), sizeSlider.y() - 10, 0xFFD1D5DB, false);
        gui.fill(sizeSlider.x(), sizeSlider.y(), sizeSlider.right(), sizeSlider.bottom(), 0xFF0B0C0E);
        int fillW = Math.max(2, Math.round((brushSize - 1) / 31.0f * sizeSlider.w()));
        gui.fill(sizeSlider.x(), sizeSlider.y(), sizeSlider.x() + fillW, sizeSlider.bottom(), 0xFFD4D7DD);
        UiDraw.border(gui, sizeSlider.x(), sizeSlider.y(), sizeSlider.right(), sizeSlider.bottom(), 0xFF34373E);

        UiIcons.renderActionButton(gui, font, undoBtn, UiIcons.ACTION_UNDO, null,
                Component.translatable("graffiti.drawing.tooltip.undo"), mx, my, canvas.canUndo(), 0xFF1E2025, 0xFF454952);
        UiIcons.renderActionButton(gui, font, redoBtn, UiIcons.ACTION_REDO, null,
                Component.translatable("graffiti.drawing.tooltip.redo"), mx, my, canvas.canRedo(), 0xFF1E2025, 0xFF454952);
        UiIcons.renderActionButton(gui, font, clearBtn, UiIcons.ACTION_DELETE, null,
                Component.translatable("graffiti.drawing.tooltip.clear"), mx, my, canvas.hasPaintedPixels(), 0xFF3B191E, 0xFFB91C1C);

        gui.fill(panel.x() + 7, dividerY, panel.right() - 7, dividerY + 1, 0xFF282B31);
        palette.render(gui, font, mx, my);
        gui.fill(panel.x() + 7, bottomDividerY, panel.right() - 7, bottomDividerY + 1, 0xFF282B31);

        UiIcons.renderActionButton(gui, font, saveBtn, UiIcons.ACTION_CONFIRM, GraffitiText.tr("graffiti.template.btn.save"),
                Component.translatable("graffiti.template.tooltip.save"), mx, my, canvas.hasPaintedPixels(), 0xFF15803D, 0xFF22C55E);
        UiIcons.renderActionButton(gui, font, exitBtn, UiIcons.ACTION_EXIT, GraffitiText.tr("graffiti.template.btn.exit"),
                Component.translatable("graffiti.template.tooltip.exit"), mx, my, true, 0xFF38191D, 0xFF991B1B);

        String hint = GraffitiText.tr("graffiti.template.hint");
        gui.text(font, hint, Math.max(area.x() + 4, area.right() - font.width(hint) - 4), area.bottom() - 11, 0xFF6B7280, false);
    }

    private void renderNamePromptBackdrop(GuiGraphicsExtractor gui) {
        gui.fill(0, 0, width, height, 0x88000000);
        int bx = width / 2 - 110;
        int by = height / 2 - 24;
        gui.fill(bx, by, bx + 220, by + 52, 0xF2121316);
        UiDraw.border(gui, bx, by, bx + 220, by + 52, 0xFF22C55E);
        gui.centeredText(font, GraffitiText.tr("graffiti.template.name.title"), width / 2, by + 6, 0xFFE5E7EB);
        gui.centeredText(font, GraffitiText.tr("graffiti.template.name.keys"), width / 2, by + 40, 0xFF6B7280);
    }

    private void renderBanner(GuiGraphicsExtractor gui) {
        if (bannerText == null || System.currentTimeMillis() > bannerUntilMs) {
            return;
        }
        int bw = font.width(bannerText);
        int bx = area.x() + Math.max(4, (area.w() - bw) / 2);
        gui.fill(bx - 6, area.y() + 4, bx + bw + 6, area.y() + 18, 0xDC121316);
        UiDraw.border(gui, bx - 6, area.y() + 4, bx + bw + 6, area.y() + 18, 0xFFF59E0B);
        gui.text(font, bannerText, bx, area.y() + 7, 0xFFFDE68A, true);
    }

    private void layout() {
        int panelH = 278;
        int px = 6;
        int py = Math.max(4, (height - panelH) / 2);
        panel = new Rect(px, py, PANEL_W, panelH);
        int areaX = panel.right() + 8;
        area = new Rect(areaX, 4, Math.max(40, width - areaX - 4), Math.max(40, height - 8));

        int innerX = px + 8;
        int innerW = PANEL_W - 16;
        int y = py + 17;
        int toolSize = 21;
        int gap = 3;
        BrushTool[] tools = BrushTool.values();
        int startX = px + (PANEL_W - (tools.length * toolSize + (tools.length - 1) * gap)) / 2;
        for (int i = 0; i < tools.length; i++) {
            toolRects[i] = new Rect(startX + i * (toolSize + gap), y, toolSize, 21);
        }
        y += 21 + 13;
        sizeSlider = new Rect(innerX, y, innerW, 8);
        y += 12;
        int histW = (innerW - 6) / 3;
        undoBtn = new Rect(innerX, y, histW, 20);
        redoBtn = new Rect(innerX + histW + 3, y, histW, 20);
        clearBtn = new Rect(innerX + (histW + 3) * 2, y, innerW - (histW + 3) * 2, 20);
        y += 24;
        dividerY = y;
        y += 4;
        y = palette.layout(innerX, innerW, px + PANEL_W / 2, y);
        bottomDividerY = y + 4;
        y += 8;
        saveBtn = new Rect(innerX, y, innerW, 20);
        exitBtn = new Rect(innerX, y + 23, innerW, 20);
    }

    private void setBanner(String text, long ms) {
        bannerText = text;
        bannerUntilMs = System.currentTimeMillis() + ms;
    }

    private void closeDialogIfDone() {
        if (dialog != null && dialog.isDone()) {
            dialog = null;
        }
    }
}
