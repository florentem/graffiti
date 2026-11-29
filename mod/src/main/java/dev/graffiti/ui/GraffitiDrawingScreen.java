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
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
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
        VIEW_PAN
    }

    private enum PanelTab {
        BRUSHES,
        LAYERS
    }

    private record Rect(int x, int y, int w, int h) {
        boolean contains(double px, double py) {
            return px >= x && px < x + w && py >= y && py < y + h;
        }

        int right() {
            return x + w;
        }

        int bottom() {
            return y + h;
        }
    }

    private static final int SIDE_PANEL_W = 132;
    private static final int SWATCH_COLS = 9;
    private static final int SWATCH_ROWS = 7;
    private static final int LAYER_ROW_H = 17;
    private static final int VISIBLE_LAYER_ROWS = 6;
    private static final MapArtPalette.Tone[] TONES = MapArtPalette.Tone.values();

    private final GraffitiConfig config;
    private final SelectionController controller;
    private final GraffitiWorldStore worldStore;
    private final ScreenSelection selection;
    private final SurfaceProjectionCanvas surfaceCanvas;

    private BrushTool activeTool = BrushTool.ROUND_BRUSH;
    private GraffitiCanvas.BrushShape activeShape = GraffitiCanvas.BrushShape.ROUND;
    private MapArtPalette.Entry activeEntry = MapArtPalette.getEntryByMapId(1);
    private MapArtPalette.Tone activeTone = MapArtPalette.Tone.NORMAL;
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

    private final Rect[] toolRects = new Rect[BrushTool.values().length];
    private Rect sizeSliderRect = new Rect(0, 0, 0, 0);
    private Rect undoBtnRect = new Rect(0, 0, 0, 0);
    private Rect redoBtnRect = new Rect(0, 0, 0, 0);
    private Rect clearBtnRect = new Rect(0, 0, 0, 0);

    private int activePreviewX;
    private int activePreviewY;
    private int dividerY;
    private final Rect[] toneRects = new Rect[TONES.length];
    private final Rect[] swatchRects = new Rect[MapArtPalette.baseColorCount()];
    private int swatchGridX;
    private int swatchGridY;
    private int swatchGridW;
    private int swatchGridH;

    private Rect newLayerBtnRect = new Rect(0, 0, 0, 0);
    private Rect layerListRect = new Rect(0, 0, 0, 0);
    private Rect layerInfoRect = new Rect(0, 0, 0, 0);
    private Rect deleteLayerBtnRect = new Rect(0, 0, 0, 0);
    private int layerHeaderY;

    private Rect confirmBtnRect = new Rect(0, 0, 0, 0);
    private Rect reframeBtnRect = new Rect(0, 0, 0, 0);
    private Rect cancelBtnRect = new Rect(0, 0, 0, 0);
    private Rect panelsToggleRect = new Rect(0, 0, 0, 0);
    private boolean systemCursorHidden = false;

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
        updateSystemCursorVisibility(!movingPanel && (drawingActive || (isInsideZoom(mouseX, mouseY) && !overPanel)));

        renderZoomMatte(gui);
        if (panelsVisible) {
            renderUnifiedSidePanel(gui, mouseX, mouseY);
        }
        renderPanelsToggleButton(gui, mouseX, mouseY);
        renderTopBanner(gui);
        renderBrushCursor(gui, mouseX, mouseY);

        super.extractRenderState(gui, mouseX, mouseY, partialTick);
    }

    public List<GraffitiLayerData> consumeUnsavedLayersForDisconnect() {
        if (submittedOrSaved || !surfaceCanvas.hasPaintedPixels()) {
            return List.of();
        }
        submittedOrSaved = true;
        return surfaceCanvas.exportPaintedLayers();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        refreshZoneState();
        recomputeLayout();
        double mx = event.x();
        double my = event.y();

        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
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
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE && dragTarget == UiDragTarget.VIEW_PAN) {
            dragTarget = UiDragTarget.NONE;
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
        if (scrollY == 0.0) {
            return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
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
        if (hasShiftDownPublic()) {
            activeTone = scrollY > 0 ? activeTone.lighter() : activeTone.darker();
            return true;
        }
        float step = scrollY > 0 ? (brushRadiusGuiPx < 6.0f ? 1.0f : 2.0f) : (brushRadiusGuiPx <= 6.0f ? -1.0f : -2.0f);
        brushRadiusGuiPx = Math.max(1.0f, Math.min(32.0f, brushRadiusGuiPx + step));
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (controller.getSelectKeyMapping().matches(event) || event.isEscape()) {
            controller.closeAndUnfreeze(minecraft);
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
            handleConfirmAction();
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
            activeTone = activeTone.lighter();
            return true;
        }
        if (event.isDown()) {
            activeTone = activeTone.darker();
            return true;
        }

        switch (event.key()) {
            case InputConstants.KEY_1 -> selectTool(BrushTool.ROUND_BRUSH);
            case InputConstants.KEY_2 -> selectTool(BrushTool.SQUARE_BRUSH);
            case InputConstants.KEY_3 -> selectTool(BrushTool.ERASER);
            case InputConstants.KEY_4, InputConstants.KEY_I -> selectTool(BrushTool.EYEDROPPER);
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
        boolean adminJustRevoked = lastZoneIsAdmin && !isAdmin;
        lastZoneRefreshVersion = version;
        lastZoneOnlineSync = onlineSync;
        lastZoneOnlineSynced = onlineSynced;
        lastZoneIsAdmin = isAdmin;

        List<GraffitiWorldStore.DrawingSummary> candidates;
        if (onlineSynced) {
            List<GraffitiWorldStore.DrawingSummary> serverAll = worldStore.getDrawingSummaries(true, false);
            if (isAdmin) {
                candidates = serverAll;
            } else {
                UUID playerUuid = controller.getAuthenticatedPlayerUuid();
                String playerName = controller.getAuthenticatedPlayerName();
                List<GraffitiWorldStore.DrawingSummary> ownOnly = new ArrayList<>(serverAll.size());
                for (GraffitiWorldStore.DrawingSummary summary : serverAll) {
                    if (summary.isOwnedBy(playerUuid, playerName)) {
                        ownOnly.add(summary);
                    }
                }
                candidates = ownOnly;
            }
        } else {
            candidates = worldStore.getDrawingSummaries(false, true);
        }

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
            } else if (adminJustRevoked) {
                setBanner(GraffitiText.tr("graffiti.drawing.banner.admin_revoked"), 2500L);
            }
        }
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
        if (hit != null) {
            long blockHash = SurfaceProjectionCanvas.computeBlockStateHash(minecraft.level.getBlockState(hit.pos()));
            Integer painted = worldStore.sampleTopVisibleColor(hit.pos(), hit.surfaceId(), hit.quadU(), hit.quadV(), blockHash);
            if (painted != null) {
                applyPickedColor(painted);
                return;
            }
        }

        Integer worldRgb = ModelRaycaster.sampleVisibleTexelArgb(
                minecraft,
                minecraft.level,
                selection.cameraSnapshot().position(),
                dir,
                config.getMaxRaycastDistance());
        if (worldRgb != null) {
            applyPickedColor(worldRgb);
            return;
        }
        setBanner(GraffitiText.tr("graffiti.drawing.banner.eyedropper_miss"), 1600L);
    }

    private void applyPickedColor(int argb) {
        MapArtPalette.ColorSelection match = MapArtPalette.nearest(argb);
        activeEntry = match.entry();
        activeTone = match.tone();
        setBanner(GraffitiText.tr("graffiti.drawing.banner.eyedropper",
                activeTone.label(), ColorUtils.toHexRgb(currentActiveArgb())), 1600L);
    }

    private void handleConfirmAction() {
        if (isReadOnlyPreview()) {
            setBanner(GraffitiText.tr("graffiti.drawing.banner.select_new_before_save"), 2200L);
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
        boolean hover = panelsToggleRect.contains(mx, my);
        int bg = hover ? 0xEE23262C : 0xCC141518;
        gui.fill(panelsToggleRect.x(), panelsToggleRect.y(), panelsToggleRect.right(), panelsToggleRect.bottom(), bg);
        drawBorder(gui, panelsToggleRect.x(), panelsToggleRect.y(), panelsToggleRect.right(), panelsToggleRect.bottom(), 1, 0xFF3C4048);
        String label = GraffitiText.tr(panelsVisible ? "graffiti.drawing.panel.hide" : "graffiti.drawing.panel.show");
        gui.centeredText(font, label, panelsToggleRect.x() + panelsToggleRect.w() / 2, panelsToggleRect.y() + 4, 0xFFE4E6EA);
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

        if (controller.canManageLayers()) {
            renderTabButton(gui, tabBrushesRect, GraffitiText.tr("graffiti.drawing.tab.brushes"),
                    activeTab == PanelTab.BRUSHES, mx, my);
            renderTabButton(gui, tabLayersRect, GraffitiText.tr("graffiti.drawing.tab.layers", zoneDrawingsDesc.size()),
                    activeTab == PanelTab.LAYERS, mx, my);
            gui.fill(sidePanelRect.x() + 7, tabBrushesRect.bottom() + 2, sidePanelRect.right() - 7, tabBrushesRect.bottom() + 3, 0xFF282B31);
        }

        if (activeTab == PanelTab.LAYERS && controller.canManageLayers()) {
            renderLayersTab(gui, mx, my);
        } else {
            renderBrushesTab(gui, mx, my);
        }

        // Общие действия внизу панели.
        boolean canConfirm = !isReadOnlyPreview() && surfaceCanvas.hasPaintedPixels();
        renderActionButton(gui, confirmBtnRect, GraffitiText.tr("graffiti.drawing.btn.confirm"), mx, my, canConfirm, 0xFF15803D, 0xFF22C55E);
        renderActionButton(gui, reframeBtnRect, GraffitiText.tr("graffiti.drawing.btn.reframe"), mx, my, true, 0xFF1E2025, 0xFF454952);
        renderActionButton(gui, cancelBtnRect, GraffitiText.tr("graffiti.drawing.btn.cancel"), mx, my, true, 0xFF38191D, 0xFF991B1B);
    }

    private void renderTabButton(GuiGraphicsExtractor gui, Rect r, String label, boolean selected, int mx, int my) {
        boolean hovered = r.contains(mx, my);
        int bg = selected ? 0xFF2D3139 : (hovered ? 0xFF202329 : 0xFF15171B);
        int border = selected ? 0xFFE5E7EB : (hovered ? 0xFF6B707C : 0xFF2B2E35);
        int textColor = selected ? 0xFFF9FAFB : 0xFFA1A6B3;
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), bg);
        drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, border);
        gui.centeredText(font, label, r.x() + r.w() / 2, r.y() + 4, textColor);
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

            int iconX = r.x() + (r.w() - 16) / 2;
            int iconY = r.y() + (r.h() - 16) / 2;
            gui.blit(RenderPipelines.GUI_TEXTURED, tool.iconTexture(), iconX, iconY, 0.0f, 0.0f, 16, 16, 16, 16);
        }
        if (hoveredTool != null) {
            gui.setTooltipForNextFrame(font, List.of(Component.translatable(hoveredTool.translationKey())), Optional.empty(), mx, my);
        }

        // 2. Слайдер размера кисти.
        String sizeLabel = GraffitiText.tr("graffiti.drawing.size_label", Math.round(brushRadiusGuiPx));
        gui.text(font, sizeLabel, sizeSliderRect.x(), sizeSliderRect.y() - 10, 0xFFD1D5DB, false);
        renderSlider(gui, sizeSliderRect, (brushRadiusGuiPx - 1.0f) / 31.0f, 0xFFD4D7DD);

        // 3. История мазков (Отм. / Повт. / Сброс).
        boolean unlocked = !isReadOnlyPreview();
        renderActionButton(gui, undoBtnRect, GraffitiText.tr("graffiti.drawing.btn.undo"), mx, my, unlocked && surfaceCanvas.canUndo(), 0xFF1E2025, 0xFF454952);
        renderActionButton(gui, redoBtnRect, GraffitiText.tr("graffiti.drawing.btn.redo"), mx, my, unlocked && surfaceCanvas.canRedo(), 0xFF1E2025, 0xFF454952);
        renderActionButton(gui, clearBtnRect, GraffitiText.tr("graffiti.drawing.btn.clear"), mx, my, unlocked && surfaceCanvas.hasPaintedPixels(), 0xFF3B191E, 0xFFB91C1C);

        gui.fill(sidePanelRect.x() + 7, dividerY, sidePanelRect.right() - 7, dividerY + 1, 0xFF282B31);

        // 4. Активный цвет (превью и HEX) + 3 тона выживания.
        int currentArgb = currentActiveArgb();
        gui.fill(activePreviewX, activePreviewY, activePreviewX + 18, activePreviewY + 14, currentArgb);
        drawBorder(gui, activePreviewX, activePreviewY, activePreviewX + 18, activePreviewY + 14, 1, 0xFFE5E7EB);
        gui.text(font, ColorUtils.toHexRgb(currentArgb), activePreviewX + 23, activePreviewY + 3, 0xFFD1D5DB, false);

        for (int i = 0; i < TONES.length; i++) {
            MapArtPalette.Tone t = TONES[i];
            Rect r = toneRects[i];
            int toneColor = activeEntry.argb(t);
            boolean selected = activeTone == t;
            boolean hovered = r.contains(mx, my);

            gui.fill(r.x(), r.y(), r.right(), r.y() + 5, toneColor);
            gui.fill(r.x(), r.y() + 5, r.right(), r.bottom(), selected ? 0xFF2B2E36 : 0xFF17191D);
            int border = selected ? 0xFFF3F4F6 : (hovered ? 0xFF7B808C : 0xFF32353D);
            drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, border);

            gui.centeredText(font, t.shortLabel(), r.x() + r.w() / 2, r.y() + 6, selected ? 0xFFF9FAFB : 0xFFB8BDC7);
        }

        // 5. Сплошная компактная сетка палитры 9×7 без отступов между цветами.
        gui.fill(swatchGridX, swatchGridY, swatchGridX + swatchGridW, swatchGridY + swatchGridH, 0xFF0E0F12);
        List<MapArtPalette.Entry> entries = MapArtPalette.entries();
        int selectedIdx = -1;
        int hoveredIdx = -1;
        for (int i = 0; i < entries.size(); i++) {
            MapArtPalette.Entry e = entries.get(i);
            Rect r = swatchRects[i];
            int color = e.argb(activeTone);
            gui.fill(r.x(), r.y(), r.right(), r.bottom(), color);
            if (e.mapColorId() == activeEntry.mapColorId()) {
                selectedIdx = i;
            }
            if (r.contains(mx, my)) {
                hoveredIdx = i;
            }
        }
        drawBorder(gui, swatchGridX - 1, swatchGridY - 1, swatchGridX + swatchGridW + 1, swatchGridY + swatchGridH + 1, 1, 0xFF282B31);
        if (hoveredIdx >= 0 && hoveredIdx != selectedIdx) {
            Rect hr = swatchRects[hoveredIdx];
            drawBorder(gui, hr.x(), hr.y(), hr.right(), hr.bottom(), 1, 0xFFE5E7EB);
        }
        if (selectedIdx >= 0) {
            Rect sr = swatchRects[selectedIdx];
            drawBorder(gui, sr.x() - 1, sr.y() - 1, sr.right() + 1, sr.bottom() + 1, 1, 0xFF000000);
            drawBorder(gui, sr.x(), sr.y(), sr.right(), sr.bottom(), 1, 0xFFFFFFFF);
        }
    }

    private void renderLayersTab(GuiGraphicsExtractor gui, int mx, int my) {
        // 1. Кнопка «Новый слой».
        boolean newSelected = !isReadOnlyPreview();
        boolean newHover = newLayerBtnRect.contains(mx, my);
        int newBg = newSelected ? 0xFF2B2F37 : (newHover ? 0xFF202329 : 0xFF17191E);
        int newBorder = newSelected ? 0xFFF3F4F6 : (newHover ? 0xFF6B707C : 0xFF32353D);
        gui.fill(newLayerBtnRect.x(), newLayerBtnRect.y(), newLayerBtnRect.right(), newLayerBtnRect.bottom(), newBg);
        drawBorder(gui, newLayerBtnRect.x(), newLayerBtnRect.y(), newLayerBtnRect.right(), newLayerBtnRect.bottom(), 1, newBorder);
        String newLabel = GraffitiText.tr(surfaceCanvas.hasPaintedPixels()
                ? "graffiti.drawing.btn.new_layer_dirty"
                : "graffiti.drawing.btn.new_layer");
        gui.centeredText(font, newLabel, newLayerBtnRect.x() + newLayerBtnRect.w() / 2, newLayerBtnRect.y() + 5,
                newSelected ? 0xFFF9FAFB : 0xFFD1D5DB);

        gui.text(font, GraffitiText.tr("graffiti.drawing.layers.header"), layerListRect.x(), layerHeaderY, 0xFF9CA3AF, false);

        // 2. Список существующих слоёв в выделенной зоне.
        gui.fill(layerListRect.x(), layerListRect.y(), layerListRect.right(), layerListRect.bottom(), 0xFF0D0E11);

        if (zoneDrawingsDesc.isEmpty()) {
            String emptyKey = (controller.isOnlineSynced() && !controller.isOnlineAdmin())
                    ? "graffiti.drawing.layers.empty_own"
                    : "graffiti.drawing.layers.empty";
            gui.centeredText(font, GraffitiText.tr(emptyKey),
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
                String authorText = ellipsize(displayAuthor(info.authorName()), Math.max(20, maxAuthorW));
                gui.text(font, authorText, rowRect.x() + 7 + prefixW, rowRect.y() + 5,
                        selected ? 0xFFFFFFFF : 0xFFD1D5DB, false);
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
            renderActionButton(gui, deleteLayerBtnRect, GraffitiText.tr("graffiti.drawing.btn.delete"),
                    mx, my, false, 0xFF2B1518, 0xFF4B252A);
        } else {
            String authorLine = ellipsize(
                    GraffitiText.tr("graffiti.drawing.layers.info.author", displayAuthor(selected.authorName())),
                    layerInfoRect.w() - 8);
            String metaLine = ellipsize(
                    GraffitiText.tr("graffiti.drawing.layers.info.meta",
                            selected.orderIndex(), selected.totalCount(), selected.seq(), selected.surfaceCount()),
                    layerInfoRect.w() - 8);
            gui.text(font, authorLine, layerInfoRect.x() + 4, layerInfoRect.y() + 4, 0xFFE5E7EB, false);
            gui.text(font, metaLine, layerInfoRect.x() + 4, layerInfoRect.y() + 14, 0xFF9CA3AF, false);

            boolean deleting = Objects.equals(pendingDeleteTarget, selected.previewTarget());
            renderActionButton(
                    gui,
                    deleteLayerBtnRect,
                    GraffitiText.tr(deleting ? "graffiti.drawing.btn.deleting" : "graffiti.drawing.btn.delete"),
                    mx, my,
                    !deleting,
                    0xFF691920,
                    0xFFDC2626);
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

        if (controller.canManageLayers()) {
            if (tabBrushesRect.contains(mx, my)) {
                activeTab = PanelTab.BRUSHES;
                return true;
            }
            if (tabLayersRect.contains(mx, my)) {
                activeTab = PanelTab.LAYERS;
                return true;
            }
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
            controller.closeAndUnfreeze(minecraft);
            return true;
        }

        if (activeTab == PanelTab.LAYERS && controller.canManageLayers()) {
            if (handleLayersTabClick(mx, my)) {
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
        for (int i = 0; i < TONES.length; i++) {
            if (toneRects[i].contains(mx, my)) {
                activeTone = TONES[i];
                return true;
            }
        }
        List<MapArtPalette.Entry> entries = MapArtPalette.entries();
        for (int i = 0; i < entries.size(); i++) {
            if (swatchRects[i].contains(mx, my)) {
                activeEntry = entries.get(i);
                if (activeTool == BrushTool.ERASER || activeTool == BrushTool.EYEDROPPER) {
                    selectTool(activeShape == GraffitiCanvas.BrushShape.SQUARE
                            ? BrushTool.SQUARE_BRUSH
                            : BrushTool.ROUND_BRUSH);
                }
                return true;
            }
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
            selectNewLayer();
            return true;
        }
        if (layerListRect.contains(mx, my) && !zoneDrawingsDesc.isEmpty()) {
            boolean hasScroll = zoneDrawingsDesc.size() > VISIBLE_LAYER_ROWS;
            int rowW = hasScroll ? (layerListRect.w() - 5) : layerListRect.w();
            if (mx < layerListRect.x() + rowW) {
                int relIdx = (int) ((my - layerListRect.y()) / LAYER_ROW_H);
                int listIdx = layerScrollOffset + relIdx;
                if (relIdx >= 0 && relIdx < VISIBLE_LAYER_ROWS && listIdx >= 0 && listIdx < zoneDrawingsDesc.size()) {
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

        boolean showTabs = controller.canManageLayers();
        int panelH = showTabs ? 255 : 247;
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

        int toggleW = 86;
        int toggleH = 15;
        int toggleX = Math.max(6, Math.min(width - toggleW - 6, px));
        int toggleY = 6;
        if (panelTop < 24) {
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
            int tabW = 54;
            tabBrushesRect = new Rect(innerX, panelTop + 13, tabW, 15);
            tabLayersRect = new Rect(innerX + tabW + 3, panelTop + 13, innerW - tabW - 3, 15);
            contentTopY = panelTop + 32;
        } else {
            tabBrushesRect = new Rect(0, 0, 0, 0);
            tabLayersRect = new Rect(0, 0, 0, 0);
            contentTopY = panelTop + 15;
        }

        // Инструменты: 4 иконки в ряд.
        int toolSize = 26;
        int toolH = showTabs ? 21 : 22;
        int toolGap = 4;
        int toolsTotalW = toolRects.length * toolSize + (toolRects.length - 1) * toolGap;
        int toolsStartX = px + (SIDE_PANEL_W - toolsTotalW) / 2;
        int curY = contentTopY;
        for (int i = 0; i < toolRects.length; i++) {
            toolRects[i] = new Rect(toolsStartX + i * (toolSize + toolGap), curY, toolSize, toolH);
        }
        curY += toolH + (showTabs ? 12 : 14);

        sizeSliderRect = new Rect(innerX, curY, innerW, 8);
        curY += 12;

        // Отм. / Повт. / Сброс.
        int histGap = 3;
        int histW = (innerW - histGap * 2) / 3;
        undoBtnRect = new Rect(innerX, curY, histW, 15);
        redoBtnRect = new Rect(innerX + histW + histGap, curY, histW, 15);
        clearBtnRect = new Rect(innerX + (histW + histGap) * 2, curY, innerW - (histW + histGap) * 2, 15);
        curY += showTabs ? 18 : 19;

        dividerY = curY;
        curY += showTabs ? 4 : 5;

        // Превью активного цвета и HEX.
        activePreviewX = innerX;
        activePreviewY = curY;
        curY += 17;

        // 3 кнопки тонов.
        int toneGap = 3;
        int toneW = (innerW - toneGap * 2) / 3;
        int toneH = showTabs ? 16 : 17;
        for (int i = 0; i < TONES.length; i++) {
            toneRects[i] = new Rect(innerX + i * (toneW + toneGap), curY, toneW, toneH);
        }
        curY += toneH + (showTabs ? 3 : 4);

        // Сплошная сетка палитры 9×7.
        int cellW = 13;
        int cellH = 11;
        swatchGridW = SWATCH_COLS * cellW;
        swatchGridH = SWATCH_ROWS * cellH;
        swatchGridX = px + (SIDE_PANEL_W - swatchGridW) / 2;
        swatchGridY = curY;
        for (int i = 0; i < swatchRects.length; i++) {
            int col = i % SWATCH_COLS;
            int row = i / SWATCH_COLS;
            swatchRects[i] = new Rect(swatchGridX + col * cellW, swatchGridY + row * cellH, cellW, cellH);
        }

        // Компоновка вкладки «Слои».
        int layerY = contentTopY;
        newLayerBtnRect = new Rect(innerX, layerY, innerW, 17);
        layerY += 20;
        layerHeaderY = layerY;
        layerY += 11;
        layerListRect = new Rect(innerX, layerY, innerW, LAYER_ROW_H * VISIBLE_LAYER_ROWS);
        layerY += layerListRect.h() + 3;
        layerInfoRect = new Rect(innerX, layerY, innerW, 24);
        deleteLayerBtnRect = new Rect(innerX, layerY + 26, innerW, 17);

        // Общие кнопки внизу панели.
        int bottomAreaTop = panelTop + panelH - 38;
        confirmBtnRect = new Rect(innerX, bottomAreaTop, innerW, 15);
        int actW = (innerW - 4) / 2;
        reframeBtnRect = new Rect(innerX, bottomAreaTop + 18, actW, 15);
        cancelBtnRect = new Rect(innerX + actW + 4, bottomAreaTop + 18, innerW - actW - 4, 15);
    }

    private String ellipsize(String text, int maxWidth) {
        if (text == null || text.isEmpty() || font.width(text) <= maxWidth) {
            return text == null ? "" : text;
        }
        String ellipsis = "…";
        int ellipsisW = font.width(ellipsis);
        int avail = Math.max(0, maxWidth - ellipsisW);
        int end = text.length();
        while (end > 0 && font.width(text.substring(0, end)) > avail) {
            end--;
        }
        return text.substring(0, end) + ellipsis;
    }

    private void renderSlider(GuiGraphicsExtractor gui, Rect r, float fraction, int fillColor) {
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), 0xFF0B0C0E);
        int clampedW = Math.max(2, Math.round(Math.max(0.0f, Math.min(1.0f, fraction)) * r.w()));
        gui.fill(r.x(), r.y(), r.x() + clampedW, r.bottom(), fillColor);
        drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, 0xFF34373E);
    }

    private void renderActionButton(
            GuiGraphicsExtractor gui,
            Rect r,
            String text,
            int mx,
            int my,
            boolean enabled,
            int baseBg,
            int accentBorder) {
        boolean hovered = enabled && r.contains(mx, my);
        int bg = !enabled ? 0xFF15171B : (hovered ? lightenRgb(baseBg, 18) : baseBg);
        int border = !enabled ? 0xFF23262C : (hovered ? 0xFFE5E7EB : accentBorder);
        int textColor = enabled ? 0xFFF3F4F6 : 0xFF6B7280;
        gui.fill(r.x(), r.y(), r.right(), r.bottom(), bg);
        drawBorder(gui, r.x(), r.y(), r.right(), r.bottom(), 1, border);
        gui.centeredText(font, text, r.x() + r.w() / 2, r.y() + (r.h() - 8) / 2, textColor);
    }

    private int currentActiveArgb() {
        return activeEntry.argb(activeTone);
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
        if (hide == systemCursorHidden) {
            return;
        }
        try {
            if (hide) {
                SDLMouse.SDL_HideCursor();
            } else {
                SDLMouse.SDL_ShowCursor();
            }
            systemCursorHidden = hide;
        } catch (Throwable ignored) {
        }
    }

    private static int lightenRgb(int argb, int delta) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, ((argb >> 16) & 0xFF) + delta);
        int g = Math.min(255, ((argb >> 8) & 0xFF) + delta);
        int b = Math.min(255, (argb & 0xFF) + delta);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static void drawBorder(GuiGraphicsExtractor gui, int x1, int y1, int x2, int y2, int t, int color) {
        gui.fill(x1, y1, x2, y1 + t, color);
        gui.fill(x1, y2 - t, x2, y2, color);
        gui.fill(x1, y1, x1 + t, y2, color);
        gui.fill(x2 - t, y1, x2, y2, color);
    }
}
