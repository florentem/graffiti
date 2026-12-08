package dev.graffiti.selection;

import com.mojang.blaze3d.platform.InputConstants;
import dev.graffiti.camera.CameraFreezeController;
import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.i18n.GraffitiText;
import dev.graffiti.raycast.ModelRaycaster;
import dev.graffiti.ui.UiIcons;
import dev.graffiti.world.WorldContextManager;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Optional;

/**
 * Экран кадрирования зоны граффити поверх замороженной 3D-перспективы (Этап 3).
 *
 * Игроку показывается чистый живой 3D-мир без технических плоскостей блоков и сеток:
 * достаточно выделить рамкой нужное место и нажать «Рисовать» (или Enter / двойной клик)
 * для плавного оптического зума окна на весь экран.
 */
public final class SelectionScreen extends Screen {
    private enum DragAction {
        NONE,
        NEW_BOX,
        MOVE,
        RESIZE_LEFT,
        RESIZE_RIGHT,
        RESIZE_TOP,
        RESIZE_BOTTOM,
        RESIZE_TOP_LEFT,
        RESIZE_TOP_RIGHT,
        RESIZE_BOTTOM_LEFT,
        RESIZE_BOTTOM_RIGHT
    }

    private static final int CORNER_HANDLE_RADIUS_PX = 8;
    private static final int EDGE_HANDLE_RADIUS_PX = 5;
    private static final int AVAILABILITY_SAMPLE_GRID = 22;
    private static final int BOTTOM_BTN_H = 22;

    private final GraffitiConfig config;
    private final WorldContextManager worldContextManager;
    private final SelectionController controller;

    private boolean squareLocked;
    private boolean hasWindow = false;
    private double winX1;
    private double winY1;
    private double winX2;
    private double winY2;

    private DragAction activeDrag = DragAction.NONE;
    private double dragStartX;
    private double dragStartY;
    private double dragOrigX1;
    private double dragOrigY1;
    private double dragOrigX2;
    private double dragOrigY2;

    private FrozenCameraSnapshot.NormalizedWindow normWindow;
    private ModelRaycaster.WindowCoverageSummary lastCoverage;
    private String temporaryBanner;
    private long bannerExpiresAtMs;

    private Button drawButton;
    private Button cancelButton;
    private Button templateButton;
    private int drawBtnBaseW = 138;
    private int templateBtnBaseW = 118;
    private int cancelBtnBaseW = 108;

    public SelectionScreen(
            GraffitiConfig config,
            WorldContextManager worldContextManager,
            SelectionController controller,
            FrozenCameraSnapshot.NormalizedWindow initialWindow) {
        super(Component.translatable("graffiti.selection.title"));
        this.config = config;
        this.worldContextManager = worldContextManager;
        this.controller = controller;
        this.squareLocked = config.isSelectionSquareByDefault();
        this.normWindow = initialWindow;
    }

