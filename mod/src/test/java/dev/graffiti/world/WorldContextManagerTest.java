package dev.graffiti.world;

import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.raycast.RayTriangleMath;
import dev.graffiti.render.GraffitiWorldStore;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldContextManagerTest {
    @TempDir
    Path tempDir;

    private static String translationKey(MutableComponent component) {
        TranslatableContents contents = assertInstanceOf(TranslatableContents.class, component.getContents());
        return contents.getKey();
    }

    @Test
    void formatPlayerErrorMapsKnownErrorCodesAndLimitSubtypes() {
        assertEquals("graffiti.chat.error.bad_protocol", translationKey(WorldContextManager.formatPlayerError(1, "v1")));
        assertEquals("graffiti.chat.error.unauthorized", translationKey(WorldContextManager.formatPlayerError(2, "")));
        assertEquals("graffiti.chat.error.not_whitelisted", translationKey(WorldContextManager.formatPlayerError(3, "")));
        assertEquals("graffiti.chat.error.unknown_server", translationKey(WorldContextManager.formatPlayerError(4, "")));
        assertEquals("graffiti.chat.error.no_world_context", translationKey(WorldContextManager.formatPlayerError(5, "")));
        assertEquals("graffiti.chat.error.rate_limited", translationKey(WorldContextManager.formatPlayerError(6, "")));

        assertEquals("graffiti.chat.error.limit_surface",
                translationKey(WorldContextManager.formatPlayerError(7, "per-surface layer limit exceeded")));
        assertEquals("graffiti.chat.error.limit_drawings",
                translationKey(WorldContextManager.formatPlayerError(7, "player drawing limit reached")));
        assertEquals("graffiti.chat.error.limit_texels",
                translationKey(WorldContextManager.formatPlayerError(7, "texel budget exceeded")));
        assertEquals("graffiti.chat.error.limit_exceeded",
                translationKey(WorldContextManager.formatPlayerError(7, "other limit")));

        assertEquals("graffiti.chat.error.invalid_payload", translationKey(WorldContextManager.formatPlayerError(8, "")));
        assertEquals("graffiti.chat.error.internal", translationKey(WorldContextManager.formatPlayerError(9, "")));
        assertEquals("graffiti.chat.error.forbidden", translationKey(WorldContextManager.formatPlayerError(10, "")));
        assertEquals("graffiti.chat.error.not_found", translationKey(WorldContextManager.formatPlayerError(11, "")));
    }

    @Test
    void formatPlayerErrorHandlesUnknownCodeAndNullMessage() {
        MutableComponent unknown = WorldContextManager.formatPlayerError(99, "custom error");
        TranslatableContents contents = assertInstanceOf(TranslatableContents.class, unknown.getContents());
        assertEquals("graffiti.chat.error.generic", contents.getKey());
        assertArrayEquals(new Object[]{"custom error"}, contents.getArgs());

        MutableComponent nullMsg = WorldContextManager.formatPlayerError(99, null);
        TranslatableContents nullContents = assertInstanceOf(TranslatableContents.class, nullMsg.getContents());
        assertEquals("graffiti.chat.error.generic", nullContents.getKey());
        assertArrayEquals(new Object[]{""}, nullContents.getArgs());
    }

    @Test
    void handlesServerErrorPendingCleanupAndDeleteAckSafely() {
        GraffitiConfig cfg = GraffitiConfig.loadOrCreate(tempDir.resolve("cfg.json"));
        GraffitiWorldStore store = new GraffitiWorldStore();
        WorldContextManager mgr = new WorldContextManager(cfg, "0.1.0-test", store);

        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        GraffitiLayerData layer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(1, 64, 1), 1, 2, qv, 16, 16, 123L, px, 1L);

        // CreateAck links drawingId -> DeleteAck removes even before UpdatePush arrives.
        store.addPendingUpload(101, List.of(layer));
        mgr.onCreateAck(101, new GraffitiProtocol.CreateAck(555L, 10L, 1000L));
        assertEquals(1, store.getRenderSnapshot().layers().size());
        mgr.onDeleteAck(102, 555L);
        assertEquals(0, store.getRenderSnapshot().layers().size());

        // Server error removes matching pending upload and records error code cleanly.
        store.addPendingUpload(103, List.of(layer));
        mgr.onServerError(103, 4, "server is not registered in mirrors.json");
        assertEquals(0, store.getRenderSnapshot().layers().size());
        assertEquals(4, mgr.getLastServerErrorCode());

        // Background subscribe/fingerprint rate limits must not break state.
        mgr.onServerError(104, 6, "too many subscribe requests (rate limit)");
        assertEquals(6, mgr.getLastServerErrorCode());
        assertTrue(mgr.snapshot().lastServerError().contains("[6]"));
    }
}
