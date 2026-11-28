package dev.graffiti.render;

import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.projection.SurfaceKey;
import dev.graffiti.projection.SurfaceProjectionCanvas;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Хранилище активных 3D-слоёв граффити для отрисовки в мире и синхронизации с сервером:
 * - activeLiveCanvas: живые мазки во время рисования (рендерятся поверх сразу на 3D-гранях);
 * - pendingUploads: оптимистический локальный предпросмотр отправленных рисунков до ответа UpdatePush;
 * - localStandaloneDrawings: рисунки одиночной игры / локального режима;
 * - serverLayers: слои, полученные от Go-сервера через MsgSnapshot и MsgUpdatePush.
 */
public final class GraffitiWorldStore {
    public record RenderableLayer(GraffitiLayerData data, int stackIndex) {
    }

    public record PreviewTarget(boolean local, long drawingId) {
    }

    public record DrawingSummary(
            boolean local,
            long drawingId,
            long seq,
            String authorName,
            List<GraffitiLayerData> layers) {
    }

    private static final int MAX_LAYERS_PER_SURFACE = 8;

    private SurfaceProjectionCanvas activeLiveCanvas;
    private PreviewTarget previewTarget;
    private final List<GraffitiLayerData> localStandaloneDrawings = new ArrayList<>();

    private record PendingUpload(int requestId, long ackedSeq, List<GraffitiLayerData> layers) {
    }

    private final List<PendingUpload> pendingUploads = new ArrayList<>();
    private final List<GraffitiLayerData> serverLayers = new ArrayList<>();
    private final Map<Integer, List<GraffitiLayerData>> incomingSnapshotBatches = new HashMap<>();
    private int expectedSnapshotBatches = 0;

    private long offlineDrawingSeq = 1L;
    private long serverRevisionSeq = 1L;
    private long storeVersion = 1L;

    public synchronized void setActiveLiveCanvas(SurfaceProjectionCanvas canvas) {
        this.activeLiveCanvas = canvas;
    }

    public synchronized void clearActiveLiveCanvasIfSame(SurfaceProjectionCanvas canvas) {
        if (this.activeLiveCanvas == canvas) {
            this.activeLiveCanvas = null;
        }
    }

    public synchronized void setPreviewTarget(PreviewTarget target) {
        this.previewTarget = target;
    }

    public synchronized PreviewTarget getPreviewTarget() {
        return previewTarget;
    }

    public synchronized long getStoreVersion() {
        return storeVersion;
    }

    public synchronized void addLocalStandaloneDrawing(List<GraffitiLayerData> layers) {
        addLocalStandaloneDrawing(layers, "local");
    }

    public synchronized void addLocalStandaloneDrawing(List<GraffitiLayerData> layers, String authorName) {
        if (layers == null || layers.isEmpty()) {
            return;
        }
        String resolvedAuthor = (authorName == null || authorName.isBlank()) ? "local" : authorName;
        long id = offlineDrawingSeq++;
        for (GraffitiLayerData l : layers) {
            long rev = serverRevisionSeq++;
            localStandaloneDrawings.add(new GraffitiLayerData(
                    "local:" + id + ":" + l.blockPos().asLong() + ":" + l.surfaceId(),
                    id,
                    id,
                    resolvedAuthor,
                    l.blockPos(),
                    l.surfaceId(),
                    l.face(),
                    l.p0(),
                    l.p1(),
                    l.p2(),
                    l.p3(),
                    l.normal(),
                    l.width(),
                    l.height(),
                    l.blockHash(),
                    l.pixelsArgb(),
                    rev));
        }
        storeVersion++;
    }

    public synchronized boolean removeLocalStandaloneDrawing(long drawingId) {
        boolean removed = localStandaloneDrawings.removeIf(l -> l.drawingId() == drawingId);
        if (previewTarget != null && previewTarget.local() && previewTarget.drawingId() == drawingId) {
            previewTarget = null;
        }
        if (removed) {
            storeVersion++;
        }
        return removed;
    }

    public synchronized boolean removeServerDrawing(long drawingId) {
        boolean removed = serverLayers.removeIf(l -> l.drawingId() == drawingId);
        if (previewTarget != null && !previewTarget.local() && previewTarget.drawingId() == drawingId) {
            previewTarget = null;
        }
        if (removed) {
            storeVersion++;
        }
        return removed;
    }

