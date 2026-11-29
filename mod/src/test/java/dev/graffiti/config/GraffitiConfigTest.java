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
    }
}
