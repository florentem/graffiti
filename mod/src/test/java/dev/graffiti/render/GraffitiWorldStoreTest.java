package dev.graffiti.render;

import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.raycast.RayTriangleMath;
import net.minecraft.core.BlockPos;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiWorldStoreTest {
    @Test
    void managesSnapshotUpdatePushAndPendingUploadTransitionWithoutDuplicates() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        GraffitiLayerData localLayer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(5, 64, 5), 2, 2, qv, 16, 16, 123L, px, 1L);

        // Оптимистически добавляем pending-рисунок при отправке Create.
        store.addPendingUpload(11, List.of(localLayer));
        assertEquals(1, store.collectRenderableLayers().size());

        // Получаем CreateAck (seq=7), затем UpdatePush с тем же seq=7 -> pending плавно заменяется серверным слоем!
        store.markUploadAcked(11, 7L);
        store.applyUpdatePush(List.of(new GraffitiProtocol.WireLayer(
                55L, 7L, UUID.randomUUID(), "Alex", 1000L,
                5, 64, 5, 2, 2, qv, 1, 16, 16, 123L, px)));

        List<GraffitiWorldStore.RenderableLayer> rendered = store.collectRenderableLayers();
        assertEquals(1, rendered.size());
        assertEquals(55L, rendered.get(0).data().drawingId());
        assertEquals(0, rendered.get(0).stackIndex());

        // Второй рисунок на ту же поверхность получает stackIndex = 1 для смещения слоёв без Z-fighting.
        store.applyUpdatePush(List.of(new GraffitiProtocol.WireLayer(
                56L, 8L, UUID.randomUUID(), "Steve", 2000L,
                5, 64, 5, 2, 2, qv, 1, 16, 16, 123L, px)));
        List<GraffitiWorldStore.RenderableLayer> twoLayers = store.collectRenderableLayers();
        assertEquals(2, twoLayers.size());
        assertEquals(0, twoLayers.get(0).stackIndex());
        assertEquals(1, twoLayers.get(1).stackIndex());
    }

    @Test
    void removePendingUploadClearsRejectedCreateImmediately() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[4 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        GraffitiLayerData fenceLayer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(1, 64, 1), 0, 2, qv, 4, 16, 123L, px, 1L);

        store.addPendingUpload(42, List.of(fenceLayer));
        assertEquals(1, store.collectRenderableLayers().size());

        store.removePendingUpload(42);
        assertEquals(0, store.collectRenderableLayers().size());
    }

    @Test
    void isolatesPreviewedLayerHidingOthersAndRestoresAllOnNewLayer() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        store.applyUpdatePush(List.of(
                new GraffitiProtocol.WireLayer(10L, 1L, UUID.randomUUID(), "Steve", 100L, 5, 64, 5, 2, 2, qv, 1, 16, 16, 1L, px),
                new GraffitiProtocol.WireLayer(20L, 2L, UUID.randomUUID(), "Alex", 200L, 8, 64, 8, 2, 2, qv, 1, 16, 16, 1L, px),
                new GraffitiProtocol.WireLayer(30L, 3L, UUID.randomUUID(), "Admin", 300L, 12, 64, 12, 2, 2, qv, 1, 16, 16, 1L, px)
        ));

        // При выборе старого слоя (drawingId=10) остальные слои исчезают, даже если не перекрываются.
        store.setPreviewTarget(new GraffitiWorldStore.PreviewTarget(false, 10L));
        List<GraffitiWorldStore.RenderableLayer> isolated = store.collectRenderableLayers();
        assertEquals(1, isolated.size());
        assertEquals(10L, isolated.get(0).data().drawingId());
        assertEquals(0, isolated.get(0).stackIndex());

        // Переключение обратно на «Новый слой» (previewTarget = null) снова показывает все слои.
        store.setPreviewTarget(null);
        List<GraffitiWorldStore.RenderableLayer> all = store.collectRenderableLayers();
        assertEquals(3, all.size());

        // Удаление во время превью удаляет весь рисунок и автоматически возвращает отображение оставшихся слоёв.
        store.setPreviewTarget(new GraffitiWorldStore.PreviewTarget(false, 10L));
        assertTrue(store.removeServerDrawing(10L));
        assertNull(store.getPreviewTarget());
        assertEquals(2, store.collectRenderableLayers().size());

        // Одиночный режим: изоляция локального слоя, добавление с именем автора и удаление.
        GraffitiLayerData local1 = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(1, 64, 1), 0, 2, qv, 16, 16, 1L, px, 1L);
        GraffitiLayerData local2 = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(2, 64, 2), 0, 2, qv, 16, 16, 1L, px, 2L);
        store.addLocalStandaloneDrawing(List.of(local1), "PlayerOne");
        store.addLocalStandaloneDrawing(List.of(local2), "PlayerTwo");
        List<GraffitiWorldStore.DrawingSummary> localSummaries = store.getDrawingSummaries(false, true);
        assertEquals(2, localSummaries.size());
        assertEquals("PlayerOne", localSummaries.get(0).authorName());
        store.setPreviewTarget(new GraffitiWorldStore.PreviewTarget(true, localSummaries.get(0).drawingId()));
        List<GraffitiWorldStore.RenderableLayer> localIsolated = store.collectRenderableLayers();
        assertEquals(1, localIsolated.size());
        assertEquals(localSummaries.get(0).drawingId(), localIsolated.get(0).data().drawingId());

        assertTrue(store.removeLocalStandaloneDrawing(localSummaries.get(0).drawingId()));
        assertNull(store.getPreviewTarget());
        assertTrue(store.removeLocalStandaloneDrawing(localSummaries.get(1).drawingId()));
        assertTrue(store.getDrawingSummaries(false, true).isEmpty());
    }

    @Test
    void cachesRenderSnapshotUntilStateChangesAndPrunesAckedPendingOnSnapshotBatch() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        GraffitiLayerData localLayer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(5, 64, 5), 2, 2, qv, 16, 16, 123L, px, 1L);

        store.addPendingUpload(21, List.of(localLayer));
        GraffitiWorldStore.RenderSnapshot snap1 = store.getRenderSnapshot();
        GraffitiWorldStore.RenderSnapshot snap2 = store.getRenderSnapshot();
        assertEquals(snap1.snapshotVersion(), snap2.snapshotVersion());
        assertSame(snap1.layers(), snap2.layers());

        // When SnapshotBatch arrives containing acked seq=9, pending upload must be pruned without duplicate layers.
        store.markUploadAcked(21, 9L);
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(
                new GraffitiProtocol.WireLayer(
                        77L, 9L, UUID.randomUUID(), "Alex", 1000L,
                        5, 64, 5, 2, 2, qv, 1, 16, 16, 123L, px))));

        GraffitiWorldStore.RenderSnapshot snap3 = store.getRenderSnapshot();
        assertTrue(snap3.snapshotVersion() > snap1.snapshotVersion());
        assertEquals(1, snap3.layers().size());
        assertEquals(77L, snap3.layers().get(0).data().drawingId());
    }

    @Test
    void removeServerDrawingAlsoPrunesAckedPendingUploadBeforeUpdatePush() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        GraffitiLayerData localLayer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(2, 64, 2), 1, 2, qv, 16, 16, 123L, px, 1L);

        store.addPendingUpload(31, List.of(localLayer));
        assertEquals(1, store.getRenderSnapshot().layers().size());

        store.markUploadAcked(31, 88L, 12L);
        store.removeServerDrawing(88L);
        assertEquals(0, store.getRenderSnapshot().layers().size());
    }

    @Test
    void repeatedSnapshotKeepsKnownServerLayersAndStableSnapshotVersion() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        GraffitiProtocol.WireLayer a = new GraffitiProtocol.WireLayer(
                55L, 7L, UUID.randomUUID(), "Alex", 1000L, 5, 64, 5, 2, 2, qv, 1, 16, 16, 123L, px);
        GraffitiProtocol.WireLayer b = new GraffitiProtocol.WireLayer(
                56L, 8L, UUID.randomUUID(), "Steve", 2000L, 6, 64, 5, 2, 2, qv, 1, 16, 16, 123L, px);

        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(a)));
        GraffitiWorldStore.RenderSnapshot snap1 = store.getRenderSnapshot();
        GraffitiLayerData first = snap1.layers().get(0).data();

        // Identical repeat snapshot must not churn snapshotVersion or recreate layer revision.
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(a)));
        GraffitiWorldStore.RenderSnapshot snapSame = store.getRenderSnapshot();
        assertEquals(snap1.snapshotVersion(), snapSame.snapshotVersion());
        assertSame(first, snapSame.layers().get(0).data());

        // Adding another layer keeps existing layer object & revision unchanged.
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(a, b)));
        List<GraffitiWorldStore.RenderableLayer> after = store.collectRenderableLayers();
        assertEquals(2, after.size());
        assertSame(first, after.get(0).data());
        assertEquals(first.revision(), after.get(0).data().revision());
        assertEquals(56L, after.get(1).data().drawingId());

        // Layer absent from new snapshot is removed cleanly.
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(b)));
        assertEquals(1, store.collectRenderableLayers().size());
        assertEquals(56L, store.collectRenderableLayers().get(0).data().drawingId());
    }

    @Test
    void tracksAuthorUuidOwnershipForSelfDeletionAndLocalDrawings() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);

        UUID alexUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID steveUuid = UUID.fromString("22222222-2222-2222-2222-222222222222");

        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(
                new GraffitiProtocol.WireLayer(101L, 1L, alexUuid, "AlexOldName", 1000L, 1, 64, 1, 0, 2, qv, 1, 16, 16, 1L, px),
                new GraffitiProtocol.WireLayer(102L, 2L, steveUuid, "Steve", 2000L, 2, 64, 1, 0, 2, qv, 1, 16, 16, 1L, px)
        )));

        // Ownership matches by UUID even if display name changed.
        assertTrue(store.isServerDrawingOwnedBy(101L, alexUuid, "AlexNewName"));
        assertFalse(store.isServerDrawingOwnedBy(102L, alexUuid, "AlexNewName"));
        assertFalse(store.isServerDrawingOwnedBy(999L, alexUuid, "AlexNewName"));

        List<GraffitiWorldStore.DrawingSummary> summaries = store.getDrawingSummaries(true, false);
        assertEquals(2, summaries.size());
        assertTrue(summaries.get(0).isOwnedBy(alexUuid, "AlexNewName"));
        assertFalse(summaries.get(1).isOwnedBy(alexUuid, "AlexNewName"));

        assertFalse(store.hasLocalDrawings());
        GraffitiLayerData localLayer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(3, 64, 3), 0, 2, qv, 16, 16, 1L, px, 1L);
        store.addLocalStandaloneDrawing(List.of(localLayer), "Alex");
        assertTrue(store.hasLocalDrawings());
    }

    @Test
    void eyedropperSamplesTopVisibleOpaqueLayerRespectingPreviewAndBlockHash() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0), new Vector3f(1, 0, 0), new Vector3f(0, 0, 0), new Vector3f(0, 1, 0));
        int red = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        int blue = MapArtPalette.argb(12, MapArtPalette.Tone.LOW);
        int[] bottom = new int[4];
        java.util.Arrays.fill(bottom, red);
        int[] top = new int[4];
        top[1] = blue; // верхний слой закрашен только в правом верхнем текселе
        store.applyUpdatePush(List.of(
                new GraffitiProtocol.WireLayer(1L, 1L, UUID.randomUUID(), "A", 1L, 5, 64, 5, 2, 2, qv, 1, 2, 2, 123L, bottom),
                new GraffitiProtocol.WireLayer(2L, 2L, UUID.randomUUID(), "B", 2L, 5, 64, 5, 2, 2, qv, 1, 2, 2, 123L, top)));
        BlockPos pos = new BlockPos(5, 64, 5);

        assertEquals(blue, store.sampleTopVisibleColor(pos, 2, 0.75, 0.25, 123L));
        assertEquals(red, store.sampleTopVisibleColor(pos, 2, 0.25, 0.25, 123L), "сквозь прозрачный верх виден нижний");
        assertNull(store.sampleTopVisibleColor(pos, 2, 0.75, 0.25, 999L), "слои от другого состояния блока не видны");
        assertNull(store.sampleTopVisibleColor(pos, 3, 0.75, 0.25, 123L));

        store.setPreviewTarget(new GraffitiWorldStore.PreviewTarget(false, 1L));
        assertEquals(red, store.sampleTopVisibleColor(pos, 2, 0.75, 0.25, 123L), "в просмотре виден только выбранный слой");
    }

    @Test
    void editHidesOldVersionAndSwapsWithoutGapOrStaleSnapshotPixels() {
        GraffitiWorldStore store = new GraffitiWorldStore();
        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0), new Vector3f(1, 0, 0), new Vector3f(0, 0, 0), new Vector3f(0, 1, 0));
        int red = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        int blue = MapArtPalette.argb(12, MapArtPalette.Tone.LOW);
        int[] oldPx = new int[4];
        java.util.Arrays.fill(oldPx, red);
        int[] newPx = new int[4];
        java.util.Arrays.fill(newPx, blue);
        UUID author = UUID.randomUUID();
        GraffitiProtocol.WireLayer oldLayer =
                new GraffitiProtocol.WireLayer(5L, 3L, author, "A", 1L, 5, 64, 5, 2, 2, qv, 1, 2, 2, 123L, oldPx);
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(oldLayer)));
        GraffitiWorldStore.PreviewTarget target = new GraffitiWorldStore.PreviewTarget(false, 5L);
        assertTrue(store.isDrawingOwnedBy(target, author, "A"));
        assertFalse(store.isDrawingOwnedBy(target, UUID.randomUUID(), "Admin"));

        // Правка: старая версия скрыта, новая показана как ожидающая.
        store.setHiddenTarget(target);
        assertTrue(store.collectRenderableLayers().isEmpty());
        GraffitiLayerData edited = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(5, 64, 5), 2, 2, qv, 2, 2, 123L, newPx, 1L);
        store.addPendingUpload(77, List.of(edited));
        store.markUploadAcked(77, -1L, 3L);

        // DeletePush старой версии не снимает ожидающую новую и снимает скрытие.
        store.removeServerDrawing(5L);
        assertNull(store.getHiddenTarget());
        assertEquals(1, store.collectRenderableLayers().size());

        GraffitiProtocol.WireLayer newLayer =
                new GraffitiProtocol.WireLayer(5L, 3L, author, "A", 1L, 5, 64, 5, 2, 2, qv, 1, 2, 2, 123L, newPx);
        store.applyUpdatePush(List.of(newLayer));
        List<GraffitiWorldStore.RenderableLayer> after = store.collectRenderableLayers();
        assertEquals(1, after.size());
        assertEquals(5L, after.get(0).data().drawingId());
        assertEquals(blue, after.get(0).data().pixelsArgb()[0]);

        // Снимок с тем же ключом, но другими пикселями не переиспользует известный объект.
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(oldLayer)));
        assertEquals(red, store.collectRenderableLayers().get(0).data().pixelsArgb()[0]);

        // applyUpdatePush replaces same cacheKey when edited instead of dropping update.
        store.applyUpdatePush(List.of(newLayer));
        assertEquals(blue, store.collectRenderableLayers().get(0).data().pixelsArgb()[0]);

        // Invalid SnapshotBatch indices are safely ignored without clobbering existing layers.
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(-1, 1, List.of()));
        store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(5, 2, List.of()));
        assertEquals(1, store.collectRenderableLayers().size());

        // Deleting local drawing also clears its active hiddenTarget.
        GraffitiLayerData local = GraffitiLayerData.fromQuadVerts48(
                "local:1", 1L, 1L, "", new BlockPos(1, 64, 1), 0, 2, qv, 2, 2, 1L, oldPx, 1L);
        store.addLocalStandaloneDrawing(List.of(local));
        long localId = store.getDrawingSummaries(false, true).get(0).drawingId();
        store.setHiddenTarget(new GraffitiWorldStore.PreviewTarget(true, localId));
        assertTrue(store.removeLocalStandaloneDrawing(localId));
        assertNull(store.getHiddenTarget());
    }
}
