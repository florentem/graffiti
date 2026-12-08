package dev.graffiti.selection;

import com.mojang.blaze3d.platform.InputConstants;
import dev.graffiti.camera.CameraFreezeController;
import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.canvas.CanvasDraft;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.render.GraffitiWorldStore;
import dev.graffiti.ui.GraffitiDrawingScreen;
import dev.graffiti.ui.TemplateEditorScreen;
import dev.graffiti.world.WorldContextManager;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Контроллер режима выделения (Этап 3) и живого 3D-рисования на гранях моделей (Этапы 4-5).
 */
public final class SelectionController {
    private static final KeyMapping.Category KEY_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath("graffiti", "main"));

    private static volatile SelectionController instance;

    private final GraffitiConfig config;
    private final WorldContextManager worldContextManager;
    private final GraffitiWorldStore worldStore;
    private final KeyMapping selectKeyMapping;

    private ScreenSelection confirmedSelection;
    private CanvasDraft confirmedDraft;
    private GraffitiDrawingScreen activeDrawingScreen;
    private boolean transitioningFrozenScreens = false;

    public SelectionController(
            GraffitiConfig config,
            WorldContextManager worldContextManager,
            GraffitiWorldStore worldStore) {
        this.config = config;
        this.worldContextManager = worldContextManager;
        this.worldStore = worldStore;
        this.selectKeyMapping = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.graffiti.select",
                resolveConfiguredKeyType(config.getSelectionKey()),
                resolveConfiguredKeyCode(config.getSelectionKey()),
                KEY_CATEGORY));
        this.worldContextManager.setUnexpectedExitLayersSupplier(this::consumeUnsavedDrawingOnUnexpectedExit);
        this.worldContextManager.setUnexpectedExitSaveSupplier(this::consumeUnsavedSaveOnUnexpectedExit);
        instance = this;
    }

    public static SelectionController getInstance() {
        return instance;
    }

    public void registerEvents() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    public KeyMapping getSelectKeyMapping() {
        return selectKeyMapping;
    }

    public String getSelectKeyDisplayName() {
        return selectKeyMapping.getTranslatedKeyMessage().getString();
    }

    public ScreenSelection getConfirmedSelection() {
        return confirmedSelection;
    }

    public CanvasDraft getConfirmedDraft() {
        return confirmedDraft;
    }

    public GraffitiWorldStore getWorldStore() {
        return worldStore;
    }

    public WorldContextManager getWorldContextManager() {
        return worldContextManager;
    }

    public boolean canManageLayers() {
        return worldContextManager.canManageLayers();
    }

    public boolean isOnlineSync() {
        return worldContextManager.isSyncEnabled();
    }

    public boolean isOnlineSynced() {
        return worldContextManager.isOnlineSynced();
    }

    public boolean isOnlineAdmin() {
        return worldContextManager.isOnlineAdmin();
    }

    public UUID getAuthenticatedPlayerUuid() {
        return worldContextManager.getAuthenticatedPlayerUuid();
    }

    public String getAuthenticatedPlayerName() {
        return worldContextManager.getAuthenticatedPlayerName();
    }

    public boolean deleteDrawing(long drawingId) {
        return worldContextManager.deleteDrawing(drawingId);
    }

    public boolean deleteDrawing(boolean local, long drawingId) {
        return worldContextManager.deleteDrawing(local, drawingId);
    }

    /**
     * Сохраняет правку своего рисунка: локальный меняется на месте, серверный уходит MsgEdit.
     * true — правка отправлена/применена.
     */
    public boolean submitEdit(Minecraft client, GraffitiWorldStore.PreviewTarget target, List<GraffitiLayerData> layers) {
        if (target == null || layers == null || layers.isEmpty()) {
            return false;
        }
        if (target.local()) {
            return worldStore.replaceLocalStandaloneDrawing(target.drawingId(), layers);
        }
        int reqId = worldContextManager.submitEditReturningRequestId(target.drawingId(), layers);
        if (reqId == -1) {
            sendChat(client, Component.translatable("graffiti.chat.error.drawing_too_large_local"), ChatFormatting.RED);
        } else if (reqId == 0) {
            sendChat(client, Component.translatable("graffiti.chat.edit.unavailable"), ChatFormatting.RED);
        }
        return reqId > 0;
    }

    public List<GraffitiLayerData> consumeUnsavedDrawingOnUnexpectedExit() {
        WorldContextManager.PendingExitSave save = consumeUnsavedSaveOnUnexpectedExit();
        return save == null ? List.of() : save.layers();
    }

    public WorldContextManager.PendingExitSave consumeUnsavedSaveOnUnexpectedExit() {
        GraffitiDrawingScreen screen = activeDrawingScreen;
        if (screen == null) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gui.screen() instanceof GraffitiDrawingScreen gds) {
                screen = gds;
            }
        }
        if (screen == null) {
            return null;
        }
        return screen.consumeUnsavedSaveForDisconnect();
    }

    public Optional<String> getSyncUnavailableWarning() {
        return worldContextManager.getDrawingUnavailableReason();
    }

    public void toggleSelectionMode(Minecraft client) {
        if (client == null || client.level == null || client.player == null) {
            return;
        }
        if (CameraFreezeController.isFrozen() || isGraffitiScreen(client.gui.screen())) {
            closeAndUnfreeze(client);
            return;
        }

        CameraFreezeController.freezeCurrentCamera(client);
        FrozenCameraSnapshot.NormalizedWindow initialWin =
                confirmedSelection != null ? confirmedSelection.window() : null;
        client.gui.setScreen(new SelectionScreen(config, worldContextManager, this, initialWin));
    }

    public void enterDrawingEditor(Minecraft client, ScreenSelection selection) {
        if (client == null || selection == null || !CameraFreezeController.isFrozen()) {
            return;
        }
        this.confirmedSelection = selection;
        transitioningFrozenScreens = true;
        try {
            CameraFreezeController.setZoomWindow(selection.window());
            GraffitiDrawingScreen drawingScreen = new GraffitiDrawingScreen(config, this, worldStore, selection);
            this.activeDrawingScreen = drawingScreen;
            client.gui.setScreen(drawingScreen);
        } finally {
            transitioningFrozenScreens = false;
        }
    }

    /** Открывает 2D-редактор шаблонов из режима выделения (камера остаётся замороженной). */
    public void openTemplateEditor(Minecraft client) {
        if (client == null || !CameraFreezeController.isFrozen()) {
            return;
        }
        transitioningFrozenScreens = true;
        try {
            this.activeDrawingScreen = null;
            CameraFreezeController.clearZoom();
            client.gui.setScreen(new TemplateEditorScreen(config, this));
        } finally {
            transitioningFrozenScreens = false;
        }
    }

    public void returnToFraming(Minecraft client, FrozenCameraSnapshot.NormalizedWindow currentWindow) {
        if (client == null || !CameraFreezeController.isFrozen()) {
            return;
        }
        transitioningFrozenScreens = true;
        try {
            this.activeDrawingScreen = null;
            CameraFreezeController.clearZoom();
            client.gui.setScreen(new SelectionScreen(config, worldContextManager, this, currentWindow));
        } finally {
            transitioningFrozenScreens = false;
        }
    }

    /**
     * Фиксирует 3D-граффити: при активной мультиплеерной сессии отправляет слои на Go-сервер (MsgCreate),
     * а в локальном режиме / оффлайн сохраняет слои прямо в 3D-сцене мира.
     */
    public void confirmDraft(Minecraft client, CanvasDraft draft, boolean closeAfter) {
        this.confirmedDraft = draft;
        this.confirmedSelection = draft.selection();
        List<GraffitiLayerData> layers = draft.layers();

        WorldContextManager.SubmitResult submitResult = WorldContextManager.SubmitResult.UNAVAILABLE;
        if (!layers.isEmpty() && worldContextManager.getDrawingUnavailableReason().isEmpty()) {
            submitResult = worldContextManager.submitDrawingWithResult(layers);
        }
        boolean sentToServer = submitResult == WorldContextManager.SubmitResult.SENT;
        if (!sentToServer && !layers.isEmpty()) {
            worldStore.addLocalStandaloneDrawing(layers, worldContextManager.getLocalAuthorName(client));
        }

        if (closeAfter) {
            closeAndUnfreeze(client);
            if (!sentToServer && !layers.isEmpty()) {
                if (submitResult == WorldContextManager.SubmitResult.TOO_LARGE) {
                    sendChat(client, Component.translatable("graffiti.chat.error.drawing_too_large_local"),
                            ChatFormatting.RED);
                } else if (worldContextManager.isSyncEnabled()) {
                    sendChat(client, Component.translatable("graffiti.chat.upload_unavailable_local"),
                            ChatFormatting.YELLOW);
                }
            }
        }
    }

    public void closeAndUnfreeze(Minecraft client) {
        transitioningFrozenScreens = false;
        activeDrawingScreen = null;
        worldStore.setActiveLiveCanvas(null);
        worldStore.setPreviewTarget(null);
        CameraFreezeController.unfreeze();
        if (client != null && isGraffitiScreen(client.gui.screen())) {
            client.gui.setScreen(null);
        }
    }

    public void onFrozenScreenRemoved() {
        if (!transitioningFrozenScreens) {
            activeDrawingScreen = null;
            worldStore.setActiveLiveCanvas(null);
            worldStore.setPreviewTarget(null);
            CameraFreezeController.unfreeze();
        }
    }

    public void clearSelectionAndLocalDrawings() {
        confirmedSelection = null;
        confirmedDraft = null;
        activeDrawingScreen = null;
        worldStore.clearAll();
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && isGraffitiScreen(mc.gui.screen())) {
            CameraFreezeController.unfreeze();
            mc.gui.setScreen(null);
        }
    }

    public void resetAll() {
        confirmedSelection = null;
        confirmedDraft = null;
        activeDrawingScreen = null;
        transitioningFrozenScreens = false;
        worldStore.setActiveLiveCanvas(null);
        worldStore.setPreviewTarget(null);
        CameraFreezeController.unfreeze();
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && isGraffitiScreen(mc.gui.screen())) {
            mc.gui.setScreen(null);
        }
    }

    private void onClientTick(Minecraft client) {
        while (selectKeyMapping.consumeClick()) {
            if (client.level != null && client.player != null) {
                toggleSelectionMode(client);
            }
        }

        if (client.level == null || client.player == null) {
            if (CameraFreezeController.isFrozen() || confirmedSelection != null || confirmedDraft != null) {
                resetAll();
            }
            return;
        }

        if (CameraFreezeController.isFrozen()
                && !transitioningFrozenScreens
                && !isGraffitiScreen(client.gui.screen())) {
            worldStore.setActiveLiveCanvas(null);
            CameraFreezeController.unfreeze();
        }
    }

    private static boolean isGraffitiScreen(Screen screen) {
        return screen instanceof SelectionScreen
                || screen instanceof GraffitiDrawingScreen
                || screen instanceof TemplateEditorScreen;
    }

    private static InputConstants.Type resolveConfiguredKeyType(String keyName) {
        try {
            return InputConstants.getKey(keyName).getType();
        } catch (RuntimeException ignored) {
            return InputConstants.Type.KEYBOARD;
        }
    }

    private static int resolveConfiguredKeyCode(String keyName) {
        try {
            return InputConstants.getKey(keyName).getValue();
        } catch (RuntimeException ignored) {
            return InputConstants.KEY_G;
        }
    }

    private static void sendChat(Minecraft client, Component text, ChatFormatting color) {
        if (client.player != null) {
            client.player.sendSystemMessage(text.copy().withStyle(color));
        }
    }
}
