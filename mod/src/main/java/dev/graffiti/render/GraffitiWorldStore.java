package dev.graffiti.render;

import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.projection.SurfaceKey;
import dev.graffiti.projection.SurfaceProjectionCanvas;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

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

    public record RenderSnapshot(long snapshotVersion, List<RenderableLayer> layers) {
    }

    public record PreviewTarget(boolean local, long drawingId) {
    }

    public record DrawingSummary(
            boolean local,
            long drawingId,
            long seq,
            UUID authorUuid,
            String authorName,
            List<GraffitiLayerData> layers) {
        public DrawingSummary(
                boolean local,
                long drawingId,
                long seq,
                String authorName,
                List<GraffitiLayerData> layers) {
            this(local, drawingId, seq, null, authorName, layers);
        }

        public boolean isOwnedBy(UUID playerUuid, String playerName) {
            if (local) {
                return true;
            }
            if (authorUuid != null) {
                return playerUuid != null && playerUuid.equals(authorUuid);
            }
            return playerName != null && !playerName.isBlank()
                    && authorName != null && authorName.equalsIgnoreCase(playerName);
        }
    }

    private static final int MAX_LAYERS_PER_SURFACE = 8;
    private static final int MAX_SNAPSHOT_BATCHES = 1024;
    private static final int MAX_SERVER_LAYERS = 32768;
    private static final long PENDING_ACK_RETENTION_MS = 10_000L;
    private static final long PENDING_UNACKED_TTL_MS = 60_000L;

    private SurfaceProjectionCanvas activeLiveCanvas;
    private PreviewTarget previewTarget;
    /** Рисунок, который сейчас редактируется: его прежняя версия не рисуется, чтобы не двоиться с холстом. */
    private PreviewTarget hiddenTarget;
    private final List<GraffitiLayerData> localStandaloneDrawings = new ArrayList<>();

    private record PendingUpload(
            int requestId,
            long ackedDrawingId,
            long ackedSeq,
            long createdAtMs,
            long ackedAtMs,
            List<GraffitiLayerData> layers) {
    }

    private final List<PendingUpload> pendingUploads = new ArrayList<>();
    private final List<GraffitiLayerData> serverLayers = new ArrayList<>();
    private final Map<Integer, List<GraffitiLayerData>> incomingSnapshotBatches = new HashMap<>();
    private int expectedSnapshotBatches = 0;

    private long offlineDrawingSeq = 1L;
    private long serverRevisionSeq = 1L;
    private long storeVersion = 1L;
    private long renderVersion = 1L;
    private long staticStateVersion = 1L;

    private long cachedStaticStateVersion = -1L;
    private List<RenderableLayer> cachedStaticLayers = List.of();
    private Map<SurfaceKey, Integer> cachedStaticSurfaceCounts = Map.of();

    private long cachedRenderVersion = -1L;
    private SurfaceProjectionCanvas cachedLiveCanvasRef = null;
    private long cachedLiveCanvasVersion = -1L;
    private long snapshotSequence = 0L;
    private RenderSnapshot cachedSnapshot = new RenderSnapshot(0L, List.of());

    public synchronized void setActiveLiveCanvas(SurfaceProjectionCanvas canvas) {
        if (this.activeLiveCanvas != canvas) {
            this.activeLiveCanvas = canvas;
            this.renderVersion++;
        }
    }

    public synchronized void clearActiveLiveCanvasIfSame(SurfaceProjectionCanvas canvas) {
        if (this.activeLiveCanvas == canvas) {
            this.activeLiveCanvas = null;
            this.renderVersion++;
        }
    }

    public synchronized void setPreviewTarget(PreviewTarget target) {
        if (!Objects.equals(this.previewTarget, target)) {
            this.previewTarget = target;
            this.renderVersion++;
        }
    }

    public synchronized void setHiddenTarget(PreviewTarget target) {
        if (!Objects.equals(this.hiddenTarget, target)) {
            this.hiddenTarget = target;
            renderVersion++;
            staticStateVersion++;
        }
    }

    public synchronized PreviewTarget getHiddenTarget() {
        return hiddenTarget;
    }

    /** Слои одного рисунка (серверного или локального) — для загрузки в холст при редактировании. */
    public synchronized List<GraffitiLayerData> getDrawingLayers(PreviewTarget target) {
        if (target == null) {
            return List.of();
        }
        List<GraffitiLayerData> source = target.local() ? localStandaloneDrawings : serverLayers;
        List<GraffitiLayerData> out = new ArrayList<>();
        for (GraffitiLayerData d : source) {
            if (d.drawingId() == target.drawingId()) {
                out.add(d);
            }
        }
        return out;
    }

    /** Свой ли рисунок: локальные — всегда; серверные — по UUID автора (как и проверяет сервер). */
    public synchronized boolean isDrawingOwnedBy(PreviewTarget target, UUID playerUuid, String playerName) {
        if (target == null) {
            return false;
        }
        for (DrawingSummary summary : getDrawingSummaries(!target.local(), target.local())) {
            if (summary.drawingId() == target.drawingId()) {
                return summary.isOwnedBy(playerUuid, playerName);
            }
        }
        return false;
    }

    /** Заменяет слои локального рисунка (правка без сервера); id и место в стеке сохраняются. */
    public synchronized boolean replaceLocalStandaloneDrawing(long drawingId, List<GraffitiLayerData> layers) {
        List<GraffitiLayerData> old = getDrawingLayers(new PreviewTarget(true, drawingId));
        if (old.isEmpty() || layers == null || layers.isEmpty()) {
            return false;
        }
        GraffitiLayerData first = old.get(0);
        int insertAt = localStandaloneDrawings.indexOf(first);
        localStandaloneDrawings.removeIf(l -> l.drawingId() == drawingId);
        List<GraffitiLayerData> replaced = new ArrayList<>(layers.size());
        for (GraffitiLayerData l : layers) {
            replaced.add(new GraffitiLayerData(
                    "local:" + drawingId + ":" + l.blockPos().asLong() + ":" + l.surfaceId(),
                    drawingId, first.seq(), first.authorName(), l.blockPos(), l.surfaceId(), l.face(),
                    l.p0(), l.p1(), l.p2(), l.p3(), l.normal(), l.width(), l.height(), l.blockHash(),
                    l.pixelsArgb(), serverRevisionSeq++));
        }
        localStandaloneDrawings.addAll(Math.max(0, Math.min(insertAt, localStandaloneDrawings.size())), replaced);
        if (hiddenTarget != null && hiddenTarget.local() && hiddenTarget.drawingId() == drawingId) {
            hiddenTarget = null;
        }
        storeVersion++;
        renderVersion++;
        staticStateVersion++;
        return true;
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
        renderVersion++;
        staticStateVersion++;
    }

    public synchronized boolean removeLocalStandaloneDrawing(long drawingId) {
        boolean removed = localStandaloneDrawings.removeIf(l -> l.drawingId() == drawingId);
        if (hiddenTarget != null && hiddenTarget.local() && hiddenTarget.drawingId() == drawingId) {
            hiddenTarget = null;
        }
        if (previewTarget != null && previewTarget.local() && previewTarget.drawingId() == drawingId) {
            previewTarget = null;
        }
        if (removed) {
            storeVersion++;
            renderVersion++;
            staticStateVersion++;
        }
        return removed;
    }

    public synchronized boolean removeServerDrawing(long drawingId) {
        boolean removed = serverLayers.removeIf(l -> l.drawingId() == drawingId);
        if (hiddenTarget != null && !hiddenTarget.local() && hiddenTarget.drawingId() == drawingId) {
            // Прежняя версия снята (правка применена или рисунок удалён) — скрывать больше нечего.
            hiddenTarget = null;
        }
        boolean prunedPending = pendingUploads.removeIf(p -> p.ackedDrawingId() == drawingId);
        if (previewTarget != null && !previewTarget.local() && previewTarget.drawingId() == drawingId) {
            previewTarget = null;
        }
        if (removed || prunedPending) {
            if (removed) {
                storeVersion++;
            }
            renderVersion++;
            staticStateVersion++;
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
        pendingUploads.add(new PendingUpload(requestId, -1L, -1L, System.currentTimeMillis(), -1L, tagged));
        renderVersion++;
        staticStateVersion++;
    }

    public synchronized void markUploadAcked(int requestId, long seq) {
        markUploadAcked(requestId, -1L, seq);
    }

    public synchronized void markUploadAcked(int requestId, long drawingId, long seq) {
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < pendingUploads.size(); i++) {
            PendingUpload p = pendingUploads.get(i);
            if (p.requestId() == requestId) {
                pendingUploads.set(i, new PendingUpload(p.requestId(), drawingId, seq, p.createdAtMs(), nowMs, p.layers()));
                return;
            }
        }
    }

    public synchronized void removePendingUpload(int requestId) {
        if (requestId <= 0) {
            return;
        }
        if (pendingUploads.removeIf(p -> p.requestId() == requestId)) {
            renderVersion++;
            staticStateVersion++;
        }
    }

    public synchronized void applySnapshotBatch(GraffitiProtocol.SnapshotBatch batch) {
        if (batch.batchTotal() <= 0 || batch.batchTotal() > MAX_SNAPSHOT_BATCHES
                || batch.batchIndex() < 0 || batch.batchIndex() >= batch.batchTotal()) {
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

        // Reuse known immutable server layer objects so chunk-border snapshot refreshes keep revisions and atlas uploads intact.
        Map<String, GraffitiLayerData> known = new HashMap<>(serverLayers.size() * 2);
        for (GraffitiLayerData existing : serverLayers) {
            known.put(existing.cacheKey(), existing);
        }
        List<GraffitiLayerData> converted = new ArrayList<>(batch.layers().size());
        for (GraffitiProtocol.WireLayer wl : batch.layers()) {
            GraffitiLayerData existing = known.get(serverCacheKey(wl));
            // Рисунок могли отредактировать: известный объект годится, только если пиксели те же.
            boolean same = existing != null
                    && existing.width() == wl.width() && existing.height() == wl.height()
                    && java.util.Arrays.equals(existing.pixelsArgb(), wl.pixelsArgb());
            converted.add(same ? existing : fromWireLayer(wl));
        }
        incomingSnapshotBatches.put(batch.batchIndex(), converted);

        if (incomingSnapshotBatches.size() >= expectedSnapshotBatches) {
            Map<String, GraffitiLayerData> dedup = new LinkedHashMap<>();
            Set<Long> receivedSeqs = new HashSet<>();
            for (int b = 0; b < expectedSnapshotBatches; b++) {
                List<GraffitiLayerData> part = incomingSnapshotBatches.get(b);
                if (part == null) {
                    continue;
                }
                for (GraffitiLayerData item : part) {
                    if (dedup.size() >= MAX_SERVER_LAYERS && !dedup.containsKey(item.cacheKey())) {
                        continue;
                    }
                    dedup.put(item.cacheKey(), item);
                    receivedSeqs.add(item.seq());
                }
            }
            List<GraffitiLayerData> nextServerLayers = new ArrayList<>(dedup.values());
            nextServerLayers.sort(Comparator.comparingLong(GraffitiLayerData::seq));

            boolean contentChanged = nextServerLayers.size() != serverLayers.size();
            if (!contentChanged) {
                for (int i = 0; i < nextServerLayers.size(); i++) {
                    if (nextServerLayers.get(i) != serverLayers.get(i)) {
                        contentChanged = true;
                        break;
                    }
                }
            }

            serverLayers.clear();
            serverLayers.addAll(nextServerLayers);
            incomingSnapshotBatches.clear();
            long nowMs = System.currentTimeMillis();
            boolean prunedPending = !pendingUploads.isEmpty() && pendingUploads.removeIf(p ->
                    (p.ackedSeq() >= 0 && !receivedSeqs.isEmpty() && receivedSeqs.contains(p.ackedSeq()))
                            || (p.ackedSeq() >= 0 && p.ackedAtMs() > 0 && (nowMs - p.ackedAtMs()) > PENDING_ACK_RETENTION_MS)
                            || (p.ackedSeq() < 0 && (nowMs - p.createdAtMs()) > PENDING_UNACKED_TTL_MS));
            if (contentChanged || prunedPending) {
                storeVersion++;
                renderVersion++;
                staticStateVersion++;
            }
        }
    }

    public synchronized void applyUpdatePush(List<GraffitiProtocol.WireLayer> pushed) {
        if (pushed == null || pushed.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (GraffitiProtocol.WireLayer wl : pushed) {
            GraffitiLayerData layer = fromWireLayer(wl);
            int matchIdx = -1;
            for (int i = 0; i < serverLayers.size(); i++) {
                if (serverLayers.get(i).cacheKey().equals(layer.cacheKey())) {
                    matchIdx = i;
                    break;
                }
            }
            if (matchIdx >= 0) {
                serverLayers.set(matchIdx, layer);
                changed = true;
            } else {
                if (serverLayers.size() >= MAX_SERVER_LAYERS) {
                    serverLayers.remove(0);
                }
                serverLayers.add(layer);
                changed = true;
            }
        }
        if (changed) {
            serverLayers.sort(Comparator.comparingLong(GraffitiLayerData::seq));
            storeVersion++;
            renderVersion++;
            staticStateVersion++;
        }

        // Удаляем временные pending-слои, чей seq уже пришёл от сервера в UpdatePush.
        boolean prunedPending = false;
        Iterator<PendingUpload> it = pendingUploads.iterator();
        while (it.hasNext()) {
            PendingUpload p = it.next();
            if (p.ackedSeq() >= 0) {
                for (GraffitiProtocol.WireLayer wl : pushed) {
                    if (wl.seq() == p.ackedSeq()) {
                        it.remove();
                        prunedPending = true;
                        break;
                    }
                }
            }
        }
        if (prunedPending) {
            renderVersion++;
            staticStateVersion++;
        }
    }

    public synchronized void clearServerAndPending() {
        serverLayers.clear();
        pendingUploads.clear();
        incomingSnapshotBatches.clear();
        expectedSnapshotBatches = 0;
        if (hiddenTarget != null && !hiddenTarget.local()) {
            hiddenTarget = null;
        }
        if (previewTarget != null && !previewTarget.local()) {
            previewTarget = null;
        }
        storeVersion++;
        renderVersion++;
        staticStateVersion++;
    }

    public synchronized void clearAll() {
        activeLiveCanvas = null;
        previewTarget = null;
        localStandaloneDrawings.clear();
        clearServerAndPending();
    }

    public synchronized boolean hasLocalDrawings() {
        return !localStandaloneDrawings.isEmpty();
    }

    public synchronized boolean isServerDrawingOwnedBy(long drawingId, UUID playerUuid, String playerName) {
        if (drawingId <= 0L) {
            return false;
        }
        for (GraffitiLayerData layer : serverLayers) {
            if (layer.drawingId() == drawingId) {
                if (layer.authorUuid() != null) {
                    return playerUuid != null && playerUuid.equals(layer.authorUuid());
                }
                return playerName != null && !playerName.isBlank()
                        && layer.authorName() != null && layer.authorName().equalsIgnoreCase(playerName);
            }
        }
        return false;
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
                    first.authorUuid(),
                    first.authorName(),
                    List.copyOf(layers)));
        }
    }

    /**
     * Returns a versioned cached list of renderable layers ordered by stack depth.
     * Rebuilds only when store state or the active live canvas actually changed.
     */
    public synchronized RenderSnapshot getRenderSnapshot() {
        long liveVer = activeLiveCanvas != null ? activeLiveCanvas.getCanvasVersion() : -1L;
        if (cachedRenderVersion == renderVersion
                && cachedLiveCanvasRef == activeLiveCanvas
                && cachedLiveCanvasVersion == liveVer) {
            return cachedSnapshot;
        }

        List<RenderableLayer> built = buildRenderableLayers();
        cachedRenderVersion = renderVersion;
        cachedLiveCanvasRef = activeLiveCanvas;
        cachedLiveCanvasVersion = liveVer;
        snapshotSequence++;
        cachedSnapshot = new RenderSnapshot(snapshotSequence, built);
        return cachedSnapshot;
    }

    /**
     * Собирает упорядоченный по глубине стека список слоёв для отрисовки в мире.
     * Если выбран сохранённый слой для предпросмотра, отображаются только его поверхности (остальные скрываются).
     */
    public synchronized List<RenderableLayer> collectRenderableLayers() {
        return getRenderSnapshot().layers();
    }

    /**
     * Исходный цвет (из данных слоя, без освещения и теней) верхнего видимого непрозрачного граффити
     * в точке (u, v) ∈ [0..1) поверхности. Учитывает ровно то, что сейчас рисуется: режим просмотра слоя,
     * живой черновик поверх и слои, которые не подходят к текущему блоку. null — граффити в этой точке нет.
     */
    public synchronized Integer sampleTopVisibleColor(BlockPos pos, int surfaceId, double u, double v, long currentBlockHash) {
        List<RenderableLayer> layers = getRenderSnapshot().layers();
        for (int i = layers.size() - 1; i >= 0; i--) {
            GraffitiLayerData d = layers.get(i).data();
            if (d.surfaceId() != surfaceId || !pos.equals(d.blockPos())) {
                continue;
            }
            if (d.blockHash() != 0L && d.blockHash() != currentBlockHash) {
                continue;
            }
            int tx = Math.max(0, Math.min(d.width() - 1, (int) Math.floor(u * d.width())));
            int ty = Math.max(0, Math.min(d.height() - 1, (int) Math.floor(v * d.height())));
            int argb = d.pixelsArgb()[ty * d.width() + tx];
            if ((argb >>> 24) == 255) {
                return argb;
            }
        }
        return null;
    }

    private List<RenderableLayer> buildRenderableLayers() {
        if (previewTarget != null) {
            List<GraffitiLayerData> source = previewTarget.local() ? localStandaloneDrawings : serverLayers;
            List<RenderableLayer> isolated = new ArrayList<>();
            for (GraffitiLayerData d : source) {
                if (d.drawingId() == previewTarget.drawingId()) {
                    isolated.add(new RenderableLayer(d, 0));
                }
            }
            return List.copyOf(isolated);
        }

        ensureStaticCacheUpToDate();

        List<GraffitiLayerData> liveLayers = List.of();
        if (activeLiveCanvas != null) {
            List<GraffitiLayerData> painted = activeLiveCanvas.exportPaintedLayers();
            List<GraffitiLayerData> preview = activeLiveCanvas.exportPreviewLayers();
            if (preview.isEmpty()) {
                liveLayers = painted;
            } else {
                // Превью вставки шаблона — поверх черновика.
                List<GraffitiLayerData> merged = new ArrayList<>(painted.size() + preview.size());
                merged.addAll(painted);
                merged.addAll(preview);
                liveLayers = merged;
            }
        }
        if (liveLayers.isEmpty()) {
            return cachedStaticLayers;
        }

        List<RenderableLayer> out = new ArrayList<>(cachedStaticLayers.size() + liveLayers.size());
        out.addAll(cachedStaticLayers);
        Map<SurfaceKey, Integer> liveExtraCounts = new HashMap<>(liveLayers.size());
        for (GraffitiLayerData d : liveLayers) {
            SurfaceKey key = SurfaceKey.of(d.blockPos(), d.surfaceId());
            int baseCount = cachedStaticSurfaceCounts.getOrDefault(key, 0);
            int extra = liveExtraCounts.getOrDefault(key, 0);
            int clampedStack = Math.min(MAX_LAYERS_PER_SURFACE - 1, baseCount + extra);
            liveExtraCounts.put(key, extra + 1);
            out.add(new RenderableLayer(d, clampedStack));
        }
        return List.copyOf(out);
    }

    private void addVisible(List<GraffitiLayerData> out, List<GraffitiLayerData> source, boolean local) {
        if (hiddenTarget == null || hiddenTarget.local() != local) {
            out.addAll(source);
            return;
        }
        for (GraffitiLayerData d : source) {
            if (d.drawingId() != hiddenTarget.drawingId()) {
                out.add(d);
            }
        }
    }

    private void ensureStaticCacheUpToDate() {
        if (cachedStaticStateVersion == staticStateVersion) {
            return;
        }
        int totalCap = serverLayers.size() + pendingUploads.size() * 4 + localStandaloneDrawings.size();
        if (totalCap == 0) {
            cachedStaticLayers = List.of();
            cachedStaticSurfaceCounts = Map.of();
            cachedStaticStateVersion = staticStateVersion;
            return;
        }
        List<GraffitiLayerData> staticData = new ArrayList<>(totalCap);
        addVisible(staticData, serverLayers, false);
        for (PendingUpload pu : pendingUploads) {
            staticData.addAll(pu.layers());
        }
        addVisible(staticData, localStandaloneDrawings, true);
        if (staticData.isEmpty()) {
            cachedStaticLayers = List.of();
            cachedStaticSurfaceCounts = Map.of();
            cachedStaticStateVersion = staticStateVersion;
            return;
        }

        Map<SurfaceKey, Integer> perSurfaceCount = new HashMap<>(staticData.size());
        List<RenderableLayer> out = new ArrayList<>(staticData.size());
        for (GraffitiLayerData d : staticData) {
            SurfaceKey key = SurfaceKey.of(d.blockPos(), d.surfaceId());
            int stackIdx = perSurfaceCount.getOrDefault(key, 0);
            int clampedStack = Math.min(MAX_LAYERS_PER_SURFACE - 1, stackIdx);
            perSurfaceCount.put(key, stackIdx + 1);
            out.add(new RenderableLayer(d, clampedStack));
        }
        cachedStaticLayers = List.copyOf(out);
        cachedStaticSurfaceCounts = perSurfaceCount;
        cachedStaticStateVersion = staticStateVersion;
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
                wl.authorUuid(),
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