    public synchronized void addPendingUpload(int requestId, List<GraffitiLayerData> layers) {
        if (layers == null || layers.isEmpty()) {
            return;
        }
        List<GraffitiLayerData> tagged = new ArrayList<>(layers.size());
        for (GraffitiLayerData l : layers) {
            long rev = serverRevisionSeq++;
            tagged.add(new GraffitiLayerData(
                    "pending:" + requestId + ":" + l.blockPos().asLong() + ":" + l.surfaceId(),
                    requestId,
                    Long.MAX_VALUE / 2 + requestId,
                    "pending",
                    l.blockPos(),
                    l.surfaceId(),
                    l.face(),
                    l.p0(),
                    l.p1(),
                    l.p2(),
                    l.p3(),
                    l.normal(),
                    l.width(),
                    l.height(),
                    l.blockHash(),
                    l.pixelsArgb(),
                    rev));
        }
        pendingUploads.add(new PendingUpload(requestId, -1L, tagged));
    }

    public synchronized void markUploadAcked(int requestId, long seq) {
        for (int i = 0; i < pendingUploads.size(); i++) {
            PendingUpload p = pendingUploads.get(i);
            if (p.requestId() == requestId) {
                pendingUploads.set(i, new PendingUpload(p.requestId(), seq, p.layers()));
                return;
            }
        }
    }

    public synchronized void removePendingUpload(int requestId) {
        if (requestId <= 0) {
            return;
        }
        pendingUploads.removeIf(p -> p.requestId() == requestId);
    }

    public synchronized void applySnapshotBatch(GraffitiProtocol.SnapshotBatch batch) {
        if (batch.batchTotal() <= 0) {
            return;
        }
        if (batch.batchIndex() == 0) {
            incomingSnapshotBatches.clear();
            expectedSnapshotBatches = batch.batchTotal();
        }
        if (expectedSnapshotBatches != batch.batchTotal()) {
            incomingSnapshotBatches.clear();
            expectedSnapshotBatches = batch.batchTotal();
        }

        // Серверный слой с тем же ключом неизменяем (рисунки только создаются и удаляются целиком),
        // поэтому известный экземпляр переиспользуется: та же ревизия — нет перезаливки атласа и пересборки склеек.
        Map<String, GraffitiLayerData> known = new HashMap<>(serverLayers.size() * 2);
        for (GraffitiLayerData existing : serverLayers) {
            known.put(existing.cacheKey(), existing);
        }
        List<GraffitiLayerData> converted = new ArrayList<>(batch.layers().size());
        for (GraffitiProtocol.WireLayer wl : batch.layers()) {
            GraffitiLayerData existing = known.get(serverCacheKey(wl));
            converted.add(existing != null ? existing : fromWireLayer(wl));
        }
        incomingSnapshotBatches.put(batch.batchIndex(), converted);

        if (incomingSnapshotBatches.size() >= expectedSnapshotBatches) {
            Map<String, GraffitiLayerData> dedup = new LinkedHashMap<>();
            for (int b = 0; b < expectedSnapshotBatches; b++) {
                List<GraffitiLayerData> part = incomingSnapshotBatches.get(b);
                if (part == null) {
                    continue;
                }
                for (GraffitiLayerData item : part) {
                    dedup.put(item.cacheKey(), item);
                }
            }
            serverLayers.clear();
            serverLayers.addAll(dedup.values());
            serverLayers.sort(Comparator.comparingLong(GraffitiLayerData::seq));
            incomingSnapshotBatches.clear();
            storeVersion++;
        }
    }

    public synchronized void applyUpdatePush(List<GraffitiProtocol.WireLayer> pushed) {
        if (pushed == null || pushed.isEmpty()) {
            return;
        }
        boolean added = false;
        for (GraffitiProtocol.WireLayer wl : pushed) {
            GraffitiLayerData layer = fromWireLayer(wl);
            boolean exists = false;
            for (GraffitiLayerData existing : serverLayers) {
                if (existing.cacheKey().equals(layer.cacheKey())) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                serverLayers.add(layer);
                added = true;
            }
        }
        serverLayers.sort(Comparator.comparingLong(GraffitiLayerData::seq));
        if (added) {
            storeVersion++;
        }

        // Удаляем временные pending-слои, чей seq уже пришёл от сервера в UpdatePush.
        Iterator<PendingUpload> it = pendingUploads.iterator();
        while (it.hasNext()) {
            PendingUpload p = it.next();
            if (p.ackedSeq() >= 0) {
                for (GraffitiProtocol.WireLayer wl : pushed) {
                    if (wl.seq() == p.ackedSeq()) {
                        it.remove();
                        break;
                    }
                }
            }
        }
    }

