package dev.graffiti.command;

import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.net.GraffitiWsClient;
import dev.graffiti.world.WorldContextManager;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiDiagnosticsTest {
    @TempDir
    Path tempDir;

    private GraffitiConfig defaultConfig() {
        return GraffitiConfig.loadOrCreate(tempDir.resolve("cfg-" + System.nanoTime() + ".json"));
    }

    private static WorldContextManager.DiagnosticSnapshot baseSnap() {
        return new WorldContextManager.DiagnosticSnapshot(
                true,
                WorldContextManager.SyncDisabledKind.NONE,
                "",
                "play.example.org",
                "play.example.org:25565",
                "K7M4P2",
                "Example Node",
                "112233445566778899aabbcc",
                GraffitiWsClient.ConnectionState.AUTHENTICATED,
                GraffitiWsClient.FailureKind.NONE,
                "Connected as Alex",
                false,
                new GraffitiProtocol.ContextAck(1L, "main", 2L, "survival", "minecraft:overworld", "external_id"),
                "minecraft:overworld",
                "minecraft:overworld",
                42L,
                "xaero:101",
                "XAERO_MINIMAP",
                true,
                20,
                15,
                15,
                0,
                false,
                true,
                new ChunkPos(1, -2),
                "",
                0,
                "",
                "0.3.0",
                "Alex",
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                true,
                true,
                true,
                0,
                0L
        );
    }

    private static WorldContextManager.DiagnosticSnapshot withState(
            WorldContextManager.SyncDisabledKind disabledKind,
            GraffitiWsClient.ConnectionState wsState,
            GraffitiWsClient.FailureKind failureKind,
            GraffitiProtocol.ContextAck ack,
            int errCode,
            String errMsg,
            boolean hasMcToken,
            boolean autoConnect,
            boolean worldContextPending,
            boolean worldContextSent,
            boolean isAdmin,
            long retryDelayMs) {
        WorldContextManager.DiagnosticSnapshot b = baseSnap();
        return new WorldContextManager.DiagnosticSnapshot(
                disabledKind == WorldContextManager.SyncDisabledKind.NONE,
                disabledKind,
                disabledKind == WorldContextManager.SyncDisabledKind.NONE ? "" : disabledKind.name(),
                b.rawAddress(),
                b.normalizedAddress(),
                b.roomCode(),
                b.connectedNodeName(),
                b.connectedNodeId(),
                wsState,
                failureKind,
                "status-detail",
                isAdmin,
                ack,
                b.dimId(),
                b.dimTypeId(),
                b.biomeZoomSeed(),
                b.externalWorldId(),
                b.externalWorldSource(),
                b.viaLogin(),
                b.chunksScanned(),
                b.significantChunksFound(),
                b.fingerprintsSent(),
                b.fingerprintsPending(),
                worldContextPending,
                worldContextSent,
                b.lastSubscribedCenter(),
                errCode == 0 ? "" : ("[" + errCode + "] " + errMsg),
                errCode,
                errMsg,
                b.modVersion(),
                b.playerName(),
                b.playerUuid(),
                hasMcToken,
                autoConnect,
                true,
                1,
                retryDelayMs
        );
    }

    @Test
    void detectsInvalidConfigBeforeOtherChecks() throws Exception {
        Path badPath = tempDir.resolve("bad.json");
        Files.writeString(badPath, "{\"serverUrl\":\"http://invalid.example.com\"}");
        GraffitiConfig badCfg = GraffitiConfig.loadOrCreate(badPath);

        GraffitiDiagnostics.DiagnosisReport report = GraffitiDiagnostics.analyze(baseSnap(), badCfg, "G");
        assertEquals(GraffitiDiagnostics.DiagnosisCode.CONFIG_INVALID, report.code());
        assertFalse(report.accessGranted());
    }

    @Test
    void detectsWorldSyncDisabledKinds() throws Exception {
        GraffitiConfig cfg = defaultConfig();
        assertEquals(GraffitiDiagnostics.DiagnosisCode.SYNC_DISABLED_SINGLEPLAYER,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.SINGLEPLAYER,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());
        assertEquals(GraffitiDiagnostics.DiagnosisCode.SYNC_DISABLED_REALMS,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.REALMS,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());
        assertEquals(GraffitiDiagnostics.DiagnosisCode.SYNC_DISABLED_LAN,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.LAN,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());
        assertEquals(GraffitiDiagnostics.DiagnosisCode.NO_ROOM_CODE,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NO_ROOM_CODE,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());

        Path legacyPath = tempDir.resolve("legacy-diag.json");
        Files.writeString(legacyPath, "{\"configVersion\":2,\"serverCodes\":{\"play.example.org\":\"K7M4P2\"}}");
        GraffitiConfig legacyCfg = GraffitiConfig.loadOrCreate(legacyPath);
        GraffitiDiagnostics.DiagnosisReport legacyReport = GraffitiDiagnostics.analyze(
                withState(WorldContextManager.SyncDisabledKind.NO_ROOM_CODE,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0),
                legacyCfg, "G");
        assertEquals(GraffitiDiagnostics.DiagnosisCode.NO_ROOM_CODE, legacyReport.code());
        assertTrue(containsKey(legacyReport.summaryLine(), "graffiti.cmd.why.reason.legacy_code_removed"));
        assertTrue(containsKey(legacyReport.hintLine(), "graffiti.cmd.why.hint.legacy_code_removed"));

        assertEquals(GraffitiDiagnostics.DiagnosisCode.SYNC_DISABLED_NO_SERVER,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.DISCONNECTED,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());
    }

    @Test
    void detectsAuthenticationAndConnectionFailures() {
        GraffitiConfig cfg = defaultConfig();

        assertEquals(GraffitiDiagnostics.DiagnosisCode.NOT_WHITELISTED,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.SERVER_ERROR,
                        null, 3, "player is not whitelisted", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.UNAUTHORIZED,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.SERVER_ERROR,
                        null, 2, "auth failed", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.BAD_PROTOCOL,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.SERVER_ERROR,
                        null, 1, "bad protocol", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.NO_MINECRAFT_TOKEN,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.MISSING_MINECRAFT_TOKEN,
                        null, 0, "", false, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.MOJANG_AUTH_FAILED,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.MOJANG_AUTH_FAILED,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.AUTOCONNECT_DISABLED,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.DISCONNECTED, GraffitiWsClient.FailureKind.AUTO_CONNECT_DISABLED,
                        null, 0, "", true, false, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.HOST_KEY_MISMATCH,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.HOST_KEY_MISMATCH,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.UNKNOWN_ROOM_CODE,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.UNKNOWN_ROOM_CODE,
                        null, 12, "unknown code", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.HOST_OFFLINE,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.HOST_OFFLINE,
                        null, 13, "host offline", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.NODE_BUSY,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.NODE_BUSY,
                        null, 14, "node busy", true, true, false, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.WS_CONNECTING,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.CONNECTING, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, false, false, 0), cfg, "G").code());

        GraffitiDiagnostics.DiagnosisReport connFail = GraffitiDiagnostics.analyze(
                withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.ERROR, GraffitiWsClient.FailureKind.CONNECT_FAILED,
                        null, 0, "", true, true, false, false, false, 4500L),
                cfg, "G");
        assertEquals(GraffitiDiagnostics.DiagnosisCode.WS_CONNECT_FAILED, connFail.code());
        assertTrue(connFail.detailLines().stream().anyMatch(c -> containsKey(c, "graffiti.cmd.why.diag.retry")),
                "Retry countdown must be displayed when auto-reconnect is scheduled");
    }

    @Test
    void detectsWorldContextFailuresAndReadyAccess() {
        GraffitiConfig cfg = defaultConfig();

        GraffitiDiagnostics.DiagnosisReport unknownSrv = GraffitiDiagnostics.analyze(
                withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.AUTHENTICATED, GraffitiWsClient.FailureKind.NONE,
                        null, 4, "server not registered", true, true, false, true, false, 0),
                cfg, "G");
        assertEquals(GraffitiDiagnostics.DiagnosisCode.SERVER_NOT_REGISTERED, unknownSrv.code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.CONTEXT_SERVER_ERROR,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.AUTHENTICATED, GraffitiWsClient.FailureKind.NONE,
                        null, 5, "no context", true, true, false, true, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.WORLD_CONTEXT_PENDING,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.AUTHENTICATED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, true, false, false, 0), cfg, "G").code());

        assertEquals(GraffitiDiagnostics.DiagnosisCode.WAITING_CONTEXT_ACK,
                GraffitiDiagnostics.analyze(withState(WorldContextManager.SyncDisabledKind.NONE,
                        GraffitiWsClient.ConnectionState.AUTHENTICATED, GraffitiWsClient.FailureKind.NONE,
                        null, 0, "", true, true, false, true, false, 0), cfg, "G").code());

        GraffitiDiagnostics.DiagnosisReport okPlayer = GraffitiDiagnostics.analyze(baseSnap(), cfg, "H");
        assertEquals(GraffitiDiagnostics.DiagnosisCode.ACCESS_OK, okPlayer.code());
        assertTrue(okPlayer.accessGranted());
        assertTrue(okPlayer.allLines().size() >= 6);
        assertFalse(okPlayer.toClipboardText().isBlank());
    }

    private static boolean containsKey(Component c, String expectedKey) {
        if (c.getContents() instanceof TranslatableContents tc && expectedKey.equals(tc.getKey())) {
            return true;
        }
        for (Component sib : c.getSiblings()) {
            if (containsKey(sib, expectedKey)) {
                return true;
            }
        }
        return false;
    }
}
