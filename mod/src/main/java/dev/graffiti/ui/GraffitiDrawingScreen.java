package dev.graffiti.ui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.graffiti.camera.CameraFreezeController;
import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.canvas.BrushTool;
import dev.graffiti.canvas.CanvasDraft;
import dev.graffiti.canvas.ColorUtils;
import dev.graffiti.canvas.GraffitiCanvas;
import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.i18n.GraffitiText;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.projection.SurfaceProjectionCanvas;
import dev.graffiti.projection.ZoneDrawingMatcher;
import dev.graffiti.raycast.ModelRaycaster;
import dev.graffiti.render.GraffitiWorldStore;
import dev.graffiti.selection.ScreenSelection;
import dev.graffiti.selection.SelectionController;
import dev.graffiti.template.GraffitiTemplate;
import dev.graffiti.template.TemplateStore;
import dev.graffiti.world.WorldContextManager;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.sdl.SDLMouse;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Экран живого 3D-рисования граффити поверх оптически зазумленной перспективы (Этапы 4-5).
 *
 * Компактная монохромная боковая панель объединяет иконки инструментов (с подсказкой при наведении),
 * компактную палитру мапартов выживания (61×3), а также вкладку «Слои» для просмотра и удаления
 * своих (и всех — для администраторов) рисунков, и свободно перетаскивается по экрану.
 */
public final class GraffitiDrawingScreen extends Screen {
    private enum UiDragTarget {
        NONE,
        CANVAS_STROKE,
        CANVAS_LINE,
        SLIDER_SIZE,
        PANEL_MOVE,
        VIEW_PAN,
        PLACEMENT
    }

    private enum PanelTab {
        BRUSHES,
        LAYERS,
        TEMPLATES
    }

    // Шире палитры (117), чтобы в 2 колонки помещались «Рамка» / «Выход» с иконками 16×16.
    private static final int SIDE_PANEL_W = 152;
    private static final int SWATCH_COLS = 9;
    private static final int SWATCH_ROWS = 7;
    private static final int LAYER_ROW_H = 17;
    private static final int VISIBLE_LAYER_ROWS = 6;

    private final GraffitiConfig config;
    private final SelectionController controller;
    private final GraffitiWorldStore worldStore;
    private final ScreenSelection selection;
    private final SurfaceProjectionCanvas surfaceCanvas;

    private BrushTool activeTool = BrushTool.ROUND_BRUSH;
    private GraffitiCanvas.BrushShape activeShape = GraffitiCanvas.BrushShape.ROUND;
    private float brushRadiusGuiPx = 7.0f;
    private boolean panelsVisible = true;
    private PanelTab activeTab = PanelTab.BRUSHES;

    private UiDragTarget dragTarget = UiDragTarget.NONE;
    private double lineOriginX;
    private double lineOriginY;
    private double lastMouseX;
    private double lastMouseY;

    private int cachedHoverMouseX = -1;
    private int cachedHoverMouseY = -1;
    private boolean cachedHoverHitModel = false;

    private long reframeConfirmDeadlineMs = 0L;
    private String bannerText;
    private long bannerExpiresAtMs = 0L;

    // Кэш и состояние вкладки «Слои».
    private long lastZoneRefreshVersion = -1L;
    private long lastZoneRefreshAtMs = 0L;
    private boolean lastZoneOnlineSync = false;
    private boolean lastZoneOnlineSynced = false;
    private boolean lastZoneIsAdmin = false;
    private List<ZoneDrawingMatcher.ZoneDrawingInfo> zoneDrawingsDesc = List.of();
    private int layerScrollOffset = 0;
    private GraffitiWorldStore.PreviewTarget selectedPreviewTarget = null;
    private GraffitiWorldStore.PreviewTarget pendingDeleteTarget = null;
    private long pendingDeleteDeadlineMs = 0L;

    // Состояние перетаскивания панели инструментов.
    private boolean hasCustomPanelPos = false;
    private int customPanelX = 0;
    private int customPanelY = 0;
    private double customPanelXRatio = -1.0;
    private double customPanelYRatio = -1.0;
    private double panelDragOffsetX = 0.0;
    private double panelDragOffsetY = 0.0;
    private long lastDragHandleClickMs = 0L;
    private boolean submittedOrSaved = false;

    /** Максимальное приближение относительно исходного вида рамки. */
    private static final double MAX_VIEW_ZOOM = 24.0;
    private static final double VIEW_ZOOM_STEP = 1.25;

    // Пользовательский зум/панорама: окно исходного экрана, развёрнутое на весь экран.
    private FrozenCameraSnapshot.NormalizedWindow viewWindow;

    private int zoomX1;
    private int zoomY1;
    private int zoomX2;
    private int zoomY2;

    private Rect sidePanelRect = new Rect(0, 0, 0, 0);
    private Rect dragHandleRect = new Rect(0, 0, 0, 0);
    private Rect tabBrushesRect = new Rect(0, 0, 0, 0);
    private Rect tabLayersRect = new Rect(0, 0, 0, 0);
    private Rect tabTemplatesRect = Rect.EMPTY;

    // Вкладка «Шаблоны» и режим вставки шаблона с 4 углами.
    private static final int TEMPLATE_ROW_H = 13;
    private static final int VISIBLE_TEMPLATE_ROWS = 9;
    private static final double CORNER_GRAB_PX = 7.0;
    private final TemplateStore templateStore = TemplateStore.createDefault();
    private List<String> templateNames = List.of();
    private int templateScroll = 0;
    private String selectedTemplateName;
    private GraffitiTemplate placingTemplate;
    /** Углы вставки (0,0), (1,0), (1,1), (0,1) шаблона в координатах исходного кадра — привязка к стене. */
    private final double[] quadX = new double[4];
    private final double[] quadY = new double[4];
    private boolean placementDirty = false;
    /** 0..3 — тянем угол, 4 — двигаем весь шаблон. */
    private int placementHandle = -1;
    private double placementLastX;
    private double placementLastY;
    private Rect templateListRect = Rect.EMPTY;
    private Rect templatePlaceBtn = Rect.EMPTY;
    private Rect templateDeleteBtn = Rect.EMPTY;
    private Rect templateApplyBtn = Rect.EMPTY;
    private Rect templateCancelBtn = Rect.EMPTY;
    private int templateHintY;

    private final Rect[] toolRects = new Rect[BrushTool.values().length];
    private Rect sizeSliderRect = new Rect(0, 0, 0, 0);
    private Rect undoBtnRect = new Rect(0, 0, 0, 0);
    private Rect redoBtnRect = new Rect(0, 0, 0, 0);
    private Rect clearBtnRect = new Rect(0, 0, 0, 0);

    private int dividerY;
    private final PaletteWidget palette;
    /** Открытое модальное подтверждение (выход и т.п.) или null. */
    private ConfirmDialog dialog;

    private Rect newLayerBtnRect = new Rect(0, 0, 0, 0);
    private Rect layerListRect = new Rect(0, 0, 0, 0);
    private Rect layerInfoRect = new Rect(0, 0, 0, 0);
    private Rect deleteLayerBtnRect = new Rect(0, 0, 0, 0);
    private Rect editLayerBtnRect = Rect.EMPTY;

    // Редактирование своего существующего рисунка (вместо нового слоя).
    private GraffitiWorldStore.PreviewTarget editingTarget;
    private long editingSeq;
    private int layerHeaderY;

    private Rect confirmBtnRect = new Rect(0, 0, 0, 0);
    private Rect reframeBtnRect = new Rect(0, 0, 0, 0);
    private Rect cancelBtnRect = new Rect(0, 0, 0, 0);
    private Rect panelsToggleRect = new Rect(0, 0, 0, 0);
    private boolean systemCursorHidden = false;

    private boolean layoutInitialized = false;
    private int lastLayoutWidth = -1;
    private int lastLayoutHeight = -1;
    private boolean lastLayoutPanelsVisible = false;
    private boolean lastLayoutCanLayers = false;
    private int lastLayoutZoneCount = -1;
    private boolean lastLayoutPanelMove = false;
    private boolean lastLayoutHasCustomPos = false;
    private int lastLayoutCustomX = 0;
    private int lastLayoutCustomY = 0;
    private long lastLayoutCustomXRatioBits = 0L;
    private long lastLayoutCustomYRatioBits = 0L;
    private FrozenCameraSnapshot.NormalizedWindow lastLayoutViewWindow = null;

    public GraffitiDrawingScreen(
            GraffitiConfig config,
            SelectionController controller,
            GraffitiWorldStore worldStore,
            ScreenSelection selection) {
        super(Component.translatable("graffiti.drawing.title"));
        this.config = config;
        this.controller = controller;
        this.worldStore = worldStore;
        this.selection = selection;
        this.surfaceCanvas = new SurfaceProjectionCanvas(
                config.getTexelResolution(),
                config.getMaxRaycastDistance());
        this.viewWindow = selection.window();
        this.palette = new PaletteWidget(config);
    }

    @Override
    protected void init() {
        super.init();
        if (config.hasCustomPanelPosition()) {
            hasCustomPanelPos = true;
            customPanelXRatio = config.getPanelPosX();
            customPanelYRatio = config.getPanelPosY();
        }
        updateSystemCursorVisibility(false);
        CameraFreezeController.setZoomWindow(viewWindow);
        worldStore.setActiveLiveCanvas(surfaceCanvas);
        worldStore.setPreviewTarget(selectedPreviewTarget);
        refreshZoneState();
        recomputeLayout();
        if (bannerText == null) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.view_hint"), 4000L);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        // Живая 3D-сцена и 3D-мазки поверх моделей блоков отображаются без размытия.
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        refreshZoneState();
        recomputeLayout();
        boolean movingPanel = dragTarget == UiDragTarget.PANEL_MOVE || dragTarget == UiDragTarget.VIEW_PAN;
        boolean overPanel = panelsVisible && (sidePanelRect.contains(mouseX, mouseY) || panelsToggleRect.contains(mouseX, mouseY));
        boolean drawingActive = dragTarget == UiDragTarget.CANVAS_STROKE || dragTarget == UiDragTarget.CANVAS_LINE;
        updateSystemCursorVisibility(dialog == null && placingTemplate == null && !movingPanel
                && (drawingActive || (isInsideZoom(mouseX, mouseY) && !overPanel)));

        if (placingTemplate != null && placementDirty) {
            placementDirty = false;
            refreshPlacementPreview();
        }
        renderZoomMatte(gui);
        renderPlacementOverlay(gui, mouseX, mouseY);
        int uiMx = dialog == null ? mouseX : -1;
        int uiMy = dialog == null ? mouseY : -1;
        if (panelsVisible) {
            renderUnifiedSidePanel(gui, uiMx, uiMy);
        }
        renderPanelsToggleButton(gui, uiMx, uiMy);
        renderTopBanner(gui);
        renderBrushCursor(gui, mouseX, mouseY);

        super.extractRenderState(gui, mouseX, mouseY, partialTick);
        palette.renderDragOverlay(gui, mouseX, mouseY);
        if (dialog != null) {
            dialog.render(gui, font, width, height, mouseX, mouseY);
        }
    }

    public List<GraffitiLayerData> consumeUnsavedLayersForDisconnect() {
        WorldContextManager.PendingExitSave save = consumeUnsavedSaveForDisconnect();
        return save == null ? List.of() : save.layers();
    }