    public synchronized void clearServerAndPending() {
        serverLayers.clear();
        pendingUploads.clear();
        incomingSnapshotBatches.clear();
        expectedSnapshotBatches = 0;
        if (previewTarget != null && !previewTarget.local()) {
            previewTarget = null;
        }
        storeVersion++;
    }

    public synchronized void clearAll() {
        activeLiveCanvas = null;
        previewTarget = null;
        localStandaloneDrawings.clear();
        clearServerAndPending();
    }

    public synchronized List<DrawingSummary> getDrawingSummaries(boolean includeServer, boolean includeLocal) {
        List<DrawingSummary> out = new ArrayList<>();
        if (includeServer) {
            appendDrawingSummaries(out, serverLayers, false);
        }
        if (includeLocal) {
            appendDrawingSummaries(out, localStandaloneDrawings, true);
        }
        out.sort(Comparator.comparingLong(DrawingSummary::seq));
        return out;
    }

    private static void appendDrawingSummaries(
            List<DrawingSummary> out,
            List<GraffitiLayerData> source,
            boolean local) {
        if (source.isEmpty()) {
            return;
        }
        Map<Long, List<GraffitiLayerData>> grouped = new LinkedHashMap<>();
        for (GraffitiLayerData d : source) {
            grouped.computeIfAbsent(d.drawingId(), k -> new ArrayList<>()).add(d);
        }
        for (Map.Entry<Long, List<GraffitiLayerData>> entry : grouped.entrySet()) {
            List<GraffitiLayerData> layers = entry.getValue();
            GraffitiLayerData first = layers.get(0);
            out.add(new DrawingSummary(
                    local,
                    entry.getKey(),
                    first.seq(),
                    first.authorName(),
                    List.copyOf(layers)));
        }
    }

    /**
     * Собирает упорядоченный по глубине стека список слоёв для отрисовки в мире.
     * Если выбран сохранённый слой для предпросмотра, отображаются только его поверхности (остальные скрываются).
     */
    public synchronized List<RenderableLayer> collectRenderableLayers() {
        if (previewTarget != null) {
            List<GraffitiLayerData> source = previewTarget.local() ? localStandaloneDrawings : serverLayers;
            List<RenderableLayer> isolated = new ArrayList<>();
            for (GraffitiLayerData d : source) {
                if (d.drawingId() == previewTarget.drawingId()) {
                    isolated.add(new RenderableLayer(d, 0));
                }
            }
            return isolated;
        }

        List<GraffitiLayerData> combined = new ArrayList<>(
                serverLayers.size() + pendingUploads.size() * 4 + localStandaloneDrawings.size() + 32);
        combined.addAll(serverLayers);
        for (PendingUpload pu : pendingUploads) {
            combined.addAll(pu.layers());
        }
        combined.addAll(localStandaloneDrawings);
        if (activeLiveCanvas != null) {
            combined.addAll(activeLiveCanvas.exportPaintedLayers());
        }
        if (combined.isEmpty()) {
            return List.of();
        }

        Map<SurfaceKey, Integer> perSurfaceCount = new HashMap<>();
        List<RenderableLayer> out = new ArrayList<>(combined.size());
        for (GraffitiLayerData d : combined) {
            SurfaceKey key = SurfaceKey.of(d.blockPos(), d.surfaceId());
            int stackIdx = perSurfaceCount.getOrDefault(key, 0);
            int clampedStack = Math.min(MAX_LAYERS_PER_SURFACE - 1, stackIdx);
            perSurfaceCount.put(key, stackIdx + 1);
            out.add(new RenderableLayer(d, clampedStack));
        }
        return out;
    }

    private static String serverCacheKey(GraffitiProtocol.WireLayer wl) {
        return "srv:" + wl.drawingId() + ":" + BlockPos.asLong(wl.blockX(), wl.blockY(), wl.blockZ()) + ":" + wl.surfaceId();
    }

    private GraffitiLayerData fromWireLayer(GraffitiProtocol.WireLayer wl) {
        BlockPos pos = new BlockPos(wl.blockX(), wl.blockY(), wl.blockZ());
        return GraffitiLayerData.fromQuadVerts48(
                serverCacheKey(wl),
                wl.drawingId(),
                wl.seq(),
                wl.authorName(),
                pos,
                wl.surfaceId(),
                wl.face(),
                wl.quadVerts48(),
                wl.width(),
                wl.height(),
                wl.blockHash(),
                wl.pixelsArgb(),
                serverRevisionSeq++);
    }
}
