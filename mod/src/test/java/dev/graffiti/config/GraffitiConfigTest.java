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
        assertEquals("wss://grfft.mooo.com:8443", cfg.getRelayUrl());
        assertNotNull(cfg.parsedRelayUri());
        assertEquals(GraffitiConfig.TargetKind.UNCONFIGURED, cfg.resolveTarget("play.pepeland.net:25565").kind());
        assertTrue(cfg.isAnnounceXaeroChannels());
        assertEquals(64, cfg.getMaxFingerprintsPerMessage());
        assertEquals(32, cfg.getMaxRaycastDistance());
        assertEquals(384, cfg.getMaxCanvasSize());

        // Legacy v0.4.1 default serverUrl migrates cleanly so users move to room codes.
        Files.writeString(cfgPath, """
                {
                  "serverUrl": "wss://grfft.mooo.com:8443/ws"
                }
                """);
        cfg.reloadFromDisk(cfgPath);
        assertEquals("wss://grfft.mooo.com:8443", cfg.getRelayUrl());
        assertEquals(GraffitiConfig.TargetKind.UNCONFIGURED, cfg.resolveTarget("play.pepeland.net").kind());

        // Binding invite codes (CODE-FINGERPRINT) per MC server resolves to /ws/room/<CODE> with pinned fingerprint.
        byte[] fakePub = new byte[32];
        for (int i = 0; i < fakePub.length; i++) {
            fakePub[i] = (byte) (i + 1);
        }
        String sampleInvite = dev.graffiti.net.GraffitiE2E.formatInviteCode("k7m4p2", fakePub);
        String expectedFp = dev.graffiti.net.GraffitiE2E.keyFingerprint(fakePub);
        assertEquals(sampleInvite, cfg.setRoomCodeForServer("Play.Pepeland.NET", sampleInvite.toLowerCase()));
        GraffitiConfig.ConnectionTarget target = cfg.resolveTarget("play.pepeland.net:25565");
        assertEquals(GraffitiConfig.TargetKind.RELAY_ROOM, target.kind());
        assertEquals("K7M4P2", target.roomCode());
        assertEquals(expectedFp, target.expectedFingerprint());
        assertEquals("wss://grfft.mooo.com:8443/ws/room/K7M4P2", target.uri().toString());
        assertEquals("room:grfft.mooo.com:8443:K7M4P2", target.pinKey());
        assertEquals(target.pinKey(), cfg.roomPinKey("k7m4p2"));

        // Bare 6-char room code without key fingerprint must be rejected cleanly.
        assertThrows(IllegalArgumentException.class, () -> cfg.setRoomCodeForServer("Play.Pepeland.NET", "K7M4P2"));

        assertTrue(cfg.clearRoomCodeForServer("play.pepeland.net:25565"));
        assertEquals(GraffitiConfig.TargetKind.UNCONFIGURED, cfg.resolveTarget("play.pepeland.net").kind());

        Files.writeString(cfgPath, """
                {
                  "relayUrl": "  wss://relay.example.org/ ",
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
        assertEquals("wss://relay.example.org", cfg.getRelayUrl());
        assertEquals("wss://graffiti.example.org/ws", cfg.getServerUrl());
        assertEquals(64, cfg.getMaxFingerprintsPerMessage());
        assertEquals(100, cfg.getContextRateLimitMs());
        assertEquals(16, cfg.getMinWindowSizePx());
        assertEquals(64, cfg.getMaxRaycastDistance());
        assertEquals(768, cfg.getMaxCanvasSize());
        assertTrue(cfg.isSelectionSquareByDefault());

        Files.writeString(cfgPath, """
                {
                  "relayUrl": "wss://",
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

        cfg.setPinnedNodeKey("room:grfft.mooo.com:8443:K7M4P2", "dGVzdC1wdWJrZXk=");
        assertEquals("dGVzdC1wdWJrZXk=", GraffitiConfig.loadOrCreate(cfgPath).getPinnedNodeKey("room:grfft.mooo.com:8443:K7M4P2"));
        assertTrue(cfg.clearPinnedNodeKey("room:grfft.mooo.com:8443:K7M4P2"));
        assertNull(GraffitiConfig.loadOrCreate(cfgPath).getPinnedNodeKey("room:grfft.mooo.com:8443:K7M4P2"));
    }

    @Test
    void backsUpCorruptConfigIsolatesRelayPinsAndClearsStalePinOnInviteChange() throws Exception {
        Path corruptPath = tempDir.resolve("corrupt.json");
        String brokenPayload = "{ \"relayUrl\": \"wss://custom.relay:8443\", invalid_json";
        Files.writeString(corruptPath, brokenPayload);

        GraffitiConfig recovered = GraffitiConfig.loadOrCreate(corruptPath);
        assertEquals(GraffitiConfig.DEFAULT_RELAY_URL, recovered.getRelayUrl());
        long backups = Files.list(tempDir)
                .filter(p -> p.getFileName().toString().startsWith("corrupt.json.broken-")
                        && p.getFileName().toString().endsWith(".bak"))
                .count();
        assertEquals(1, backups, "broken config must be preserved as a backup instead of silently overwritten");

        byte[] keyA = new byte[32];
        byte[] keyB = new byte[32];
        keyA[0] = 10;
        keyB[0] = 20;
        String inviteA = dev.graffiti.net.GraffitiE2E.formatInviteCode("K7M4P2", keyA);
        String inviteB = dev.graffiti.net.GraffitiE2E.formatInviteCode("K7M4P2", keyB);

        Path relayCfgPath = tempDir.resolve("relays.json");
        Files.writeString(relayCfgPath, "{ \"relayUrl\": \"wss://relay-one.example:8443\" }");
        GraffitiConfig cfg = GraffitiConfig.loadOrCreate(relayCfgPath);
        cfg.setRoomCodeForServer("play.server.mc", inviteA);
        String keyOne = cfg.resolveTarget("play.server.mc").pinKey();
        assertEquals("room:relay-one.example:8443:K7M4P2", keyOne);
        cfg.setPinnedNodeKey(keyOne, dev.graffiti.net.GraffitiE2E.encodePublicKeyBase64(keyA));

        // Same room code on a different relay must produce a distinct pinKey.
        Files.writeString(relayCfgPath, "{ \"relayUrl\": \"wss://relay-two.example:443\", \"serverCodes\": { \"play.server.mc\": \"" + inviteA + "\" }, \"serverUrl\": \"WS://Direct.Example:80/ws/\" }");
        cfg.reloadFromDisk(relayCfgPath);
        GraffitiConfig.ConnectionTarget relayTwoTarget = cfg.resolveTarget("play.server.mc");
        assertEquals("room:relay-two.example:K7M4P2", relayTwoTarget.pinKey());
        assertNotEquals(keyOne, relayTwoTarget.pinKey());
        assertEquals("direct:ws://direct.example/ws", cfg.resolveTarget("unmapped.server.mc").pinKey());

        // Rotating the room invite fingerprint clears any conflicting stale pin under that room's pinKey.
        cfg.setPinnedNodeKey(relayTwoTarget.pinKey(), dev.graffiti.net.GraffitiE2E.encodePublicKeyBase64(keyA));
        cfg.setRoomCodeForServer("play.server.mc", inviteB);
        assertNull(cfg.getPinnedNodeKey(relayTwoTarget.pinKey()));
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

    @Test
    void tracksWarningNoticeWhenRemovingLegacyBare6CharCodes() throws Exception {
        Path cfgPath = tempDir.resolve("legacy-codes.json");
        Files.writeString(cfgPath, """
                {
                  "configVersion": 2,
                  "serverCodes": {
                    "play.legacy.mc:25565": "K7M4P2"
                  }
                }
                """);
        GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
        assertNull(cfg.getRoomCodeForServer("play.legacy.mc:25565"));
        assertTrue(cfg.hasClearedLegacyCodeForServer("play.legacy.mc:25565"));
        assertTrue(cfg.consumeLegacyCodeChatNotice("play.legacy.mc:25565"));
        assertFalse(cfg.consumeLegacyCodeChatNotice("play.legacy.mc:25565"), "chat notice fires only once");
        assertTrue(cfg.hasClearedLegacyCodeForServer("play.legacy.mc:25565"), "diagnostic flag remains until new invite is bound");

        byte[] pub = new byte[32];
        pub[0] = 7;
        cfg.setRoomCodeForServer("play.legacy.mc", dev.graffiti.net.GraffitiE2E.formatInviteCode("K7M4P2", pub));
        assertFalse(cfg.hasClearedLegacyCodeForServer("play.legacy.mc:25565"));
    }
}
