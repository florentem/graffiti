package dev.graffiti;

import dev.graffiti.command.GraffitiCommands;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.render.GraffitiWorldRenderer;
import dev.graffiti.render.GraffitiWorldStore;
import dev.graffiti.selection.SelectionController;
import dev.graffiti.selection.SelectionRenderer;
import dev.graffiti.world.WorldContextManager;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Точка входа клиентского мода Graffiti.
 */
public class GraffitiClientMod implements ClientModInitializer {
    public static final String MOD_ID = "graffiti";
    private static final Logger LOGGER = LoggerFactory.getLogger("Graffiti");

    private static GraffitiConfig config;
    private static GraffitiWorldStore worldStore;
    private static WorldContextManager worldContextManager;
    private static SelectionController selectionController;

    @Override
    public void onInitializeClient() {
        String modVersion = FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("0.4.1");

        config = GraffitiConfig.loadOrCreate();
        worldStore = new GraffitiWorldStore();

        worldContextManager = new WorldContextManager(config, modVersion, worldStore);
        worldContextManager.registerEvents();

        GraffitiWorldRenderer worldRenderer = new GraffitiWorldRenderer(worldStore);
        worldRenderer.registerEvents();

        selectionController = new SelectionController(config, worldContextManager, worldStore);
        selectionController.registerEvents();
        worldContextManager.addRenderResetHook(selectionController::resetAll);
        worldContextManager.addRenderResetHook(worldRenderer::releaseAllTextures);

        new SelectionRenderer(selectionController).registerEvents();
        GraffitiCommands.register(config, worldContextManager, selectionController);

        LOGGER.info("Graffiti client mod v{} initialized (relayUrl={}, boundServers={})",
                modVersion, config.getRelayUrl(), config.getServerCodes().size());
    }

    public static GraffitiConfig getConfig() {
        return config;
    }

    public static GraffitiWorldStore getWorldStore() {
        return worldStore;
    }

    public static WorldContextManager getWorldContextManager() {
        return worldContextManager;
    }

    public static SelectionController getSelectionController() {
        return selectionController;
    }
}