    public WorldContextManager.PendingExitSave consumeUnsavedSaveForDisconnect() {
        if (submittedOrSaved || !surfaceCanvas.hasPaintedPixels()) {
            return null;
        }
        if (editingTarget != null && (!surfaceCanvas.canUndo() || editingTarget.local())) {
            return null;
        }
        submittedOrSaved = true;
        if (editingTarget != null) {
            return new WorldContextManager.PendingExitSave(editingTarget.drawingId(), surfaceCanvas.exportForEdit());
        }
        return new WorldContextManager.PendingExitSave(0L, surfaceCanvas.exportPaintedLayers());
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        refreshZoneState();
        recomputeLayout();
        double mx = event.x();
        double my = event.y();

        if (dialog != null) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                dialog.mouseClicked(mx, my);
                closeDialogIfDone();
            }
            return true;
        }

        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            if (panelsVisible && activeTab == PanelTab.BRUSHES
                    && palette.mouseClicked(mx, my, 1, false) != PaletteWidget.ClickResult.NONE) {
                return true;
            }
            if (dragTarget == UiDragTarget.CANVAS_STROKE || dragTarget == UiDragTarget.CANVAS_LINE) {
                surfaceCanvas.cancelActiveStroke();
                dragTarget = UiDragTarget.NONE;
                return true;
            }
            if (isInsideZoom(mx, my)) {
                pickEyedropperColor(mx, my);
                return true;
            }
            return false;
        }

        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE) {
            if (dragTarget == UiDragTarget.NONE && !isOverPanel(mx, my)) {
                dragTarget = UiDragTarget.VIEW_PAN;
                lastMouseX = mx;
                lastMouseY = my;
            }
            return true;
        }

        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }

        if (panelsToggleRect.contains(mx, my)) {
            panelsVisible = !panelsVisible;
            return true;
        }

        if (panelsVisible && handlePanelMouseClick(mx, my)) {
            return true;
        }

        if (placingTemplate != null) {
            beginPlacementDrag(mx, my, event.hasShiftDown());
            return true;
        }

        if (!isInsideZoom(mx, my)) {
            return false;
        }

        if (event.hasAltDown() || activeTool == BrushTool.EYEDROPPER) {
            pickEyedropperColor(mx, my);
            return true;
        }

        if (isReadOnlyPreview()) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.readonly"), 2200L);
            return true;
        }

        if (activeTool == BrushTool.FILL) {
            applyFill(mx, my);
            return true;
        }

        boolean eraser = activeTool == BrushTool.ERASER;
        surfaceCanvas.beginStroke(eraser);
        dragTarget = event.hasShiftDown() ? UiDragTarget.CANVAS_LINE : UiDragTarget.CANVAS_STROKE;
        lineOriginX = mx;
        lineOriginY = my;
        lastMouseX = mx;
        lastMouseY = my;

        if (minecraft != null && minecraft.level != null) {
            surfaceCanvas.applyScreenBrushStroke(
                    minecraft,
                    minecraft.level,
                    selection.cameraSnapshot(),
                    view(),
                    selection.window(),
                    mx, my, mx, my,
                    width, height,
                    brushRadiusGuiPx,
                    activeShape,
                    currentActiveArgb());
        }
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (dialog != null) {
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE && dragTarget == UiDragTarget.VIEW_PAN) {
            if (width > 0 && height > 0) {
                setView(FrozenCameraSnapshot.panView(viewWindow,
                        (event.x() - lastMouseX) / width, (event.y() - lastMouseY) / height, selection.window()));
            }
            lastMouseX = event.x();
            lastMouseY = event.y();
            return true;
        }
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return super.mouseDragged(event, dx, dy);
        }
        double mx = event.x();
        double my = event.y();
        if (palette.mouseDragged(mx, my)) {
            return true;
        }
        if (dragTarget == UiDragTarget.PLACEMENT) {
            dragPlacement(mx, my, hasShiftDownPublic());
            return true;
        }

        if (dragTarget == UiDragTarget.PANEL_MOVE) {
            hasCustomPanelPos = true;
            customPanelX = clampPanelX((int) Math.round(mx - panelDragOffsetX));
            customPanelY = clampPanelY((int) Math.round(my - panelDragOffsetY), sidePanelRect.h());
            recomputeLayout();
            return true;
        }
        if (dragTarget == UiDragTarget.SLIDER_SIZE) {
            updateSizeFromMouse(mx);
            return true;
        }
        if (isReadOnlyPreview()) {
            return false;
        }
        if (dragTarget == UiDragTarget.CANVAS_LINE) {
            double cx = clampToZoomX(mx);
            double cy = clampToZoomY(my);
            if (Math.abs(cx - lastMouseX) >= 0.25 || Math.abs(cy - lastMouseY) >= 0.25) {
                if (minecraft != null && minecraft.level != null) {
                    surfaceCanvas.resetActiveStrokePreview();
                    surfaceCanvas.applyScreenBrushStroke(
                            minecraft,
                            minecraft.level,
                            selection.cameraSnapshot(),
                            view(),
                            selection.window(),
                            lineOriginX, lineOriginY, cx, cy,
                            width, height,
                            brushRadiusGuiPx,
                            activeShape,
                            currentActiveArgb());
                }
                lastMouseX = cx;
                lastMouseY = cy;
            }
            return true;
        }
        if (dragTarget == UiDragTarget.CANVAS_STROKE) {
            double cx = clampToZoomX(mx);
            double cy = clampToZoomY(my);
            if (minecraft != null && minecraft.level != null) {
                surfaceCanvas.applyScreenBrushStroke(
                        minecraft,
                        minecraft.level,
                        selection.cameraSnapshot(),
                        view(),
                        selection.window(),
                        lastMouseX, lastMouseY, cx, cy,
                        width, height,
                        brushRadiusGuiPx,
                        activeShape,
                        currentActiveArgb());
            }
            lastMouseX = cx;
            lastMouseY = cy;
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && palette.mouseReleased(event.x(), event.y())) {
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE && dragTarget == UiDragTarget.VIEW_PAN) {
            dragTarget = UiDragTarget.NONE;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && dragTarget == UiDragTarget.PLACEMENT) {
            dragTarget = UiDragTarget.NONE;
            placementHandle = -1;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && dragTarget != UiDragTarget.NONE) {
            if (dragTarget == UiDragTarget.PANEL_MOVE) {
                hasCustomPanelPos = true;
                customPanelX = clampPanelX((int) Math.round(event.x() - panelDragOffsetX));
                customPanelY = clampPanelY((int) Math.round(event.y() - panelDragOffsetY), sidePanelRect.h());
                recomputeLayout();
                config.updatePanelPosition(customPanelXRatio, customPanelYRatio);
                dragTarget = UiDragTarget.NONE;
                return true;
            }
            if (!isReadOnlyPreview()) {
                if (dragTarget == UiDragTarget.CANVAS_LINE && minecraft != null && minecraft.level != null) {
                    double cx = clampToZoomX(event.x());
                    double cy = clampToZoomY(event.y());
                    if (Math.abs(cx - lastMouseX) >= 0.25 || Math.abs(cy - lastMouseY) >= 0.25) {
                        surfaceCanvas.resetActiveStrokePreview();
                        surfaceCanvas.applyScreenBrushStroke(
                                minecraft,
                                minecraft.level,
                                selection.cameraSnapshot(),
                                view(),
                                selection.window(),
                                lineOriginX, lineOriginY, cx, cy,
                                width, height,
                                brushRadiusGuiPx,
                                activeShape,
                                currentActiveArgb());
                    }
                    surfaceCanvas.endStroke();
                } else if (dragTarget == UiDragTarget.CANVAS_STROKE) {
                    // Последнее событие перетаскивания могло не дойти до точки отпускания — дорисовываем хвост.
                    double cx = clampToZoomX(event.x());
                    double cy = clampToZoomY(event.y());
                    if (minecraft != null && minecraft.level != null
                            && (Math.abs(cx - lastMouseX) >= 0.25 || Math.abs(cy - lastMouseY) >= 0.25)) {
                        surfaceCanvas.applyScreenBrushStroke(
                                minecraft,
                                minecraft.level,
                                selection.cameraSnapshot(),
                                view(),
                                selection.window(),
                                lastMouseX, lastMouseY, cx, cy,
                                width, height,
                                brushRadiusGuiPx,
                                activeShape,
                                currentActiveArgb());
                    }
                    surfaceCanvas.endStroke();
                }
            }
            dragTarget = UiDragTarget.NONE;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (dialog != null) {
            return true;
        }
        if (scrollY == 0.0) {
            return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
        }
        if (panelsVisible && activeTab == PanelTab.TEMPLATES && templateListRect.contains(mouseX, mouseY)) {
            int maxOffset = Math.max(0, templateNames.size() - VISIBLE_TEMPLATE_ROWS);
            templateScroll = Math.max(0, Math.min(maxOffset, templateScroll + (scrollY > 0 ? -1 : 1)));
            return true;
        }
        if (panelsVisible
                && activeTab == PanelTab.LAYERS
                && controller.canManageLayers()
                && layerListRect.contains(mouseX, mouseY)) {
            int maxOffset = Math.max(0, zoneDrawingsDesc.size() - VISIBLE_LAYER_ROWS);
            int delta = scrollY > 0 ? -1 : 1;
            layerScrollOffset = Math.max(0, Math.min(maxOffset, layerScrollOffset + delta));
            return true;
        }
        // Зум не меняется посреди мазка: экранные координаты штриха привязаны к текущему виду.
        if (minecraft != null && minecraft.hasControlDown() && !isOverPanel(mouseX, mouseY) && width > 0 && height > 0) {
            if (dragTarget != UiDragTarget.NONE) {
                return true;
            }
            double base = selection.window().zoomNormScale();
            setView(FrozenCameraSnapshot.zoomView(viewWindow,
                    scrollY > 0 ? 1.0 / VIEW_ZOOM_STEP : VIEW_ZOOM_STEP,
                    mouseX / width, mouseY / height,
                    base / MAX_VIEW_ZOOM, base, selection.window()));
            return true;
        }
        if (placingTemplate != null && !isOverPanel(mouseX, mouseY)) {
            scalePlacement(scrollY > 0 ? 1.08 : 1.0 / 1.08);
            return true;
        }
        if (hasShiftDownPublic()) {
            if (scrollY > 0) {
                palette.lighter();
            } else {
                palette.darker();
            }
            return true;
        }
        float step = scrollY > 0 ? (brushRadiusGuiPx < 6.0f ? 1.0f : 2.0f) : (brushRadiusGuiPx <= 6.0f ? -1.0f : -2.0f);
        brushRadiusGuiPx = Math.max(1.0f, Math.min(32.0f, brushRadiusGuiPx + step));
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
        if (event.isEscape() || controller.getSelectKeyMapping().matches(event)) {
            handleEscape();
            return true;
        }

        if (event.key() == InputConstants.KEY_TAB) {
            panelsVisible = !panelsVisible;
            return true;
        }

        if (event.hasControlDownWithQuirk()) {
            if (event.key() == InputConstants.KEY_Z) {
                if (isReadOnlyPreview()) {
                    return true;
                }
                if (event.hasShiftDown()) {
                    surfaceCanvas.redo();
                } else {
                    surfaceCanvas.undo();
                }
                return true;
            }
            if (event.key() == InputConstants.KEY_Y) {
                if (!isReadOnlyPreview()) {
                    surfaceCanvas.redo();
                }
                return true;
            }
        }

        if (event.key() == InputConstants.KEY_BACKSPACE) {
            handleReframeRequest();
            return true;
        }

        if (event.isConfirmation() || event.key() == InputConstants.KEY_RETURN) {
            if (placingTemplate != null) {
                applyPlacement();
            } else {
                handleConfirmAction();
            }
            return true;
        }

        if (event.key() == InputConstants.KEY_LBRACKET) {
            brushRadiusGuiPx = Math.max(1.0f, brushRadiusGuiPx - 1.5f);
            return true;
        }
        if (event.key() == InputConstants.KEY_RBRACKET) {
            brushRadiusGuiPx = Math.min(32.0f, brushRadiusGuiPx + 1.5f);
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
            case InputConstants.KEY_0 -> setView(selection.window());
            default -> {
                return super.keyPressed(event);
            }
        }
        return true;
    }

    @Override
    public void onClose() {
        updateSystemCursorVisibility(false);
        worldStore.setPreviewTarget(null);
        controller.closeAndUnfreeze(minecraft);
    }

    @Override
    public void removed() {
        if (editingTarget != null && !submittedOrSaved) {
            // Вышли без сохранения правки — прежняя версия рисунка снова видна.
            worldStore.setHiddenTarget(null);
        }
        updateSystemCursorVisibility(false);
        worldStore.setPreviewTarget(null);
        worldStore.clearActiveLiveCanvasIfSame(surfaceCanvas);
        controller.onFrozenScreenRemoved();
        super.removed();
    }

    private void refreshZoneState() {
        boolean canManage = controller.canManageLayers();
        if (!canManage) {
            if (activeTab == PanelTab.LAYERS) {
                activeTab = PanelTab.BRUSHES;
            }
            if (selectedPreviewTarget != null) {
                boolean wasAdmin = lastZoneIsAdmin;
                selectedPreviewTarget = null;
                pendingDeleteTarget = null;
                worldStore.setPreviewTarget(null);
                dragTarget = UiDragTarget.NONE;
                if (wasAdmin) {
                    setBanner(GraffitiText.tr("graffiti.drawing.banner.admin_revoked"), 2500L);
                }
            }
            zoneDrawingsDesc = List.of();
            lastZoneRefreshVersion = -1L;
            lastZoneIsAdmin = false;
            lastZoneOnlineSynced = false;
            return;
        }

        if (pendingDeleteTarget != null && System.currentTimeMillis() > pendingDeleteDeadlineMs) {
            pendingDeleteTarget = null;
        }

        long version = worldStore.getStoreVersion();
        boolean onlineSync = controller.isOnlineSync();
        boolean onlineSynced = controller.isOnlineSynced();
        boolean isAdmin = controller.isOnlineAdmin();
        if (lastZoneRefreshVersion == version
                && lastZoneOnlineSync == onlineSync
                && lastZoneOnlineSynced == onlineSynced
                && lastZoneIsAdmin == isAdmin) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        boolean immediateZoneRefresh = activeTab == PanelTab.LAYERS
                || selectedPreviewTarget != null
                || lastZoneRefreshVersion < 0L;
        if (!immediateZoneRefresh && (nowMs - lastZoneRefreshAtMs) < 200L) {
            return;
        }
        lastZoneRefreshAtMs = nowMs;
        boolean adminJustRevoked = lastZoneIsAdmin && !isAdmin;
        lastZoneRefreshVersion = version;
        lastZoneOnlineSync = onlineSync;
        lastZoneOnlineSynced = onlineSynced;
        lastZoneIsAdmin = isAdmin;

        List<GraffitiWorldStore.DrawingSummary> candidates = collectZoneCandidates(worldStore, onlineSynced);

        List<ZoneDrawingMatcher.ZoneDrawingInfo> matchedAsc = ZoneDrawingMatcher.findIntersectingDrawings(
                minecraft,
                minecraft != null ? minecraft.level : null,
                selection,
                config.getMaxRaycastDistance(),
                candidates);

        // В списке слоёв верхний по стеку отображается первым (сразу под «Новым слоем»).
        List<ZoneDrawingMatcher.ZoneDrawingInfo> desc = new ArrayList<>(matchedAsc.size());
        for (int i = matchedAsc.size() - 1; i >= 0; i--) {
            desc.add(matchedAsc.get(i));
        }
        zoneDrawingsDesc = List.copyOf(desc);

        int maxOffset = Math.max(0, zoneDrawingsDesc.size() - VISIBLE_LAYER_ROWS);
        layerScrollOffset = Math.max(0, Math.min(maxOffset, layerScrollOffset));

        if (selectedPreviewTarget != null && findSelectedDrawing() == null) {
            boolean wasDeleting = Objects.equals(pendingDeleteTarget, selectedPreviewTarget);
            selectedPreviewTarget = null;
            pendingDeleteTarget = null;
            worldStore.setPreviewTarget(null);
            dragTarget = UiDragTarget.NONE;
            if (wasDeleting) {
                setBanner(GraffitiText.tr("graffiti.drawing.banner.deleted"), 1800L);
            }
        }
        if (adminJustRevoked) {
            ZoneDrawingMatcher.ZoneDrawingInfo sel = findSelectedDrawing();
            if (pendingDeleteTarget != null && !canDeleteDrawing(sel)) {
                pendingDeleteTarget = null;
            }
            if (activeTab == PanelTab.LAYERS || (sel != null && !isOwnDrawing(sel))) {
                setBanner(GraffitiText.tr("graffiti.drawing.banner.admin_revoked"), 2500L);
            }
        }
    }

    static List<GraffitiWorldStore.DrawingSummary> collectZoneCandidates(GraffitiWorldStore store, boolean onlineSynced) {
        return onlineSynced
                ? store.getDrawingSummaries(true, false)
                : store.getDrawingSummaries(false, true);
    }

    static boolean canDeleteLayer(boolean local, boolean onlineAdmin, boolean ownDrawing) {
        return local || onlineAdmin || ownDrawing;
    }

    private boolean isReadOnlyPreview() {
        return selectedPreviewTarget != null;
    }

    private ZoneDrawingMatcher.ZoneDrawingInfo findSelectedDrawing() {
        if (selectedPreviewTarget == null) {
            return null;
        }
        for (ZoneDrawingMatcher.ZoneDrawingInfo info : zoneDrawingsDesc) {
            if (info.previewTarget().equals(selectedPreviewTarget)) {
                return info;
            }
        }
        return null;
    }

    private void selectNewLayer() {
        if (dragTarget == UiDragTarget.CANVAS_STROKE || dragTarget == UiDragTarget.CANVAS_LINE) {
            surfaceCanvas.cancelActiveStroke();
            dragTarget = UiDragTarget.NONE;
        }
        selectedPreviewTarget = null;
        pendingDeleteTarget = null;
        worldStore.setPreviewTarget(null);
    }

    private void selectExistingLayer(ZoneDrawingMatcher.ZoneDrawingInfo info) {
        if (dragTarget == UiDragTarget.CANVAS_STROKE || dragTarget == UiDragTarget.CANVAS_LINE) {
            surfaceCanvas.cancelActiveStroke();
            dragTarget = UiDragTarget.NONE;
        }
        selectedPreviewTarget = info.previewTarget();
        pendingDeleteTarget = null;
        worldStore.setPreviewTarget(selectedPreviewTarget);
    }

    private void handleDeleteSelectedLayer() {
        ZoneDrawingMatcher.ZoneDrawingInfo selected = findSelectedDrawing();
        if (selected == null) {
            return;
        }
        if (!canDeleteDrawing(selected)) {
            setBanner(GraffitiText.tr("graffiti.drawing.layers.delete_own_only"), 2400L);
            return;
        }
        if (Objects.equals(pendingDeleteTarget, selected.previewTarget())) {
            return;
        }
        if (selected.local()) {
            boolean removed = controller.deleteDrawing(true, selected.drawingId());
            if (removed) {
                selectNewLayer();
                lastZoneRefreshVersion = -1L;
                refreshZoneState();
                setBanner(GraffitiText.tr("graffiti.drawing.banner.local_deleted"), 1800L);
            }
            return;
        }

        pendingDeleteTarget = selected.previewTarget();
        pendingDeleteDeadlineMs = System.currentTimeMillis() + 4000L;
        if (!controller.deleteDrawing(false, selected.drawingId())) {
            pendingDeleteTarget = null;
            setBanner(GraffitiText.tr("graffiti.drawing.banner.delete_send_failed"), 2200L);
        }
    }

    private boolean canDeleteDrawing(ZoneDrawingMatcher.ZoneDrawingInfo info) {
        return info != null && canDeleteLayer(info.local(), controller.isOnlineAdmin(), isOwnDrawing(info));
    }

    private boolean isOwnDrawing(ZoneDrawingMatcher.ZoneDrawingInfo info) {
        // Админ тоже правит только свои рисунки: чужие ему доступны лишь для удаления.
        return worldStore.isDrawingOwnedBy(info.previewTarget(),
                controller.getAuthenticatedPlayerUuid(), controller.getAuthenticatedPlayerName());
    }

    private void startEditing(ZoneDrawingMatcher.ZoneDrawingInfo info) {
        if (!isOwnDrawing(info)) {
            setBanner(GraffitiText.tr("graffiti.drawing.layers.edit_own_only"), 2400L);
            return;
        }
        if (surfaceCanvas.hasPaintedPixels()) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.edit_draft_exists"), 2600L);
            return;
        }
        List<GraffitiLayerData> layers = worldStore.getDrawingLayers(info.previewTarget());
        if (layers.isEmpty() || minecraft == null || minecraft.level == null) {
            return;
        }
        if (placingTemplate != null) {
            cancelPlacement();
        }
        selectedPreviewTarget = null;
        pendingDeleteTarget = null;
        worldStore.setPreviewTarget(null);
        surfaceCanvas.loadForEditing(minecraft, minecraft.level, layers);
        worldStore.setHiddenTarget(info.previewTarget());
        editingTarget = info.previewTarget();
        editingSeq = info.seq();
        activeTab = PanelTab.BRUSHES;
        setBanner(GraffitiText.tr("graffiti.drawing.banner.edit_started"), 2600L);
    }

    private void requestCancelEditing() {
        dialog = new ConfirmDialog(
                GraffitiText.tr("graffiti.dialog.cancel_edit.title"),
                GraffitiText.tr("graffiti.dialog.cancel_edit.message"),
                GraffitiText.tr("graffiti.dialog.cancel_edit.confirm"),
                this::stopEditing);
    }

    private void stopEditing() {
        surfaceCanvas.resetAll();
        worldStore.setHiddenTarget(null);
        editingTarget = null;
    }

    private void submitEditing() {
        GraffitiWorldStore.PreviewTarget target = editingTarget;
        List<GraffitiLayerData> layers = surfaceCanvas.exportForEdit();
        if (layers.isEmpty()) {
            // Стёрто целиком — пустой рисунок не сохраняем, а предлагаем удалить.
            dialog = new ConfirmDialog(
                    GraffitiText.tr("graffiti.dialog.erased.title"),
                    GraffitiText.tr("graffiti.dialog.erased.message"),
                    GraffitiText.tr("graffiti.drawing.btn.delete"),
                    () -> {
                        submittedOrSaved = true;
                        if (!controller.deleteDrawing(target.local(), target.drawingId())) {
                            worldStore.setHiddenTarget(null);
                        }
                        controller.closeAndUnfreeze(minecraft);
                    });
            return;
        }
        submittedOrSaved = true;
        if (!controller.submitEdit(minecraft, target, layers)) {
            submittedOrSaved = false;
            setBanner(GraffitiText.tr("graffiti.drawing.banner.edit_send_failed"), 2600L);
            return;
        }
        controller.closeAndUnfreeze(minecraft);
    }

    private void selectTool(BrushTool tool) {
        this.activeTool = tool;
        if (tool == BrushTool.ROUND_BRUSH) {
            this.activeShape = GraffitiCanvas.BrushShape.ROUND;
        } else if (tool == BrushTool.SQUARE_BRUSH) {
            this.activeShape = GraffitiCanvas.BrushShape.SQUARE;
        }
    }

    private void pickEyedropperColor(double mx, double my) {
        if (!isInsideZoom(mx, my) || minecraft == null || minecraft.level == null || width <= 0 || height <= 0) {
            return;
        }
        double normX = Math.max(0.0, Math.min(1.0, mx / width));
        double normY = Math.max(0.0, Math.min(1.0, my / height));
        Vec3 dir = selection.cameraSnapshot().screenRay(normX, normY, view());

        // Сначала граффити (сохранённые, серверные и живой черновик — что сейчас видно), затем текстура блока.
        // Оба источника без мирового освещения: цвет слоя из палитры, текстура — из спрайта.
        ModelRaycaster.TexelHit hit = ModelRaycaster.raycastVisibleTexel(
                minecraft, minecraft.level, selection.cameraSnapshot().position(), dir, config.getMaxRaycastDistance());
        if (hit == null) {
            return;
        }
        long blockHash = SurfaceProjectionCanvas.computeBlockStateHash(minecraft.level.getBlockState(hit.pos()));
        Integer painted = worldStore.sampleTopVisibleColor(hit.pos(), hit.surfaceId(), hit.quadU(), hit.quadV(), blockHash);
        if (painted != null) {
            applyPickedColor(painted);
            return;
        }

        Integer worldRgb = ModelRaycaster.sampleHitTexelArgb(minecraft, minecraft.level, hit);
        if (worldRgb != null) {
            applyPickedColor(worldRgb);
            return;
        }
        setBanner(GraffitiText.tr("graffiti.drawing.banner.eyedropper_miss"), 1600L);
    }

    // ---------------------------------------------------------------- шаблоны

    private void refreshTemplateList() {
        templateNames = templateStore.list();
        if (selectedTemplateName != null && !templateNames.contains(selectedTemplateName)) {
            selectedTemplateName = null;
        }
        templateScroll = Math.max(0, Math.min(Math.max(0, templateNames.size() - VISIBLE_TEMPLATE_ROWS), templateScroll));
    }

    private void renderTemplatesTab(GuiGraphicsExtractor gui, int mx, int my) {
        Rect list = templateListRect;
        gui.fill(list.x(), list.y(), list.right(), list.bottom(), 0xFF0D0E11);
        if (templateNames.isEmpty()) {
            gui.centeredText(font, GraffitiText.tr("graffiti.drawing.templates.empty_top"), list.x() + list.w() / 2, list.y() + list.h() / 2 - 9, 0xFF6B7280);
            gui.centeredText(font, GraffitiText.tr("graffiti.drawing.templates.empty_bottom"), list.x() + list.w() / 2, list.y() + list.h() / 2 + 2, 0xFF6B7280);
        } else {
            for (int v = 0; v < VISIBLE_TEMPLATE_ROWS; v++) {
                int idx = templateScroll + v;
                if (idx >= templateNames.size()) {
                    break;
                }
                String name = templateNames.get(idx);
                Rect row = new Rect(list.x(), list.y() + v * TEMPLATE_ROW_H, list.w(), TEMPLATE_ROW_H);
                boolean selected = name.equals(selectedTemplateName);
                boolean hovered = row.contains(mx, my);
                gui.fill(row.x() + 1, row.y() + 1, row.right() - 1, row.bottom(),
                        selected ? 0xFF2E323B : (hovered ? 0xFF1F2229 : ((v & 1) == 0 ? 0xFF131519 : 0xFF101215)));
                gui.text(font, UiDraw.ellipsize(font, name, row.w() - 8), row.x() + 4, row.y() + 3, selected ? 0xFFFFFFFF : 0xFFD1D5DB, false);
            }
        }
        UiDraw.border(gui, list.x(), list.y(), list.right(), list.bottom(), 0xFF282B31);

        if (placingTemplate != null) {
            UiIcons.renderActionButton(gui, font, templateApplyBtn, UiIcons.ACTION_CONFIRM, null,
                    Component.translatable("graffiti.drawing.tooltip.template_apply"), mx, my, true, 0xFF15803D, 0xFF22C55E);
            UiIcons.renderActionButton(gui, font, templateCancelBtn, UiIcons.ACTION_EXIT, null,
                    Component.translatable("graffiti.drawing.tooltip.template_cancel"), mx, my, true, 0xFF38191D, 0xFF991B1B);
            gui.text(font, GraffitiText.tr("graffiti.drawing.templates.hint1"), templateListRect.x(), templateHintY, 0xFF9CA3AF, false);
            gui.text(font, GraffitiText.tr("graffiti.drawing.templates.hint2"), templateListRect.x(), templateHintY + 10, 0xFF9CA3AF, false);
        } else {
            boolean hasSel = selectedTemplateName != null;
            boolean canPlace = hasSel && !isReadOnlyPreview();
            UiIcons.renderActionButton(gui, font, templatePlaceBtn, UiIcons.TEMPLATE_PLACE, null,
                    Component.translatable(canPlace ? "graffiti.drawing.tooltip.template_place" : "graffiti.drawing.tooltip.template_place_disabled"),
                    mx, my, canPlace, 0xFF1E2025, 0xFF22C55E);
            UiIcons.renderActionButton(gui, font, templateDeleteBtn, UiIcons.ACTION_DELETE, null,
                    Component.translatable(hasSel ? "graffiti.drawing.tooltip.template_delete" : "graffiti.drawing.tooltip.template_delete_disabled"),
                    mx, my, hasSel, 0xFF2B1518, 0xFFB91C1C);
            gui.text(font, GraffitiText.tr("graffiti.drawing.templates.hint_editor"), templateListRect.x(), templateHintY, 0xFF6B7280, false);
        }
    }

    private boolean handleTemplatesTabClick(double mx, double my) {
        if (templateListRect.contains(mx, my)) {
            int idx = templateScroll + (int) ((my - templateListRect.y()) / TEMPLATE_ROW_H);
            if (idx >= 0 && idx < templateNames.size()) {
                String name = templateNames.get(idx);
                boolean secondClick = name.equals(selectedTemplateName);
                selectedTemplateName = name;
                if (secondClick && placingTemplate == null) {
                    startPlacement(name);
                }
            }
            return true;
        }
        if (placingTemplate != null) {
            if (templateApplyBtn.contains(mx, my)) {
                applyPlacement();
                return true;
            }
            if (templateCancelBtn.contains(mx, my)) {
                cancelPlacement();
                return true;
            }
            return false;
        }
        if (templatePlaceBtn.contains(mx, my) && selectedTemplateName != null) {
            startPlacement(selectedTemplateName);
            return true;
        }
        if (templateDeleteBtn.contains(mx, my) && selectedTemplateName != null) {
            String name = selectedTemplateName;
            dialog = new ConfirmDialog(
                    GraffitiText.tr("graffiti.drawing.templates.delete_title"),
                    GraffitiText.tr("graffiti.drawing.templates.delete_message", name),
                    GraffitiText.tr("graffiti.drawing.btn.delete"),
                    () -> {
                        templateStore.delete(name);
                        refreshTemplateList();
                    });
            return true;
        }
        return false;
    }

    private void startPlacement(String name) {
        if (isReadOnlyPreview()) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.select_new_before_save"), 2200L);
            return;
        }
        GraffitiTemplate template;
        try {
            template = templateStore.load(name);
        } catch (Exception e) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.template_load_failed", name), 2600L);
            return;
        }
        // Видимая часть рабочей рамки в координатах исходного кадра.
        FrozenCameraSnapshot.NormalizedWindow sel = selection.window();
        double s = viewWindow.zoomNormScale();
        double vx1 = Math.max(sel.left(), viewWindow.centerX() - s / 2);
        double vx2 = Math.min(sel.right(), viewWindow.centerX() + s / 2);
        double vy1 = Math.max(sel.top(), viewWindow.centerY() - s / 2);
        double vy2 = Math.min(sel.bottom(), viewWindow.centerY() + s / 2);
        double aspectFix = height > 0 ? (double) width / height : 1.0;
        // Квадратные пиксели шаблона на экране: высота в долях высоты экрана с учётом его пропорций.
        double w = 0.6 * (vx2 - vx1);
        double h = w * template.height() / (double) template.width() * aspectFix;
        if (h > 0.6 * (vy2 - vy1)) {
            double k = 0.6 * (vy2 - vy1) / h;
            w *= k;
            h *= k;
        }
        double cx = (vx1 + vx2) / 2;
        double cy = (vy1 + vy2) / 2;
        quadX[0] = cx - w / 2; quadY[0] = cy - h / 2;
        quadX[1] = cx + w / 2; quadY[1] = cy - h / 2;
        quadX[2] = cx + w / 2; quadY[2] = cy + h / 2;
        quadX[3] = cx - w / 2; quadY[3] = cy + h / 2;
        placingTemplate = template;
        placementDirty = true;
        setBanner(GraffitiText.tr("graffiti.drawing.banner.template_placing", name), 3000L);
    }

    private void refreshPlacementPreview() {
        if (minecraft == null || minecraft.level == null || placingTemplate == null) {
            return;
        }
        surfaceCanvas.projectTemplate(minecraft, minecraft.level, selection.cameraSnapshot(), viewWindow,
                selection.window(), width, placingTemplate, quadX, quadY, true);
    }

    private void applyPlacement() {
        if (placingTemplate == null || minecraft == null || minecraft.level == null) {
            return;
        }
        int written = surfaceCanvas.projectTemplate(minecraft, minecraft.level, selection.cameraSnapshot(), viewWindow,
                selection.window(), width, placingTemplate, quadX, quadY, false);
        cancelPlacement();
        setBanner(GraffitiText.tr(written > 0
                ? "graffiti.drawing.banner.template_applied"
                : "graffiti.drawing.banner.template_nothing"), 2400L);
    }

    private void cancelPlacement() {
        placingTemplate = null;
        placementHandle = -1;
        placementDirty = false;
        if (dragTarget == UiDragTarget.PLACEMENT) {
            dragTarget = UiDragTarget.NONE;
        }
        surfaceCanvas.clearTemplatePreview();
    }

    private double toOriginalX(double mx) {
        return viewWindow.centerX() + (mx / Math.max(1, width) - 0.5) * viewWindow.zoomNormScale();
    }

    private double toOriginalY(double my) {
        return viewWindow.centerY() + (my / Math.max(1, height) - 0.5) * viewWindow.zoomNormScale();
    }

    private double toScreenX(double ox) {
        return (0.5 + (ox - viewWindow.centerX()) / viewWindow.zoomNormScale()) * width;
    }

    private double toScreenY(double oy) {
        return (0.5 + (oy - viewWindow.centerY()) / viewWindow.zoomNormScale()) * height;
    }

    private void beginPlacementDrag(double mx, double my, boolean shift) {
        placementHandle = -1;
        double best = CORNER_GRAB_PX;
        for (int i = 0; i < 4; i++) {
            double d = Math.hypot(toScreenX(quadX[i]) - mx, toScreenY(quadY[i]) - my);
            if (d <= best) {
                best = d;
                placementHandle = i;
            }
        }
        if (placementHandle < 0 && placementContains(mx, my)) {
            placementHandle = 4;
        }
        if (placementHandle < 0) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.template_hint"), 2600L);
            return;
        }
        dragTarget = UiDragTarget.PLACEMENT;
        placementLastX = toOriginalX(mx);
        placementLastY = toOriginalY(my);
    }

    private void dragPlacement(double mx, double my, boolean shift) {
        double ox = toOriginalX(mx);
        double oy = toOriginalY(my);
        if (placementHandle == 4) {
            for (int i = 0; i < 4; i++) {
                quadX[i] += ox - placementLastX;
                quadY[i] += oy - placementLastY;
            }
        } else if (placementHandle >= 0) {
            if (shift) {
                // Shift — пропорциональный размер относительно центра, перспектива сохраняется.
                double cx = (quadX[0] + quadX[1] + quadX[2] + quadX[3]) / 4;
                double cy = (quadY[0] + quadY[1] + quadY[2] + quadY[3]) / 4;
                double before = Math.hypot(placementLastX - cx, placementLastY - cy);
                double after = Math.hypot(ox - cx, oy - cy);
                if (before > 1e-9) {
                    scalePlacementAround(after / before, cx, cy);
                }
            } else {
                quadX[placementHandle] = ox;
                quadY[placementHandle] = oy;
            }
        }
        placementLastX = ox;
        placementLastY = oy;
        placementDirty = true;
    }

    private void scalePlacement(double factor) {
        double cx = (quadX[0] + quadX[1] + quadX[2] + quadX[3]) / 4;
        double cy = (quadY[0] + quadY[1] + quadY[2] + quadY[3]) / 4;
        scalePlacementAround(factor, cx, cy);
        placementDirty = true;
    }

    private void scalePlacementAround(double factor, double cx, double cy) {
        for (int i = 0; i < 4; i++) {
            quadX[i] = cx + (quadX[i] - cx) * factor;
            quadY[i] = cy + (quadY[i] - cy) * factor;
        }
    }

    private boolean placementContains(double mx, double my) {
        boolean pos = false;
        boolean neg = false;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            double ax = toScreenX(quadX[i]);
            double ay = toScreenY(quadY[i]);
            double cross = (toScreenX(quadX[j]) - ax) * (my - ay) - (toScreenY(quadY[j]) - ay) * (mx - ax);
            pos |= cross > 0;
            neg |= cross < 0;
        }
        return !(pos && neg);
    }

    private void renderPlacementOverlay(GuiGraphicsExtractor gui, int mx, int my) {
        if (placingTemplate == null) {
            return;
        }
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            drawScreenGuideLine(gui, toScreenX(quadX[i]), toScreenY(quadY[i]), toScreenX(quadX[j]), toScreenY(quadY[j]));
        }
        for (int i = 0; i < 4; i++) {
            int hx = (int) Math.round(toScreenX(quadX[i]));
            int hy = (int) Math.round(toScreenY(quadY[i]));
            boolean active = placementHandle == i || Math.hypot(hx - mx, hy - my) <= CORNER_GRAB_PX;
            gui.fill(hx - 4, hy - 4, hx + 5, hy + 5, 0xFF000000);
            gui.fill(hx - 3, hy - 3, hx + 4, hy + 4, active ? 0xFFFDE68A : 0xFFF3F4F6);
        }
    }

    private void applyFill(double mx, double my) {
        if (minecraft == null || minecraft.level == null) {
            return;
        }
        SurfaceProjectionCanvas.FillResult result = surfaceCanvas.floodFill(
                minecraft, minecraft.level, selection.cameraSnapshot(), view(), selection.window(),
                width, height, mx, my, currentActiveArgb());
        switch (result) {
            case NO_SURFACE -> setBanner(GraffitiText.tr("graffiti.drawing.banner.fill_no_surface"), 1800L);
            case NOTHING_TO_FILL -> setBanner(GraffitiText.tr("graffiti.drawing.banner.fill_nothing"), 1800L);
            case TOO_LARGE -> setBanner(GraffitiText.tr("graffiti.drawing.banner.fill_too_large"), 2600L);
            case FILLED -> {
            }
        }
    }

    private void applyPickedColor(int argb) {
        palette.pick(argb);
        setBanner(GraffitiText.tr("graffiti.drawing.banner.eyedropper",
                palette.tone().label(), ColorUtils.toHexRgb(currentActiveArgb())), 1600L);
    }

    private void handleConfirmAction() {
        if (placingTemplate != null) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.template_pending"), 2400L);
            return;
        }
        if (isReadOnlyPreview()) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.select_new_before_save"), 2200L);
            return;
        }
        if (editingTarget != null) {
            submitEditing();
            return;
        }
        List<GraffitiLayerData> layers = surfaceCanvas.exportPaintedLayers();
        if (layers.isEmpty()) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.draw_before_save"), 2500L);
            return;
        }
        submittedOrSaved = true;
        CanvasDraft draft = new CanvasDraft(
                selection,
                layers,
                surfaceCanvas.countPaintedTexels(),
                System.currentTimeMillis());
        controller.confirmDraft(minecraft, draft, true);
    }

    private void handleReframeRequest() {
        long now = System.currentTimeMillis();
        if (surfaceCanvas.hasPaintedPixels() && now > reframeConfirmDeadlineMs) {
            reframeConfirmDeadlineMs = now + 4000L;
            setBanner(GraffitiText.tr("graffiti.drawing.banner.reframe_confirm"), 4000L);
            return;
        }
        worldStore.setPreviewTarget(null);
        controller.returnToFraming(minecraft, selection.window());
    }

    private void renderZoomMatte(GuiGraphicsExtractor gui) {
        int matte = 0xDE0A0B0D;
        if (zoomY1 > 0) {
            gui.fill(0, 0, width, zoomY1, matte);
        }
        if (zoomY2 < height) {
            gui.fill(0, zoomY2, width, height, matte);
        }
        if (zoomX1 > 0 && zoomY2 > zoomY1) {
            gui.fill(0, zoomY1, zoomX1, zoomY2, matte);
        }
        if (zoomX2 < width && zoomY2 > zoomY1) {
            gui.fill(zoomX2, zoomY1, width, zoomY2, matte);
        }
        drawBorder(gui, zoomX1, zoomY1, zoomX2, zoomY2, 1, 0xFF34373E);
    }

    private void renderPanelsToggleButton(GuiGraphicsExtractor gui, int mx, int my) {
        UiIcons.renderActionButton(
                gui,
                font,
                panelsToggleRect,
                panelsVisible ? UiIcons.PANEL_HIDE : UiIcons.PANEL_SHOW,
                GraffitiText.tr(panelsVisible ? "graffiti.drawing.panel.hide" : "graffiti.drawing.panel.show"),
                Component.translatable(panelsVisible ? "graffiti.drawing.panel.hide_tooltip" : "graffiti.drawing.panel.show_tooltip"),
                mx,
                my,
                true,
                0xCC141518,
                0xFF3C4048);
    }

    private void renderUnifiedSidePanel(GuiGraphicsExtractor gui, int mx, int my) {
        gui.fill(sidePanelRect.x(), sidePanelRect.y(), sidePanelRect.right(), sidePanelRect.bottom(), 0xE6121316);
        drawBorder(gui, sidePanelRect.x(), sidePanelRect.y(), sidePanelRect.right(), sidePanelRect.bottom(), 1, 0xFF2E3138);

        boolean draggingPanel = dragTarget == UiDragTarget.PANEL_MOVE;
        boolean handleHovered = dragHandleRect.contains(mx, my);
        int handleBg = draggingPanel ? 0xFF2B2F38 : (handleHovered ? 0xFF22252C : 0xFF17191E);
        gui.fill(dragHandleRect.x(), dragHandleRect.y(), dragHandleRect.right(), dragHandleRect.bottom(), handleBg);
        gui.fill(dragHandleRect.x(), dragHandleRect.bottom(), dragHandleRect.right(), dragHandleRect.bottom() + 1, 0xFF282B31);
        int gripCol = (draggingPanel || handleHovered) ? 0xFFE5E7EB : 0xFF7B818E;
        int gripCenterX = dragHandleRect.x() + dragHandleRect.w() / 2;
        int gripY = dragHandleRect.y() + 3;
        for (int g = -2; g <= 2; g++) {
            int gx = gripCenterX + g * 4;
            gui.fill(gx, gripY, gx + 1, gripY + 1, gripCol);
            gui.fill(gx, gripY + 3, gx + 1, gripY + 4, gripCol);
        }
        if (handleHovered && !draggingPanel) {
            gui.setTooltipForNextFrame(font, List.of(Component.translatable("graffiti.drawing.panel.drag_hint")),
                    Optional.empty(), mx, my);
        }

        renderTabButton(gui, tabBrushesRect, UiIcons.TAB_BRUSHES, null,
                Component.translatable("graffiti.drawing.tab.brushes"), activeTab == PanelTab.BRUSHES, mx, my);
        if (controller.canManageLayers()) {
            renderTabButton(gui, tabLayersRect, UiIcons.TAB_LAYERS, String.valueOf(zoneDrawingsDesc.size()),
                    Component.translatable("graffiti.drawing.tab.layers", zoneDrawingsDesc.size()), activeTab == PanelTab.LAYERS, mx, my);
        }
        renderTabButton(gui, tabTemplatesRect, UiIcons.TAB_TEMPLATES, null,
                Component.translatable("graffiti.drawing.tab.templates"), activeTab == PanelTab.TEMPLATES, mx, my);
        gui.fill(sidePanelRect.x() + 7, tabBrushesRect.bottom() + 2, sidePanelRect.right() - 7, tabBrushesRect.bottom() + 3, 0xFF282B31);

        if (activeTab == PanelTab.LAYERS && controller.canManageLayers()) {
            renderLayersTab(gui, mx, my);
        } else if (activeTab == PanelTab.TEMPLATES) {
            renderTemplatesTab(gui, mx, my);
        } else {
            renderBrushesTab(gui, mx, my);
        }

        // Разделитель и общие действия внизу панели.
        gui.fill(sidePanelRect.x() + 7, confirmBtnRect.y() - 5, sidePanelRect.right() - 7, confirmBtnRect.y() - 4, 0xFF282B31);
        boolean canConfirm = !isReadOnlyPreview() && (surfaceCanvas.hasPaintedPixels() || editingTarget != null);
        UiIcons.renderActionButton(gui, font, confirmBtnRect, UiIcons.ACTION_CONFIRM, GraffitiText.tr("graffiti.drawing.btn.confirm"),
                Component.translatable("graffiti.drawing.tooltip.confirm"), mx, my, canConfirm, 0xFF15803D, 0xFF22C55E);
        UiIcons.renderActionButton(gui, font, reframeBtnRect, UiIcons.ACTION_REFRAME, GraffitiText.tr("graffiti.drawing.btn.reframe"),
                Component.translatable("graffiti.drawing.tooltip.reframe"), mx, my, true, 0xFF1E2025, 0xFF454952);
        UiIcons.renderActionButton(gui, font, cancelBtnRect, UiIcons.ACTION_EXIT, GraffitiText.tr("graffiti.drawing.btn.cancel"),
                Component.translatable("graffiti.drawing.tooltip.cancel"), mx, my, true, 0xFF38191D, 0xFF991B1B);
    }

    private void renderTabButton(
            GuiGraphicsExtractor gui,
            Rect r,
            Identifier icon,
            String badge,
            Component tooltip,
            boolean selected,
            int mx,
            int my) {
        boolean hovered = r.contains(mx, my);
        int bg = selected ? 0xFF2D3139 : (hovered ? 0xFF202329 : 0xFF15171B);
        int border = selected ? 0xFFE5E7EB : (hovered ? 0xFF6B707C : 0xFF2B2E35);
        int fg = selected ? 0xFFF9FAFB : (hovered ? 0xFFE5E7EB : 0xFFA1A6B3);
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), bg);
        drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, border);
        if (badge != null && !badge.isEmpty()) {
            UiIcons.drawIconAndText(gui, font, icon, badge, r.x(), r.y(), r.w(), r.h(), fg, fg, false);
        } else {
            UiIcons.drawIconCentered(gui, icon, r.x(), r.y(), r.w(), r.h(), fg);
        }
        if (hovered) {
            gui.setTooltipForNextFrame(font, List.of(tooltip), Optional.empty(), mx, my);
        }
    }

    /**
     * Ширины вкладок, в сумме ровно avail: лишнее место делится поровну, а при нехватке вкладки
     * ужимаются пропорционально подписям (не меньше 16 px), чтобы ни одна не наезжала на соседнюю.
     */
    static int[] fitTabWidths(int[] natural, int avail) {
        int n = natural.length;
        int sum = 0;
        for (int v : natural) {
            sum += v;
        }
        int[] out = new int[n];
        if (sum <= avail) {
            int extra = avail - sum;
            for (int i = 0; i < n; i++) {
                out[i] = natural[i] + extra / n + (i < extra % n ? 1 : 0);
            }
            return out;
        }
        int used = 0;
        for (int i = 0; i < n; i++) {
            out[i] = Math.max(16, (int) Math.floor(natural[i] * (double) avail / sum));
            used += out[i];
        }
        // Остаток округления — последней вкладке, но без выхода за avail.
        out[n - 1] = Math.max(16, out[n - 1] + (avail - used));
        return out;
    }

    private void renderBrushesTab(GuiGraphicsExtractor gui, int mx, int my) {
        // 1. Иконки инструментов без цифр и названий (название показывается в подсказке при наведении).
        BrushTool[] tools = BrushTool.values();
        BrushTool hoveredTool = null;
        for (int i = 0; i < tools.length; i++) {
            BrushTool tool = tools[i];
            Rect r = toolRects[i];
            boolean selected = activeTool == tool;
            boolean hovered = r.contains(mx, my);
            if (hovered) {
                hoveredTool = tool;
            }
            int bg = selected ? 0xFF33363E : (hovered ? 0xFF24272D : 0xFF191B1F);
            int border = selected ? 0xFFF3F4F6 : (hovered ? 0xFF6B707C : 0xFF2B2E35);
            gui.fill(r.x(), r.y(), r.right(), r.bottom(), bg);
            drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, border);
            UiIcons.drawIconCentered(gui, tool.iconTexture(), r.x(), r.y(), r.w(), r.h(), selected || hovered ? 0xFFFFFFFF : 0xFFD4D7DD);
        }
        if (hoveredTool != null) {
            gui.setTooltipForNextFrame(font, List.of(Component.translatable(hoveredTool.translationKey())), Optional.empty(), mx, my);
        }

        // 2. Слайдер размера кисти.
        String sizeLabel = GraffitiText.tr("graffiti.drawing.size_label", Math.round(brushRadiusGuiPx));
        gui.text(font, sizeLabel, sizeSliderRect.x(), sizeSliderRect.y() - 10, 0xFFD1D5DB, false);
        renderSlider(gui, sizeSliderRect, (brushRadiusGuiPx - 1.0f) / 31.0f, 0xFFD4D7DD);

        // 3. История мазков (иконки Отменить / Повторить / Сбросить).
        boolean unlocked = !isReadOnlyPreview();
        UiIcons.renderActionButton(gui, font, undoBtnRect, UiIcons.ACTION_UNDO, null,
                Component.translatable("graffiti.drawing.tooltip.undo"), mx, my, unlocked && surfaceCanvas.canUndo(), 0xFF1E2025, 0xFF454952);
        UiIcons.renderActionButton(gui, font, redoBtnRect, UiIcons.ACTION_REDO, null,
                Component.translatable("graffiti.drawing.tooltip.redo"), mx, my, unlocked && surfaceCanvas.canRedo(), 0xFF1E2025, 0xFF454952);
        UiIcons.renderActionButton(gui, font, clearBtnRect, UiIcons.ACTION_DELETE, null,
                Component.translatable("graffiti.drawing.tooltip.clear"), mx, my, unlocked && surfaceCanvas.hasPaintedPixels(), 0xFF3B191E, 0xFFB91C1C);

        gui.fill(sidePanelRect.x() + 7, dividerY, sidePanelRect.right() - 7, dividerY + 1, 0xFF282B31);

        // 4. Активный цвет, тона, палитра и избранные слоты.
        palette.render(gui, font, mx, my);
    }

    private void renderLayersTab(GuiGraphicsExtractor gui, int mx, int my) {
        // 1. Кнопка «Новый слой» / «Отменить правку».
        boolean newSelected = !isReadOnlyPreview();
        boolean newHover = newLayerBtnRect.contains(mx, my);
        int newBg = newSelected ? (editingTarget != null ? 0xFF38191D : 0xFF2B2F37) : (newHover ? 0xFF202329 : 0xFF17191E);
        int newBorder = newSelected ? (editingTarget != null ? 0xFF991B1B : 0xFFF3F4F6) : (newHover ? 0xFF6B707C : 0xFF32353D);
        int newFg = newSelected ? 0xFFF9FAFB : 0xFFD1D5DB;
        gui.fill(newLayerBtnRect.x(), newLayerBtnRect.y(), newLayerBtnRect.right(), newLayerBtnRect.bottom(), newBg);
        drawBorder(gui, newLayerBtnRect.x(), newLayerBtnRect.y(), newLayerBtnRect.right(), newLayerBtnRect.bottom(), 1, newBorder);
        String newLabel = GraffitiText.tr(editingTarget != null
                ? "graffiti.drawing.btn.cancel_edit"
                : (surfaceCanvas.hasPaintedPixels()
                        ? "graffiti.drawing.btn.new_layer_dirty"
                        : "graffiti.drawing.btn.new_layer"));
        UiIcons.drawIconAndText(
                gui,
                font,
                editingTarget != null ? UiIcons.ACTION_EXIT : UiIcons.LAYER_NEW,
                newLabel,
                newLayerBtnRect.x(),
                newLayerBtnRect.y(),
                newLayerBtnRect.w(),
                newLayerBtnRect.h(),
                newFg,
                newFg,
                false);
        if (newHover) {
            gui.setTooltipForNextFrame(font, List.of(Component.translatable(
                    editingTarget != null ? "graffiti.drawing.tooltip.cancel_edit" : "graffiti.drawing.tooltip.new_layer")),
                    Optional.empty(), mx, my);
        }

        gui.text(font, GraffitiText.tr("graffiti.drawing.layers.header"), layerListRect.x(), layerHeaderY, 0xFF9CA3AF, false);

        // 2. Список существующих слоёв в выделенной зоне.
        gui.fill(layerListRect.x(), layerListRect.y(), layerListRect.right(), layerListRect.bottom(), 0xFF0D0E11);

        if (zoneDrawingsDesc.isEmpty()) {
            gui.centeredText(font, GraffitiText.tr("graffiti.drawing.layers.empty"),
                    layerListRect.x() + layerListRect.w() / 2,
                    layerListRect.y() + (layerListRect.h() - 8) / 2, 0xFF6B7280);
        } else {
            boolean hasScroll = zoneDrawingsDesc.size() > VISIBLE_LAYER_ROWS;
            int rowW = hasScroll ? (layerListRect.w() - 5) : layerListRect.w();
            ZoneDrawingMatcher.ZoneDrawingInfo hoveredInfo = null;

            for (int v = 0; v < VISIBLE_LAYER_ROWS; v++) {
                int idx = layerScrollOffset + v;
                if (idx >= zoneDrawingsDesc.size()) {
                    break;
                }
                ZoneDrawingMatcher.ZoneDrawingInfo info = zoneDrawingsDesc.get(idx);
                int ry = layerListRect.y() + v * LAYER_ROW_H;
                Rect rowRect = new Rect(layerListRect.x(), ry, rowW, LAYER_ROW_H);
                boolean selected = info.previewTarget().equals(selectedPreviewTarget);
                boolean hovered = rowRect.contains(mx, my);
                if (hovered) {
                    hoveredInfo = info;
                }

                int rowBg = selected ? 0xFF2E323B : (hovered ? 0xFF1F2229 : ((v & 1) == 0 ? 0xFF131519 : 0xFF101215));
                gui.fill(rowRect.x() + 1, rowRect.y() + 1, rowRect.right() - 1, rowRect.bottom(), rowBg);
                if (selected) {
                    drawBorder(gui, rowRect.x(), rowRect.y(), rowRect.right(), rowRect.bottom(), 1, 0xFFE5E7EB);
                }

                String orderPrefix = info.orderIndex() + ".";
                int prefixW = font.width(orderPrefix);
                gui.text(font, orderPrefix, rowRect.x() + 4, rowRect.y() + 5, selected ? 0xFFF3F4F6 : 0xFF8E95A3, false);

                String seqTag = "#" + info.seq();
                int seqW = font.width(seqTag);
                int maxAuthorW = rowRect.w() - 12 - prefixW - seqW - 6;
                String authorText = UiDraw.ellipsize(font, displayAuthor(info.authorName()), Math.max(20, maxAuthorW));
                int authorColor = selected ? 0xFFFFFFFF : (isOwnDrawing(info) ? 0xFFE5E7EB : 0xFF9CA3AF);
                gui.text(font, authorText, rowRect.x() + 7 + prefixW, rowRect.y() + 5, authorColor, false);
                gui.text(font, seqTag, rowRect.right() - seqW - 3, rowRect.y() + 5, 0xFF6B7280, false);
            }

            if (hasScroll) {
                int barX = layerListRect.right() - 4;
                int barY = layerListRect.y() + 2;
                int barH = layerListRect.h() - 4;
                gui.fill(barX, barY, barX + 2, barY + barH, 0xFF1A1C22);
                int total = zoneDrawingsDesc.size();
                int thumbH = Math.max(12, Math.round((VISIBLE_LAYER_ROWS / (float) total) * barH));
                int maxOff = Math.max(1, total - VISIBLE_LAYER_ROWS);
                int thumbY = barY + Math.round((layerScrollOffset / (float) maxOff) * (barH - thumbH));
                gui.fill(barX, thumbY, barX + 2, thumbY + thumbH, 0xFF7D8492);
            }

            if (hoveredInfo != null) {
                String scopeKey = hoveredInfo.local()
                        ? "graffiti.drawing.layers.tooltip.local"
                        : "graffiti.drawing.layers.tooltip.server";
                gui.setTooltipForNextFrame(font, List.of(
                        Component.translatable(scopeKey, hoveredInfo.orderIndex(), hoveredInfo.totalCount(), hoveredInfo.seq()),
                        Component.translatable("graffiti.drawing.layers.tooltip.meta",
                                displayAuthor(hoveredInfo.authorName()), hoveredInfo.surfaceCount())
                ), Optional.empty(), mx, my);
            }
        }
        drawBorder(gui, layerListRect.x(), layerListRect.y(), layerListRect.right(), layerListRect.bottom(), 1, 0xFF282B31);

        // 3. Информация о выбранном слое и удаление в один клик.
        ZoneDrawingMatcher.ZoneDrawingInfo selected = findSelectedDrawing();
        gui.fill(layerInfoRect.x(), layerInfoRect.y(), layerInfoRect.right(), layerInfoRect.bottom(), 0xFF16181D);
        drawBorder(gui, layerInfoRect.x(), layerInfoRect.y(), layerInfoRect.right(), layerInfoRect.bottom(), 1, 0xFF282B31);

        if (selected == null) {
            gui.centeredText(font, GraffitiText.tr("graffiti.drawing.layers.select_hint_top"),
                    layerInfoRect.x() + layerInfoRect.w() / 2, layerInfoRect.y() + 4, 0xFF6B7280);
            gui.centeredText(font, GraffitiText.tr("graffiti.drawing.layers.select_hint_bottom"),
                    layerInfoRect.x() + layerInfoRect.w() / 2, layerInfoRect.y() + 13, 0xFF6B7280);
            UiIcons.renderActionButton(gui, font, editLayerBtnRect, UiIcons.LAYER_EDIT, null,
                    Component.translatable("graffiti.drawing.tooltip.edit_disabled"), mx, my, false, 0xFF1E2025, 0xFF454952);
            UiIcons.renderActionButton(gui, font, deleteLayerBtnRect, UiIcons.ACTION_DELETE, null,
                    Component.translatable("graffiti.drawing.tooltip.delete_disabled"), mx, my, false, 0xFF2B1518, 0xFF4B252A);
        } else {
            String authorLine = UiDraw.ellipsize(
                    font,
                    GraffitiText.tr("graffiti.drawing.layers.info.author", displayAuthor(selected.authorName())),
                    layerInfoRect.w() - 8);
            String metaLine = UiDraw.ellipsize(
                    font,
                    GraffitiText.tr("graffiti.drawing.layers.info.meta",
                            selected.orderIndex(), selected.totalCount(), selected.seq(), selected.surfaceCount()),
                    layerInfoRect.w() - 8);
            gui.text(font, authorLine, layerInfoRect.x() + 4, layerInfoRect.y() + 4, 0xFFE5E7EB, false);
            gui.text(font, metaLine, layerInfoRect.x() + 4, layerInfoRect.y() + 14, 0xFF9CA3AF, false);

            boolean deleting = Objects.equals(pendingDeleteTarget, selected.previewTarget());
            boolean ownDrawing = isOwnDrawing(selected);
            boolean canDelete = canDeleteDrawing(selected);
            UiIcons.renderActionButton(
                    gui, font, editLayerBtnRect, UiIcons.LAYER_EDIT, null,
                    Component.translatable(!ownDrawing ? "graffiti.drawing.layers.edit_own_only" : "graffiti.drawing.tooltip.edit"),
                    mx, my, ownDrawing && !deleting, 0xFF1E2025, 0xFF60A5FA);
            UiIcons.renderActionButton(
                    gui, font, deleteLayerBtnRect, UiIcons.ACTION_DELETE, null,
                    Component.translatable(deleting
                            ? "graffiti.drawing.btn.deleting"
                            : (!canDelete ? "graffiti.drawing.layers.delete_own_only" : "graffiti.drawing.tooltip.delete_layer")),
                    mx, my, canDelete && !deleting, 0xFF691920, 0xFFDC2626);
        }
    }

    private void renderTopBanner(GuiGraphicsExtractor gui) {
        if (bannerText != null && System.currentTimeMillis() < bannerExpiresAtMs) {
            int bw = font.width(bannerText);
            int bx = Math.max(8, (width - bw) / 2);
            int by = avoidToggleOverlapY(bx - 7, bx + bw + 7, 6);
            gui.fill(bx - 7, by, bx + bw + 7, by + 14, 0xDC121316);
            drawBorder(gui, bx - 7, by, bx + bw + 7, by + 14, 1, 0xFFF59E0B);
            gui.text(font, bannerText, bx, by + 3, 0xFFFDE68A, true);
            return;
        }
        if (editingTarget != null) {
            String note = GraffitiText.tr("graffiti.drawing.banner.editing", editingSeq);
            int nw = font.width(note);
            int nx = Math.max(8, (width - nw) / 2);
            int ny = avoidToggleOverlapY(nx - 6, nx + nw + 6, 6);
            gui.fill(nx - 6, ny, nx + nw + 6, ny + 13, 0xCC0B1A2E);
            UiDraw.border(gui, nx - 6, ny, nx + nw + 6, ny + 13, 0xFF60A5FA);
            gui.text(font, note, nx, ny + 3, 0xFFE5E7EB, false);
            return;
        }
        ZoneDrawingMatcher.ZoneDrawingInfo selected = findSelectedDrawing();
        if (selected != null) {
            String note = GraffitiText.tr("graffiti.drawing.banner.preview_readonly",
                    displayAuthor(selected.authorName()),
                    selected.orderIndex(),
                    selected.totalCount(),
                    selected.seq());
            int nw = font.width(note);
            int nx = Math.max(8, (width - nw) / 2);
            int ny = avoidToggleOverlapY(nx - 6, nx + nw + 6, 6);
            gui.fill(nx - 6, ny, nx + nw + 6, ny + 13, 0xCC121316);
            drawBorder(gui, nx - 6, ny, nx + nw + 6, ny + 13, 1, 0xFF4B5563);
            gui.text(font, note, nx, ny + 3, 0xFFE5E7EB, false);
        } else if (controller.getSyncUnavailableWarning().isPresent()) {
            String note = GraffitiText.tr("graffiti.drawing.banner.local_mode");
            int nw = font.width(note);
            int nx = Math.max(8, (width - nw) / 2);
            int ny = avoidToggleOverlapY(nx - 6, nx + nw + 6, 6);
            gui.fill(nx - 6, ny, nx + nw + 6, ny + 12, 0xAA141518);
            gui.text(font, note, nx, ny + 2, 0xFFC4C7CE, false);
        }
    }

    private int avoidToggleOverlapY(int left, int right, int defaultY) {
        if (panelsToggleRect.y() <= defaultY + 18
                && right > panelsToggleRect.x() - 4
                && left < panelsToggleRect.right() + 4) {
            return panelsToggleRect.bottom() + 4;
        }
        return defaultY;
    }

    private static String displayAuthor(String rawAuthor) {
        if (rawAuthor == null || rawAuthor.isBlank() || "local".equalsIgnoreCase(rawAuthor)) {
            return GraffitiText.tr("graffiti.author.local");
        }
        return rawAuthor;
    }

    private void renderBrushCursor(GuiGraphicsExtractor gui, int mx, int my) {
        if (dialog != null || placingTemplate != null) {
            return;
        }
        if (dragTarget == UiDragTarget.PANEL_MOVE || dragTarget == UiDragTarget.SLIDER_SIZE) {
            return;
        }
        if (dragTarget == UiDragTarget.CANVAS_LINE && !isReadOnlyPreview()) {
            drawScreenGuideLine(gui, lineOriginX, lineOriginY, lastMouseX, lastMouseY);
        }

        if (!isInsideZoom(mx, my)) {
            return;
        }
        if (panelsVisible && (sidePanelRect.contains(mx, my) || panelsToggleRect.contains(mx, my))) {
            return;
        }

        if (isReadOnlyPreview()) {
            int col = 0xFFD1D5DB;
            gui.fill(mx - 4, my, mx - 1, my + 1, col);
            gui.fill(mx + 2, my, mx + 5, my + 1, col);
            gui.fill(mx, my - 4, mx + 1, my - 1, col);
            gui.fill(mx, my + 2, mx + 1, my + 5, col);
            return;
        }

        if (mx != cachedHoverMouseX || my != cachedHoverMouseY) {
            cachedHoverMouseX = mx;
            cachedHoverMouseY = my;
            cachedHoverHitModel = isHoverOverModel(mx, my);
        }
        boolean paintable = cachedHoverHitModel;

        if (!activeTool.usesRadius()) {
            int col = paintable ? 0xFFF3F4F6 : 0xFF9CA3AF;
            gui.fill(mx - 6, my, mx - 2, my + 1, col);
            gui.fill(mx + 3, my, mx + 7, my + 1, col);
            gui.fill(mx, my - 6, mx + 1, my - 2, col);
            gui.fill(mx, my + 3, mx + 1, my + 7, col);
            return;
        }

        int rPx = Math.max(1, Math.round(brushRadiusGuiPx));
        int outerCol = paintable ? 0xAA000000 : 0x66000000;
        int innerCol = activeTool == BrushTool.ERASER
                ? (paintable ? 0xEEFFFFFF : 0x88D1D5DB)
                : (paintable ? currentActiveArgb() : 0x889CA3AF);

        if (activeShape == GraffitiCanvas.BrushShape.SQUARE) {
            drawBorder(gui, mx - rPx - 1, my - rPx - 1, mx + rPx + 2, my + rPx + 2, 1, outerCol);
            drawBorder(gui, mx - rPx, my - rPx, mx + rPx + 1, my + rPx + 1, 1, innerCol);
        } else {
            int segments = Math.max(16, Math.min(48, rPx * 3));
            for (int i = 0; i < segments; i++) {
                double ang = (Math.PI * 2.0 * i) / segments;
                int px = mx + (int) Math.round(Math.cos(ang) * rPx);
                int py = my + (int) Math.round(Math.sin(ang) * rPx);
                gui.fill(px - 1, py - 1, px + 2, py + 2, outerCol);
                gui.fill(px, py, px + 1, py + 1, innerCol);
            }
        }
        gui.fill(mx, my, mx + 1, my + 1, paintable ? 0xFFFFFFFF : 0xFF6B7280);
    }

    private void drawScreenGuideLine(GuiGraphicsExtractor gui, double x0, double y0, double x1, double y1) {
        double dist = Math.hypot(x1 - x0, y1 - y0);
        if (dist < 2.0) {
            return;
        }
        int steps = Math.max(2, (int) Math.ceil(dist / 2.0));
        for (int i = 0; i <= steps; i++) {
            double t = i / (double) steps;
            int px = (int) Math.round(x0 + (x1 - x0) * t);
            int py = (int) Math.round(y0 + (y1 - y0) * t);
            gui.fill(px, py, px + 1, py + 1, (i & 1) == 0 ? 0xAAFFFFFF : 0x88000000);
        }
    }

    private boolean isHoverOverModel(int mx, int my) {
        if (minecraft == null || minecraft.level == null || width <= 0 || height <= 0) {
            return false;
        }
        Vec3 dir = selection.cameraSnapshot().screenRay(mx / (double) width, my / (double) height, view());
        return ModelRaycaster.raycastVisibleTexel(
                minecraft, minecraft.level, selection.cameraSnapshot().position(), dir, config.getMaxRaycastDistance()) != null;
    }

    private boolean handlePanelMouseClick(double mx, double my) {
        if (!sidePanelRect.contains(mx, my)) {
            return false;
        }

        if (dragHandleRect.contains(mx, my)) {
            long now = System.currentTimeMillis();
            if (hasCustomPanelPos && now - lastDragHandleClickMs <= 350L) {
                hasCustomPanelPos = false;
                customPanelXRatio = -1.0;
                customPanelYRatio = -1.0;
                lastDragHandleClickMs = 0L;
                config.clearPanelPosition();
                recomputeLayout();
                return true;
            }
            lastDragHandleClickMs = now;
            startPanelDrag(mx, my);
            return true;
        }

        if (tabBrushesRect.contains(mx, my)) {
            activeTab = PanelTab.BRUSHES;
            return true;
        }
        if (controller.canManageLayers() && tabLayersRect.contains(mx, my)) {
            activeTab = PanelTab.LAYERS;
            return true;
        }
        if (tabTemplatesRect.contains(mx, my)) {
            activeTab = PanelTab.TEMPLATES;
            refreshTemplateList();
            return true;
        }

        if (confirmBtnRect.contains(mx, my)) {
            handleConfirmAction();
            return true;
        }
        if (reframeBtnRect.contains(mx, my)) {
            handleReframeRequest();
            return true;
        }
        if (cancelBtnRect.contains(mx, my)) {
            requestExit();
            return true;
        }

        if (activeTab == PanelTab.LAYERS && controller.canManageLayers()) {
            if (handleLayersTabClick(mx, my)) {
                return true;
            }
            startPanelDrag(mx, my);
            return true;
        }
        if (activeTab == PanelTab.TEMPLATES) {
            if (handleTemplatesTabClick(mx, my)) {
                return true;
            }
            startPanelDrag(mx, my);
            return true;
        }

        BrushTool[] tools = BrushTool.values();
        for (int i = 0; i < tools.length; i++) {
            if (toolRects[i].contains(mx, my)) {
                selectTool(tools[i]);
                return true;
            }
        }
        if (sizeSliderRect.contains(mx, my)) {
            dragTarget = UiDragTarget.SLIDER_SIZE;
            updateSizeFromMouse(mx);
            return true;
        }
        if (!isReadOnlyPreview()) {
            if (undoBtnRect.contains(mx, my)) {
                surfaceCanvas.undo();
                return true;
            }
            if (redoBtnRect.contains(mx, my)) {
                surfaceCanvas.redo();
                return true;
            }
            if (clearBtnRect.contains(mx, my)) {
                surfaceCanvas.clear();
                return true;
            }
        }
        PaletteWidget.ClickResult paletteClick = palette.mouseClicked(mx, my, 0, hasShiftDownPublic());
        if (paletteClick == PaletteWidget.ClickResult.COLOR_CHOSEN
                && (activeTool == BrushTool.ERASER || activeTool == BrushTool.EYEDROPPER)) {
            selectTool(activeShape == GraffitiCanvas.BrushShape.SQUARE ? BrushTool.SQUARE_BRUSH : BrushTool.ROUND_BRUSH);
        }
        if (paletteClick != PaletteWidget.ClickResult.NONE) {
            return true;
        }
        startPanelDrag(mx, my);
        return true;
    }

    private void startPanelDrag(double mx, double my) {
        dragTarget = UiDragTarget.PANEL_MOVE;
        panelDragOffsetX = mx - sidePanelRect.x();
        panelDragOffsetY = my - sidePanelRect.y();
    }

    private boolean handleLayersTabClick(double mx, double my) {
        if (newLayerBtnRect.contains(mx, my)) {
            if (editingTarget != null) {
                requestCancelEditing();
            } else {
                selectNewLayer();
            }
            return true;
        }
        if (editLayerBtnRect.contains(mx, my)) {
            ZoneDrawingMatcher.ZoneDrawingInfo selected = findSelectedDrawing();
            if (selected != null) {
                startEditing(selected);
            }
            return true;
        }
        if (layerListRect.contains(mx, my) && !zoneDrawingsDesc.isEmpty()) {
            boolean hasScroll = zoneDrawingsDesc.size() > VISIBLE_LAYER_ROWS;
            int rowW = hasScroll ? (layerListRect.w() - 5) : layerListRect.w();
            if (mx < layerListRect.x() + rowW) {
                int relIdx = (int) ((my - layerListRect.y()) / LAYER_ROW_H);
                int listIdx = layerScrollOffset + relIdx;
                if (relIdx >= 0 && relIdx < VISIBLE_LAYER_ROWS && listIdx >= 0 && listIdx < zoneDrawingsDesc.size()) {
                    if (editingTarget != null) {
                        setBanner(GraffitiText.tr("graffiti.drawing.banner.finish_edit_first"), 2400L);
                        return true;
                    }
                    selectExistingLayer(zoneDrawingsDesc.get(listIdx));
                    return true;
                }
            }
            return true;
        }
        if (deleteLayerBtnRect.contains(mx, my)) {
            handleDeleteSelectedLayer();
            return true;
        }
        return false;
    }

    private int clampPanelX(int x) {
        int maxX = Math.max(2, width - SIDE_PANEL_W - 2);
        return Math.max(2, Math.min(maxX, x));
    }

    private int clampPanelY(int y, int panelH) {
        int maxY = Math.max(2, height - panelH - 2);
        return Math.max(2, Math.min(maxY, y));
    }

    private void updateSizeFromMouse(double mx) {
        double t = Math.max(0.0, Math.min(1.0, (mx - sizeSliderRect.x()) / Math.max(1.0, sizeSliderRect.w())));
        brushRadiusGuiPx = (float) (1.0 + t * 31.0);
    }

    private void recomputeLayout() {
        boolean canLayers = controller.canManageLayers();
        boolean panelMoving = dragTarget == UiDragTarget.PANEL_MOVE;
        int zoneCount = zoneDrawingsDesc.size();
        long xRatioBits = Double.doubleToLongBits(customPanelXRatio);
        long yRatioBits = Double.doubleToLongBits(customPanelYRatio);
        if (layoutInitialized
                && lastLayoutWidth == width
                && lastLayoutHeight == height
                && lastLayoutPanelsVisible == panelsVisible
                && lastLayoutCanLayers == canLayers
                && lastLayoutZoneCount == zoneCount
                && lastLayoutPanelMove == panelMoving
                && lastLayoutHasCustomPos == hasCustomPanelPos
                && lastLayoutCustomX == customPanelX
                && lastLayoutCustomY == customPanelY
                && lastLayoutCustomXRatioBits == xRatioBits
                && lastLayoutCustomYRatioBits == yRatioBits
                && Objects.equals(lastLayoutViewWindow, viewWindow)) {
            return;
        }

        // Рабочая рамка на экране с учётом зума/панорамы (может выходить за край экрана).
        FrozenCameraSnapshot.NormalizedWindow zb = selection.window().boundsOnScreen(viewWindow);
        zoomX1 = (int) Math.round(zb.left() * width);
        zoomY1 = (int) Math.round(zb.top() * height);
        zoomX2 = (int) Math.round(zb.right() * width);
        zoomY2 = (int) Math.round(zb.bottom() * height);

        // Панель по умолчанию ставится по исходному виду, чтобы не прыгать при зуме.
        FrozenCameraSnapshot.NormalizedWindow base = selection.window().boundsOnZoomedScreen();
        int baseX1 = (int) Math.round(base.left() * width);
        int baseX2 = (int) Math.round(base.right() * width);
        int defaultPx;
        if (baseX1 >= SIDE_PANEL_W + 14) {
            defaultPx = baseX1 - SIDE_PANEL_W - 8;
        } else if (width - baseX2 >= SIDE_PANEL_W + 14 && (width - baseX2) > baseX1) {
            defaultPx = baseX2 + 8;
        } else {
            defaultPx = 6;
        }

        boolean showTabs = true;
        int panelH = 292;
        int defaultPanelTop = height >= panelH + 28 ? Math.max(24, (height - panelH) / 2) : Math.max(2, (height - panelH) / 2);

        int maxPanelX = Math.max(2, width - SIDE_PANEL_W - 2);
        int maxPanelY = Math.max(2, height - panelH - 2);
        int spanX = Math.max(1, maxPanelX - 2);
        int spanY = Math.max(1, maxPanelY - 2);

        int px;
        int panelTop;
        if (hasCustomPanelPos) {
            if (dragTarget == UiDragTarget.PANEL_MOVE || customPanelXRatio < 0.0 || customPanelYRatio < 0.0) {
                px = clampPanelX(customPanelX);
                panelTop = clampPanelY(customPanelY, panelH);
                customPanelXRatio = Math.max(0.0, Math.min(1.0, (px - 2.0) / spanX));
                customPanelYRatio = Math.max(0.0, Math.min(1.0, (panelTop - 2.0) / spanY));
            } else {
                px = clampPanelX(2 + (int) Math.round(customPanelXRatio * spanX));
                panelTop = clampPanelY(2 + (int) Math.round(customPanelYRatio * spanY), panelH);
            }
            customPanelX = px;
            customPanelY = panelTop;
        } else {
            px = defaultPx;
            panelTop = defaultPanelTop;
        }
        sidePanelRect = new Rect(px, panelTop, SIDE_PANEL_W, panelH);
        dragHandleRect = new Rect(px + 1, panelTop + 1, SIDE_PANEL_W - 2, 10);

        String hideToggleText = GraffitiText.tr("graffiti.drawing.panel.hide");
        String showToggleText = GraffitiText.tr("graffiti.drawing.panel.show");
        int rawToggleW = Math.max(96, UiIcons.ICON_SIZE + 3 + Math.max(font.width(hideToggleText), font.width(showToggleText)) + 12);
        int toggleW = Math.min(Math.max(24, width - 12), rawToggleW);
        int toggleH = 20;
        int toggleX = Math.max(6, Math.min(width - toggleW - 6, px));
        int toggleY = 6;
        if (panelTop < toggleH + 10) {
            if (panelTop + panelH + toggleH + 6 <= height) {
                toggleY = panelTop + panelH + 4;
            } else if (px >= toggleW + 14) {
                toggleX = px - toggleW - 6;
            } else if (px + SIDE_PANEL_W + toggleW + 12 <= width) {
                toggleX = px + SIDE_PANEL_W + 6;
            }
        }
        panelsToggleRect = new Rect(toggleX, toggleY, toggleW, toggleH);

        int innerX = px + 8;
        int innerW = SIDE_PANEL_W - 16;

        int contentTopY;
        if (showTabs) {
            boolean layers = controller.canManageLayers();
            int[] natural = layers
                    ? new int[]{24, 24 + font.width(String.valueOf(zoneDrawingsDesc.size())) + 3, 24}
                    : new int[]{24, 24};
            int gap = 3;
            int[] w = fitTabWidths(natural, innerW - gap * (natural.length - 1));
            Rect[] rects = new Rect[natural.length];
            int x = innerX;
            for (int i = 0; i < natural.length; i++) {
                rects[i] = new Rect(x, panelTop + 13, w[i], 18);
                x += w[i] + gap;
            }
            tabBrushesRect = rects[0];
            tabLayersRect = layers ? rects[1] : Rect.EMPTY;
            tabTemplatesRect = rects[natural.length - 1];
            contentTopY = panelTop + 36;
        } else {
            tabBrushesRect = new Rect(0, 0, 0, 0);
            tabLayersRect = new Rect(0, 0, 0, 0);
            contentTopY = panelTop + 15;
        }

        // Инструменты: иконки в ряд по ширине палитры.
        int toolSize = 21;
        int toolH = 21;
        int toolGap = 3;
        int toolsTotalW = toolRects.length * toolSize + (toolRects.length - 1) * toolGap;
        int toolsStartX = px + (SIDE_PANEL_W - toolsTotalW) / 2;
        int curY = contentTopY;
        for (int i = 0; i < toolRects.length; i++) {
            toolRects[i] = new Rect(toolsStartX + i * (toolSize + toolGap), curY, toolSize, toolH);
        }
        curY += toolH + 12;

        sizeSliderRect = new Rect(innerX, curY, innerW, 8);
        curY += 12;

        // Отменить / Повторить / Сбросить.
        int histGap = 3;
        int histW = (innerW - histGap * 2) / 3;
        undoBtnRect = new Rect(innerX, curY, histW, 20);
        redoBtnRect = new Rect(innerX + histW + histGap, curY, histW, 20);
        clearBtnRect = new Rect(innerX + (histW + histGap) * 2, curY, innerW - (histW + histGap) * 2, 20);
        curY += 24;

        dividerY = curY;
        curY += 4;

        palette.layout(innerX, innerW, px + SIDE_PANEL_W / 2, curY);

        // Компоновка вкладки «Слои».
        int layerY = contentTopY;
        newLayerBtnRect = new Rect(innerX, layerY, innerW, 20);
        layerY += 24;
        layerHeaderY = layerY;
        layerY += 10;
        layerListRect = new Rect(innerX, layerY, innerW, LAYER_ROW_H * VISIBLE_LAYER_ROWS);
        layerY += layerListRect.h() + 4;
        layerInfoRect = new Rect(innerX, layerY, innerW, 24);
        int layerBtnW = (innerW - 3) / 2;
        editLayerBtnRect = new Rect(innerX, layerY + 27, layerBtnW, 20);
        deleteLayerBtnRect = new Rect(innerX + layerBtnW + 3, layerY + 27, innerW - layerBtnW - 3, 20);

        // Компоновка вкладки «Шаблоны».
        int tplY = contentTopY;
        templateListRect = new Rect(innerX, tplY, innerW, TEMPLATE_ROW_H * VISIBLE_TEMPLATE_ROWS);
        tplY += templateListRect.h() + 4;
        int halfW = (innerW - 3) / 2;
        templatePlaceBtn = new Rect(innerX, tplY, halfW, 20);
        templateDeleteBtn = new Rect(innerX + halfW + 3, tplY, innerW - halfW - 3, 20);
        templateApplyBtn = new Rect(innerX, tplY, halfW, 20);
        templateCancelBtn = new Rect(innerX + halfW + 3, tplY, innerW - halfW - 3, 20);
        templateHintY = tplY + 25;

        // Общие кнопки внизу панели.
        int bottomAreaTop = panelTop + panelH - 48;
        confirmBtnRect = new Rect(innerX, bottomAreaTop, innerW, 20);
        int actW = (innerW - 4) / 2;
        reframeBtnRect = new Rect(innerX, bottomAreaTop + 23, actW, 20);
        cancelBtnRect = new Rect(innerX + actW + 4, bottomAreaTop + 23, innerW - actW - 4, 20);

        layoutInitialized = true;
        lastLayoutWidth = width;
        lastLayoutHeight = height;
        lastLayoutPanelsVisible = panelsVisible;
        lastLayoutCanLayers = canLayers;
        lastLayoutZoneCount = zoneCount;
        lastLayoutPanelMove = panelMoving;
        lastLayoutHasCustomPos = hasCustomPanelPos;
        lastLayoutCustomX = customPanelX;
        lastLayoutCustomY = customPanelY;
        lastLayoutCustomXRatioBits = Double.doubleToLongBits(customPanelXRatio);
        lastLayoutCustomYRatioBits = Double.doubleToLongBits(customPanelYRatio);
        lastLayoutViewWindow = viewWindow;
    }

    private void renderSlider(GuiGraphicsExtractor gui, Rect r, float fraction, int fillColor) {
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), 0xFF0B0C0E);
        int clampedW = Math.max(2, Math.round(Math.max(0.0f, Math.min(1.0f, fraction)) * r.w()));
        gui.fill(r.x(), r.y(), r.x() + clampedW, r.bottom(), fillColor);
        drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, 0xFF34373E);
    }

    private int currentActiveArgb() {
        return palette.activeArgb();
    }

    /**
     * Esc снимает сначала самое «временное» состояние (активный штрих, перенос цвета/панели/вида)
     * и только потом спрашивает подтверждение выхода.
     */
    private void handleEscape() {
        if (placingTemplate != null) {
            cancelPlacement();
            return;
        }
        if (dragTarget == UiDragTarget.CANVAS_STROKE || dragTarget == UiDragTarget.CANVAS_LINE) {
            surfaceCanvas.cancelActiveStroke();
            dragTarget = UiDragTarget.NONE;
            return;
        }
        if (palette.isTracking()) {
            palette.cancelDrag();
            return;
        }
        if (dragTarget != UiDragTarget.NONE) {
            dragTarget = UiDragTarget.NONE;
            return;
        }
        requestExit();
    }

    private void requestExit() {
        String message = GraffitiText.tr(editingTarget != null
                ? "graffiti.dialog.exit.message_edit"
                : (surfaceCanvas.hasPaintedPixels()
                        ? "graffiti.dialog.exit.message_unsaved"
                        : "graffiti.dialog.exit.message"));
        dialog = new ConfirmDialog(
                GraffitiText.tr("graffiti.dialog.exit.title"),
                message,
                GraffitiText.tr("graffiti.dialog.exit.confirm"),
                () -> controller.closeAndUnfreeze(minecraft));
    }

    private void closeDialogIfDone() {
        if (dialog != null && dialog.isDone()) {
            dialog = null;
        }
    }

    private FrozenCameraSnapshot.NormalizedWindow view() {
        return viewWindow;
    }

    private void setView(FrozenCameraSnapshot.NormalizedWindow next) {
        if (next.equals(viewWindow)) {
            return;
        }
        viewWindow = next;
        CameraFreezeController.setZoomWindow(next);
        cachedHoverMouseX = -1;
        recomputeLayout();
    }

    private boolean isOverPanel(double mx, double my) {
        return panelsVisible && (sidePanelRect.contains(mx, my) || panelsToggleRect.contains(mx, my));
    }

    private boolean isInsideZoom(double mx, double my) {
        return mx >= zoomX1 && mx < zoomX2 && my >= zoomY1 && my < zoomY2;
    }

    private double clampToZoomX(double mx) {
        return Math.max(zoomX1, Math.min(zoomX2 - 0.001, mx));
    }

    private double clampToZoomY(double my) {
        return Math.max(zoomY1, Math.min(zoomY2 - 0.001, my));
    }

    private void setBanner(String msg, long durationMs) {
        this.bannerText = msg;
        this.bannerExpiresAtMs = System.currentTimeMillis() + durationMs;
    }

    private boolean hasShiftDownPublic() {
        return minecraft != null && minecraft.hasShiftDown();
    }

    private void updateSystemCursorVisibility(boolean hide) {
        boolean shouldHide = hide && (minecraft == null || minecraft.isWindowActive());
        if (shouldHide == systemCursorHidden) {
            return;
        }
        try {
            if (shouldHide) {
                SDLMouse.SDL_HideCursor();
            } else {
                SDLMouse.SDL_ShowCursor();
            }
            systemCursorHidden = shouldHide;
        } catch (Throwable ignored) {
        }
    }

    private static void drawBorder(GuiGraphicsExtractor gui, int x1, int y1, int x2, int y2, int t, int color) {
        gui.fill(x1, y1, x2, y1 + t, color);
        gui.fill(x1, y2 - t, x2, y2, color);
        gui.fill(x1, y1, x1 + t, y2, color);
        gui.fill(x2 - t, y1, x2, y2, color);
    }
}
