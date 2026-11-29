package dev.graffiti.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiConfigTest {
    @TempDir
    Path tempDir;

    @Test
    void createsDefaultsNormalizesAndReloadsConfig() throws Exception {
        Path cfgPath = tempDir.resolve("graffiti-client.json");
        GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
        assertTrue(Files.exists(cfgPath));
        assertEquals("wss://grfft.mooo.com:8443/ws", cfg.getServerUrl());
        assertNotNull(cfg.parsedServerUri());
        assertTrue(cfg.isAnnounceXaeroChannels());
        assertEquals(64, cfg.getMaxFingerprintsPerMessage());
        assertEquals(32, cfg.getMaxRaycastDistance());
        assertEquals(384, cfg.getMaxCanvasSize());

        Files.writeString(cfgPath, """
                {
                  "serverUrl": "  wss://graffiti.example.org/ws ",
                  "maxFingerprintsPerMessage": 999,
                  "contextRateLimitMs": 10,
                  "minWindowSizePx": 4,
                  "maxRaycastDistance": 200,
                  "maxCanvasSize": 2000,
                  "selectionSquareByDefault": true
                }
                """);

        cfg.reloadFromDisk(cfgPath);
        assertEquals("wss://graffiti.example.org/ws", cfg.getServerUrl());
        assertEquals(64, cfg.getMaxFingerprintsPerMessage());
        assertEquals(100, cfg.getContextRateLimitMs());
        assertEquals(16, cfg.getMinWindowSizePx());
        assertEquals(64, cfg.getMaxRaycastDistance());
        assertEquals(768, cfg.getMaxCanvasSize());
        assertTrue(cfg.isSelectionSquareByDefault());

        Files.writeString(cfgPath, """
                {
                  "serverUrl": "wss://"
                }
                """);
        cfg.reloadFromDisk(cfgPath);
        assertThrows(IllegalArgumentException.class, cfg::parsedServerUri);
        assertFalse(cfg.hasCustomPanelPosition());

        cfg.updatePanelPosition(0.75, 0.25);
        assertTrue(cfg.hasCustomPanelPosition());
        assertEquals(0.75, cfg.getPanelPosX(), 1e-6);
        assertEquals(0.25, cfg.getPanelPosY(), 1e-6);

        GraffitiConfig reloadedPos = GraffitiConfig.loadOrCreate(cfgPath);
        assertTrue(reloadedPos.hasCustomPanelPosition());
        assertEquals(0.75, reloadedPos.getPanelPosX(), 1e-6);
        assertEquals(0.25, reloadedPos.getPanelPosY(), 1e-6);

        reloadedPos.clearPanelPosition();
        assertFalse(reloadedPos.hasCustomPanelPosition());
        assertEquals(-1.0, reloadedPos.getPanelPosX(), 1e-6);
    }

    @Test
    void savedColorsPersistAndRejectColorsOutsideThePalette() throws Exception {
        Path cfgPath = tempDir.resolve("graffiti-client.json");
        GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
        int green = dev.graffiti.canvas.MapArtPalette.argb(7, dev.graffiti.canvas.MapArtPalette.Tone.LOW);
        assertEquals(0, cfg.getSavedColor(0));

        cfg.setSavedColor(4, green);
        cfg.setSavedColor(5, 0xFF123457); // не из палитры — слот остаётся пустым
        GraffitiConfig reloaded = GraffitiConfig.loadOrCreate(cfgPath);
        assertEquals(green, reloaded.getSavedColor(4));
        assertEquals(0, reloaded.getSavedColor(5));

        Files.writeString(cfgPath, "{ \"savedColors\": [" + green + ", 305419896] }");
        reloaded.reloadFromDisk(cfgPath);
        assertEquals(green, reloaded.getSavedColor(0));
        assertEquals(0, reloaded.getSavedColor(1), "цвет вне палитры из файла отбрасывается");
        assertEquals(0, reloaded.getSavedColor(8), "короткий массив дополняется до 9 слотов");
    }
}