    @Override
    protected void init() {
        super.init();

        if (normWindow != null && width > 0 && height > 0) {
            winX1 = normWindow.left() * width;
            winY1 = normWindow.top() * height;
            winX2 = normWindow.right() * width;
            winY2 = normWindow.bottom() * height;
            hasWindow = isWindowAtLeastMinSize();
            if (hasWindow && lastCoverage == null) {
                refreshAvailabilityCheck();
            }
        }

        int barY = Math.max(8, height - BOTTOM_BTN_H - 8);
        Component drawLabel = Component.translatable("graffiti.selection.btn.draw");
        Component templateLabel = Component.translatable("graffiti.selection.btn.templates");
        Component cancelLabel = Component.translatable("graffiti.selection.btn.cancel");

        drawBtnBaseW = Math.max(134, UiIcons.ICON_SIZE + 4 + font.width(drawLabel) + 18);
        templateBtnBaseW = Math.max(114, UiIcons.ICON_SIZE + 4 + font.width(templateLabel) + 18);
        cancelBtnBaseW = Math.max(106, UiIcons.ICON_SIZE + 4 + font.width(cancelLabel) + 18);

        drawButton = addRenderableWidget(new IconTextButton(
                0, barY, drawBtnBaseW, BOTTOM_BTN_H,
                UiIcons.TOOL_ROUND_BRUSH,
                drawLabel,
                btn -> enterDrawingStudio()));
        drawButton.setTooltip(Tooltip.create(Component.translatable("graffiti.selection.tooltip.draw")));

        templateButton = addRenderableWidget(new IconTextButton(
                0, barY, templateBtnBaseW, BOTTOM_BTN_H,
                UiIcons.TAB_TEMPLATES,
                templateLabel,
                btn -> controller.openTemplateEditor(minecraft)));
        templateButton.setTooltip(Tooltip.create(Component.translatable("graffiti.selection.tooltip.templates")));

        cancelButton = addRenderableWidget(new IconTextButton(
                0, barY, cancelBtnBaseW, BOTTOM_BTN_H,
                UiIcons.ACTION_EXIT,
                cancelLabel,
                btn -> controller.closeAndUnfreeze(minecraft)));
        cancelButton.setTooltip(Tooltip.create(Component.translatable("graffiti.selection.tooltip.cancel")));

        layoutButtons();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        // Живая 3D-сцена остаётся полностью чёткой внутри выбранного окошка.
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        renderFramingOverlay(gui);
        renderHeaderAndStatus(gui);
        super.extractRenderState(gui, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }

        double mx = event.x();
        double my = event.y();

        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            if (hasWindow) {
                clearWindow();
                return true;
            }
            return false;
        }

        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }

        if (doubleClick && isValidWindow() && isInsideWindow(mx, my)) {
            enterDrawingStudio();
            return true;
        }

        DragAction detected = hasWindow ? detectDragAction(mx, my) : DragAction.NEW_BOX;
        activeDrag = detected;
        dragStartX = clampX(mx);
        dragStartY = clampY(my);
        dragOrigX1 = winX1;
        dragOrigY1 = winY1;
        dragOrigX2 = winX2;
        dragOrigY2 = winY2;

        if (detected == DragAction.NEW_BOX) {
            hasWindow = true;
            winX1 = dragStartX;
            winY1 = dragStartY;
            winX2 = dragStartX;
            winY2 = dragStartY;
            normWindow = null;
            lastCoverage = null;
        }
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (activeDrag != DragAction.NONE && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            applyDrag(clampX(event.x()), clampY(event.y()), isSquareEffective(event.hasShiftDown()));
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (activeDrag != DragAction.NONE && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            applyDrag(clampX(event.x()), clampY(event.y()), isSquareEffective(event.hasShiftDown()));
            activeDrag = DragAction.NONE;
            if (!isWindowAtLeastMinSize()) {
                clearWindow();
                setTemporaryBanner(GraffitiText.tr("graffiti.selection.banner.too_small", config.getMinWindowSizePx()));
            } else {
                refreshAvailabilityCheck();
            }
            layoutButtons();
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (controller.getSelectKeyMapping().matches(event) || event.isEscape()) {
            controller.closeAndUnfreeze(minecraft);
            return true;
        }

        if (event.key() == InputConstants.KEY_BACKSPACE && hasWindow) {
            clearWindow();
            return true;
        }

        if (event.isConfirmation() || event.key() == InputConstants.KEY_RETURN) {
            // Без рамки Enter ведёт в редактор шаблонов; с рамкой — рисовать на стене.
            if (isValidWindow()) {
                enterDrawingStudio();
            } else if (!hasWindow) {
                controller.openTemplateEditor(minecraft);
            }
            return true;
        }

        // T открывает редактор всегда — даже если прошлая рамка восстановилась автоматически.
        if (event.key() == InputConstants.KEY_T) {
            controller.openTemplateEditor(minecraft);
            return true;
        }

        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        controller.closeAndUnfreeze(minecraft);
    }

    @Override
    public void removed() {
        controller.onFrozenScreenRemoved();
        super.removed();
    }

    private void renderFramingOverlay(GuiGraphicsExtractor gui) {
        if (!hasWindow || width <= 0 || height <= 0) {
            gui.fill(0, 0, width, height, 0x380B0C0E);
            return;
        }

        int x1 = (int) Math.round(winX1);
        int y1 = (int) Math.round(winY1);
        int x2 = (int) Math.round(winX2);
        int y2 = (int) Math.round(winY2);

        int dim = 0x980A0B0D;
        if (y1 > 0) {
            gui.fill(0, 0, width, y1, dim);
        }
        if (y2 < height) {
            gui.fill(0, y2, width, height, dim);
        }
        if (x1 > 0 && y2 > y1) {
            gui.fill(0, y1, x1, y2, dim);
        }
        if (x2 < width && y2 > y1) {
            gui.fill(x2, y1, width, y2, dim);
        }

        boolean validSize = isWindowAtLeastMinSize();
        boolean noBlocksInRange = lastCoverage != null && lastCoverage.hitRays() == 0;
        int borderColor;
        if (!validSize) {
            borderColor = 0xFFEF4444;
        } else if (noBlocksInRange) {
            borderColor = 0xFFF59E0B;
        } else {
            borderColor = 0xFFE5E7EB;
        }

        drawBorder(gui, x1, y1, x2, y2, 2, borderColor);
        drawCornerHandles(gui, x1, y1, x2, y2, borderColor);

        int pw = Math.max(0, x2 - x1);
        int ph = Math.max(0, y2 - y1);
        String sizeBadge = pw + "×" + ph + " px" + (Math.abs(pw - ph) <= 1 ? " (1:1)" : "");
        int lx = Math.max(6, Math.min(width - font.width(sizeBadge) - 10, x1));
        int ly = y1 >= 18 ? y1 - 14 : Math.min(height - 44, y2 + 6);
        gui.fill(lx - 4, ly - 2, lx + font.width(sizeBadge) + 4, ly + 11, 0xCC111214);
        gui.text(font, sizeBadge, lx, ly, 0xFFE5E7EB, true);
    }

    private void renderHeaderAndStatus(GuiGraphicsExtractor gui) {
        String title = GraffitiText.tr("graffiti.selection.header.title");
        int tw = font.width(title);
        int hx = Math.max(8, (width - tw) / 2);
        gui.fill(hx - 6, 6, hx + tw + 6, 19, 0xCC111214);
        gui.text(font, title, hx, 8, 0xFFF3F4F6, true);

        boolean emptySky = lastCoverage != null && lastCoverage.hitRays() == 0;
        String subLine;
        if (!hasWindow) {
            subLine = GraffitiText.tr("graffiti.selection.hint.empty", controller.getSelectKeyDisplayName());
        } else if (emptySky) {
            subLine = GraffitiText.tr("graffiti.selection.hint.no_surfaces", config.getMaxRaycastDistance());
        } else {
            subLine = GraffitiText.tr("graffiti.selection.hint.ready");
        }

        // На узком экране длинная подсказка обрезается, а не уезжает за край.
        if (font.width(subLine) > width - 16) {
            while (subLine.length() > 1 && font.width(subLine + "…") > width - 16) {
                subLine = subLine.substring(0, subLine.length() - 1);
            }
            subLine = subLine + "…";
        }
        int sw = font.width(subLine);
        int sx = Math.max(8, (width - sw) / 2);
        gui.fill(sx - 6, 21, sx + sw + 6, 33, 0xB8111214);
        gui.text(font, subLine, sx, 23, emptySky ? 0xFFFCD34D : 0xFFC8CCD4, true);

        int bannerY = 36;
        Optional<String> syncWarning = controller.getSyncUnavailableWarning();
        if (syncWarning.isPresent()) {
            String warn = GraffitiText.tr("graffiti.selection.warn.preview_only", syncWarning.get());
            int ww = font.width(warn);
            int wx = Math.max(8, (width - ww) / 2);
            gui.fill(wx - 6, bannerY, wx + ww + 6, bannerY + 12, 0xB83B2305);
            gui.text(font, warn, wx, bannerY + 2, 0xFFFDE68A, true);
            bannerY += 15;
        }

        if (temporaryBanner != null && System.currentTimeMillis() < bannerExpiresAtMs) {
            int bw = font.width(temporaryBanner);
            int bx = Math.max(8, (width - bw) / 2);
            gui.fill(bx - 6, bannerY, bx + bw + 6, bannerY + 12, 0xCC450A0A);
            gui.text(font, temporaryBanner, bx, bannerY + 2, 0xFFFCA5A5, true);
        }
    }

    private void enterDrawingStudio() {
        if (!isValidWindow()) {
            setTemporaryBanner(GraffitiText.tr("graffiti.selection.banner.select_min", config.getMinWindowSizePx()));
            return;
        }
        refreshAvailabilityCheck();
        if (normWindow == null) {
            return;
        }
        FrozenCameraSnapshot snapshot = CameraFreezeController.getSnapshot();
        if (snapshot == null) {
            return;
        }
        if (lastCoverage != null && lastCoverage.hitRays() == 0) {
            // Допускаем вход даже к очень тонкому объекту (например, одинокому столбику забора),
            // но предупреждаем игрока.
            setTemporaryBanner(GraffitiText.tr("graffiti.selection.banner.no_center_surfaces"));
        }
        ModelRaycaster.WindowCoverageSummary cleanSummary = lastCoverage != null
                ? lastCoverage
                : new ModelRaycaster.WindowCoverageSummary(0, 0, 0, 0, List.of());
        ScreenSelection selection = new ScreenSelection(snapshot, normWindow, cleanSummary, width, height);
        controller.enterDrawingEditor(minecraft, selection);
    }

    private void clearWindow() {
        hasWindow = false;
        normWindow = null;
        lastCoverage = null;
        layoutButtons();
    }

    private void refreshAvailabilityCheck() {
        FrozenCameraSnapshot snapshot = CameraFreezeController.getSnapshot();
        if (snapshot == null || minecraft == null || minecraft.level == null || !isWindowAtLeastMinSize()) {
            normWindow = null;
            lastCoverage = null;
            return;
        }
        normWindow = new FrozenCameraSnapshot.NormalizedWindow(
                Math.max(0.0, winX1 / width),
                Math.max(0.0, winY1 / height),
                Math.min(1.0, winX2 / width),
                Math.min(1.0, winY2 / height));
        lastCoverage = ModelRaycaster.sampleWindowCoverage(
                minecraft,
                minecraft.level,
                snapshot,
                normWindow,
                AVAILABILITY_SAMPLE_GRID,
                config.getMaxRaycastDistance(),
                0);
    }

    private void layoutButtons() {
        boolean validWin = isValidWindow();
        drawButton.active = validWin;

        int barY = Math.max(8, height - BOTTOM_BTN_H - 8);
        int gap = 8;
        int availW = Math.max(90, width - 12);
        int desiredTotal = drawBtnBaseW + templateBtnBaseW + cancelBtnBaseW + gap * 2;
        int dw = drawBtnBaseW;
        int tw = templateBtnBaseW;
        int cw = cancelBtnBaseW;
        if (desiredTotal > availW) {
            int availBtns = Math.max(72, availW - gap * 2);
            int baseSum = drawBtnBaseW + templateBtnBaseW + cancelBtnBaseW;
            dw = Math.max(24, (int) Math.floor(drawBtnBaseW * (double) availBtns / baseSum));
            tw = Math.max(24, (int) Math.floor(templateBtnBaseW * (double) availBtns / baseSum));
            cw = Math.max(24, availBtns - dw - tw);
        }
        int totalW = dw + tw + cw + gap * 2;
        int x = Math.max(6, (width - totalW) / 2);
        drawButton.setWidth(dw);
        templateButton.setWidth(tw);
        cancelButton.setWidth(cw);
        drawButton.setPosition(x, barY);
        templateButton.setPosition(x + dw + gap, barY);
        cancelButton.setPosition(x + dw + tw + gap * 2, barY);
    }

    private boolean isSquareEffective(boolean shiftHeld) {
        return squareLocked ^ shiftHeld;
    }

    private boolean isValidWindow() {
        return hasWindow && isWindowAtLeastMinSize() && width > 0 && height > 0;
    }

    private boolean isWindowAtLeastMinSize() {
        int minPx = config.getMinWindowSizePx();
        return hasWindow && (winX2 - winX1) >= minPx && (winY2 - winY1) >= minPx;
    }

    private boolean isInsideWindow(double mx, double my) {
        return mx >= winX1 && mx <= winX2 && my >= winY1 && my <= winY2;
    }

    private DragAction detectDragAction(double mx, double my) {
        boolean nearL = Math.abs(mx - winX1) <= CORNER_HANDLE_RADIUS_PX && my >= winY1 - CORNER_HANDLE_RADIUS_PX && my <= winY2 + CORNER_HANDLE_RADIUS_PX;
        boolean nearR = Math.abs(mx - winX2) <= CORNER_HANDLE_RADIUS_PX && my >= winY1 - CORNER_HANDLE_RADIUS_PX && my <= winY2 + CORNER_HANDLE_RADIUS_PX;
        boolean nearT = Math.abs(my - winY1) <= CORNER_HANDLE_RADIUS_PX && mx >= winX1 - CORNER_HANDLE_RADIUS_PX && mx <= winX2 + CORNER_HANDLE_RADIUS_PX;
        boolean nearB = Math.abs(my - winY2) <= CORNER_HANDLE_RADIUS_PX && mx >= winX1 - CORNER_HANDLE_RADIUS_PX && mx <= winX2 + CORNER_HANDLE_RADIUS_PX;

        if (nearL && nearT) return DragAction.RESIZE_TOP_LEFT;
        if (nearR && nearT) return DragAction.RESIZE_TOP_RIGHT;
        if (nearL && nearB) return DragAction.RESIZE_BOTTOM_LEFT;
        if (nearR && nearB) return DragAction.RESIZE_BOTTOM_RIGHT;

        boolean edgeL = Math.abs(mx - winX1) <= EDGE_HANDLE_RADIUS_PX && my >= winY1 && my <= winY2;
        boolean edgeR = Math.abs(mx - winX2) <= EDGE_HANDLE_RADIUS_PX && my >= winY1 && my <= winY2;
        boolean edgeT = Math.abs(my - winY1) <= EDGE_HANDLE_RADIUS_PX && mx >= winX1 && mx <= winX2;
        boolean edgeB = Math.abs(my - winY2) <= EDGE_HANDLE_RADIUS_PX && mx >= winX1 && mx <= winX2;

        if (edgeL) return DragAction.RESIZE_LEFT;
        if (edgeR) return DragAction.RESIZE_RIGHT;
        if (edgeT) return DragAction.RESIZE_TOP;
        if (edgeB) return DragAction.RESIZE_BOTTOM;

        if (isInsideWindow(mx, my)) {
            return DragAction.MOVE;
        }
        return DragAction.NEW_BOX;
    }

    private void applyDrag(double mx, double my, boolean forceSquare) {
        switch (activeDrag) {
            case NEW_BOX -> applyAnchoredBox(dragStartX, dragStartY, mx, my, forceSquare);
            case RESIZE_TOP_LEFT -> applyAnchoredBox(dragOrigX2, dragOrigY2, mx, my, forceSquare);
            case RESIZE_TOP_RIGHT -> applyAnchoredBox(dragOrigX1, dragOrigY2, mx, my, forceSquare);
            case RESIZE_BOTTOM_LEFT -> applyAnchoredBox(dragOrigX2, dragOrigY1, mx, my, forceSquare);
            case RESIZE_BOTTOM_RIGHT -> applyAnchoredBox(dragOrigX1, dragOrigY1, mx, my, forceSquare);
            case RESIZE_LEFT -> {
                winX1 = Math.min(mx, dragOrigX2 - 4);
                winX2 = dragOrigX2;
                winY1 = dragOrigY1;
                winY2 = dragOrigY2;
                if (forceSquare) enforceSquareFromWidthCentered(true);
            }
            case RESIZE_RIGHT -> {
                winX1 = dragOrigX1;
                winX2 = Math.max(mx, dragOrigX1 + 4);
                winY1 = dragOrigY1;
                winY2 = dragOrigY2;
                if (forceSquare) enforceSquareFromWidthCentered(false);
            }
            case RESIZE_TOP -> {
                winX1 = dragOrigX1;
                winX2 = dragOrigX2;
                winY1 = Math.min(my, dragOrigY2 - 4);
                winY2 = dragOrigY2;
                if (forceSquare) enforceSquareFromHeightCentered(true);
            }
            case RESIZE_BOTTOM -> {
                winX1 = dragOrigX1;
                winX2 = dragOrigX2;
                winY1 = dragOrigY1;
                winY2 = Math.max(my, dragOrigY1 + 4);
                if (forceSquare) enforceSquareFromHeightCentered(false);
            }
            case MOVE -> {
                double w = dragOrigX2 - dragOrigX1;
                double h = dragOrigY2 - dragOrigY1;
                double nx1 = Math.max(0.0, Math.min(width - w, dragOrigX1 + (mx - dragStartX)));
                double ny1 = Math.max(0.0, Math.min(height - h, dragOrigY1 + (my - dragStartY)));
                winX1 = nx1;
                winY1 = ny1;
                winX2 = nx1 + w;
                winY2 = ny1 + h;
            }
            case NONE -> {
            }
        }
    }

    private void applyAnchoredBox(double anchorX, double anchorY, double curX, double curY, boolean forceSquare) {
        double dx = curX - anchorX;
        double dy = curY - anchorY;
        if (forceSquare) {
            double side = Math.max(Math.abs(dx), Math.abs(dy));
            double maxRight = dx >= 0 ? width - anchorX : anchorX;
            double maxVert = dy >= 0 ? height - anchorY : anchorY;
            side = Math.min(side, Math.min(maxRight, maxVert));
            double sx = dx >= 0 ? anchorX + side : anchorX - side;
            double sy = dy >= 0 ? anchorY + side : anchorY - side;
            winX1 = Math.min(anchorX, sx);
            winX2 = Math.max(anchorX, sx);
            winY1 = Math.min(anchorY, sy);
            winY2 = Math.max(anchorY, sy);
            return;
        }
        winX1 = Math.min(anchorX, curX);
        winX2 = Math.max(anchorX, curX);
        winY1 = Math.min(anchorY, curY);
        winY2 = Math.max(anchorY, curY);
    }

    private void enforceSquareFromWidthCentered(boolean keepRight) {
        double maxSide = Math.min(keepRight ? winX2 : width - winX1, height);
        double side = Math.max(4.0, Math.min(winX2 - winX1, maxSide));
        double cy = 0.5 * (winY1 + winY2);
        double ny1 = Math.max(0.0, Math.min(height - side, cy - 0.5 * side));
        winY1 = ny1;
        winY2 = ny1 + side;
        if (keepRight) {
            winX1 = Math.max(0.0, winX2 - side);
        } else {
            winX2 = Math.min(width, winX1 + side);
        }
    }

    private void enforceSquareFromHeightCentered(boolean keepBottom) {
        double maxSide = Math.min(keepBottom ? winY2 : height - winY1, width);
        double side = Math.max(4.0, Math.min(winY2 - winY1, maxSide));
        double cx = 0.5 * (winX1 + winX2);
        double nx1 = Math.max(0.0, Math.min(width - side, cx - 0.5 * side));
        winX1 = nx1;
        winX2 = nx1 + side;
        if (keepBottom) {
            winY1 = Math.max(0.0, winY2 - side);
        } else {
            winY2 = Math.min(height, winY1 + side);
        }
    }

    private double clampX(double x) {
        return Math.max(0.0, Math.min(width, x));
    }

    private double clampY(double y) {
        return Math.max(0.0, Math.min(height, y));
    }

    private void setTemporaryBanner(String msg) {
        this.temporaryBanner = msg;
        this.bannerExpiresAtMs = System.currentTimeMillis() + 3500L;
    }

    private static void drawBorder(GuiGraphicsExtractor gui, int x1, int y1, int x2, int y2, int t, int color) {
        gui.fill(x1, y1, x2, y1 + t, color);
        gui.fill(x1, y2 - t, x2, y2, color);
        gui.fill(x1, y1, x1 + t, y2, color);
        gui.fill(x2 - t, y1, x2, y2, color);
    }

    private static void drawCornerHandles(GuiGraphicsExtractor gui, int x1, int y1, int x2, int y2, int color) {
        int r = 3;
        gui.fill(x1 - r, y1 - r, x1 + r + 1, y1 + r + 1, color);
        gui.fill(x2 - r, y1 - r, x2 + r + 1, y1 + r + 1, color);
        gui.fill(x1 - r, y2 - r, x1 + r + 1, y2 + r + 1, color);
        gui.fill(x2 - r, y2 - r, x2 + r + 1, y2 + r + 1, color);
    }

    private final class IconTextButton extends Button {
        private final Identifier icon;

        IconTextButton(int x, int y, int w, int h, Identifier icon, Component label, OnPress onPress) {
            super(x, y, w, h, label, onPress, DEFAULT_NARRATION);
            this.icon = icon;
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
            extractDefaultSprite(gui);
            Font f = SelectionScreen.this.font;
            int col = active ? 0xFFFFFFFF : 0xFFA0A0A0;
            UiIcons.drawIconAndText(gui, f, icon, getMessage().getString(), getX(), getY(), getWidth(), getHeight(), col, col, true);
        }
    }
}
