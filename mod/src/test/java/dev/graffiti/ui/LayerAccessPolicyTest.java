package dev.graffiti.ui;

import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.raycast.RayTriangleMath;
import dev.graffiti.render.GraffitiWorldStore;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LayerAccessPolicyTest {
    @Test
    void onlinePlayersSeeAllSyncedAuthorsAndIsolatePreviewTargetWithoutDeleteRights() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        UUID alexUuid = UUID.randomUUID();
        UUID steveUuid = UUID.randomUUID();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(
                new GraffitiProtocol.WireLayer(101L, 1L, alexUuid, "Alex", 1000L, 1, 64, 1, 0, 2, qv, 1, 16, 16, 1L, px),
                new GraffitiProtocol.WireLayer(102L, 2L, steveUuid, "Steve", 2000L, 1, 64, 1, 0, 2, qv, 1, 16, 16, 1L, px)
        )));

        List<GraffitiWorldStore.DrawingSummary> candidates = GraffitiDrawingScreen.collectZoneCandidates(store, true);
        assertEquals(2, candidates.size());
        assertEquals("Alex", candidates.get(0).authorName());
        assertEquals("Steve", candidates.get(1).authorName());

        // Изолированный предпросмотр чужого рисунка скрывает остальные слои.
        store.setPreviewTarget(new GraffitiWorldStore.PreviewTarget(false, 102L));
        List<GraffitiWorldStore.RenderableLayer> isolated = store.collectRenderableLayers();
        assertEquals(1, isolated.size());
        assertEquals(102L, isolated.get(0).data().drawingId());
        assertEquals("Steve", isolated.get(0).data().authorName());

        // Права удаления: свой, локальный или админ — можно; чужой серверный не-админу — нельзя.
        assertTrue(GraffitiDrawingScreen.canDeleteLayer(false, false, true));
        assertTrue(GraffitiDrawingScreen.canDeleteLayer(false, true, false));
        assertTrue(GraffitiDrawingScreen.canDeleteLayer(true, false, false));
        assertFalse(GraffitiDrawingScreen.canDeleteLayer(false, false, false));
    }
}
