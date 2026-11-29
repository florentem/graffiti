package dev.graffiti.projection;

import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.canvas.ColorUtils;
import dev.graffiti.canvas.GraffitiCanvas;
import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.raycast.BakedModelCache;
import dev.graffiti.raycast.ModelRaycaster;
import dev.graffiti.raycast.RayTriangleMath;
import dev.graffiti.raycast.TexturePixelLookup;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Живой 3D-буфер граффити для Этапов 4-5:
 * проецирует каждый мазок кисти и ластика в реальном времени прямо на видимые
 * BakedQuad-поверхности 3D-моделей блоков (с проверкой прозрачности текстуры и окклюзии).
 */
public final class SurfaceProjectionCanvas {
    private static final byte VIS_UNKNOWN = 0;
    private static final byte VIS_VISIBLE = 1;
    private static final byte VIS_OCCLUDED_OR_TRANSPARENT = 2;
    private static final int MAX_UNDO_HISTORY = 24;

    private record DirectHitSet(Set<Integer> hitTexels) {
    }

    private record HitSurfaceCandidate(
            SurfaceKey key,
            BlockPos pos,
            BakedModelCache.ModelSurface modelSurface,
            long blockHash,
            Set<Integer> directTexels) {
    }

    private static final class MutableSurface {
        final SurfaceKey key;
        final BlockPos pos;
        final int surfaceId;
        final int face;
        final BakedModelCache.ModelSurface modelSurface;
        final int width;
        final int height;
        final long blockHash;
        final int[] pixels;
        final byte[] visibilityCache;
        final Vec3 normal;
        long revision;
        private GraffitiLayerData cachedImmutableLayer;
        private long cachedImmutableRevision = -1L;

        MutableSurface(
                SurfaceKey key,
                BlockPos pos,
                BakedModelCache.ModelSurface modelSurface,
                int width,
                int height,
                long blockHash,
                long initialRevision) {
            this.key = key;
            this.pos = pos.immutable();
            this.surfaceId = modelSurface.surfaceId();
            this.modelSurface = modelSurface;
            this.width = width;
            this.height = height;
            this.blockHash = blockHash;
            this.pixels = new int[width * height];
            this.visibilityCache = new byte[width * height];
            this.normal = RayTriangleMath.computeNormal(modelSurface.p0(), modelSurface.p1(), modelSurface.p2());
            this.face = resolveFaceCode(modelSurface, this.normal);
            this.revision = initialRevision;
        }

        boolean hasPaintedPixels() {
            for (int p : pixels) {
                if ((p >>> 24) == 255) {
                    return true;
                }
            }
            return false;
        }

        GraffitiLayerData toImmutableLayerData() {
            if (cachedImmutableLayer != null && cachedImmutableRevision == revision) {
                return cachedImmutableLayer;
            }
            GraffitiLayerData built = new GraffitiLayerData(
                    LIVE_KEY_PREFIX + key.packedPos() + ":" + surfaceId,
                    0L,
                    0L,
                    "",
                    pos,
                    surfaceId,
                    face,
                    modelSurface.p0(),
                    modelSurface.p1(),
                    modelSurface.p2(),
                    modelSurface.p3(),
                    normal,
                    width,
                    height,
                    blockHash,
                    pixels,
                    revision);
            cachedImmutableLayer = built;
            cachedImmutableRevision = revision;
            return built;
        }
    }

    private record SurfaceUndoEntry(MutableSurface surface, int[] snapshotPixels) {
    }

    /** Prefix for live-draft layer cache keys so the renderer keeps them unmerged above composites. */
    public static final String LIVE_KEY_PREFIX = "live:";

    public static boolean isLiveLayerKey(String cacheKey) {
        return cacheKey != null && cacheKey.startsWith(LIVE_KEY_PREFIX);
    }

    /** Шаг плотного прохода по центральной линии мазка, GUI-пиксели. */
    private static final double CENTERLINE_STEP_PX = 0.5;
    /** Радиус кисти, ниже которого тексель проверяется целиком, а не только по центру. */
    private static final float THIN_BRUSH_RADIUS_PX = 3.0f;

    private static final AtomicLong REVISION_SEQ = new AtomicLong(1L);
    private static final int BLOCK_HASH_CACHE_MAX = 4096;
    private static final Map<BlockState, Long> BLOCK_HASH_CACHE = new ConcurrentHashMap<>();

    static long allocateRevision() {
        return REVISION_SEQ.incrementAndGet();
    }

    private final int texelsPerBlock;
    private final double maxRaycastDistance;
    private final Map<SurfaceKey, MutableSurface> surfaces = new LinkedHashMap<>();

    private final Deque<List<SurfaceUndoEntry>> undoStack = new ArrayDeque<>();
    private final Deque<List<SurfaceUndoEntry>> redoStack = new ArrayDeque<>();

    private boolean strokeInProgress = false;
    private boolean activeStrokeIsEraser = false;
    private final Map<SurfaceKey, int[]> strokeBeforeSnapshots = new HashMap<>();

    private volatile long canvasVersion = 1L;
    private long cachedExportVersion = -1L;
    private List<GraffitiLayerData> cachedExportedLayers = List.of();

    public SurfaceProjectionCanvas(int texelsPerBlock, double maxRaycastDistance) {
        this.texelsPerBlock = Math.max(1, Math.min(64, texelsPerBlock));
        this.maxRaycastDistance = Math.max(4.0, maxRaycastDistance);
    }

    public synchronized void beginStroke(boolean isEraser) {
        strokeInProgress = true;
        activeStrokeIsEraser = isEraser;
        strokeBeforeSnapshots.clear();
    }

    public synchronized void endStroke() {
        if (!strokeInProgress) {
            return;
        }
        strokeInProgress = false;
        if (strokeBeforeSnapshots.isEmpty()) {
            return;
        }

        List<SurfaceUndoEntry> undoEntries = new ArrayList<>();
        List<SurfaceKey> emptyToRemove = new ArrayList<>();
        for (Map.Entry<SurfaceKey, int[]> entry : strokeBeforeSnapshots.entrySet()) {
            MutableSurface ms = surfaces.get(entry.getKey());
            if (ms == null) {
                continue;
            }
            if (!Arrays.equals(ms.pixels, entry.getValue())) {
                undoEntries.add(new SurfaceUndoEntry(ms, entry.getValue()));
            }
            if (!ms.hasPaintedPixels()) {
                emptyToRemove.add(entry.getKey());
            }
        }
        for (SurfaceKey k : emptyToRemove) {
            surfaces.remove(k);
        }
        if (!emptyToRemove.isEmpty()) {
            canvasVersion++;
        }
        if (!undoEntries.isEmpty()) {
            pushUndoBatch(undoEntries);
        }
        strokeBeforeSnapshots.clear();
    }

    public synchronized void resetActiveStrokePreview() {
        if (!strokeInProgress || strokeBeforeSnapshots.isEmpty()) {
            return;
        }
        restoreStrokeFromSnapshots();
    }

    public synchronized void cancelActiveStroke() {
        if (!strokeInProgress) {
            return;
        }
        strokeInProgress = false;
        restoreStrokeFromSnapshots();
        strokeBeforeSnapshots.clear();
    }

    private void restoreStrokeFromSnapshots() {
        boolean anyChanged = false;
        for (Map.Entry<SurfaceKey, int[]> entry : strokeBeforeSnapshots.entrySet()) {
            MutableSurface ms = surfaces.get(entry.getKey());
            if (ms != null) {
                if (!Arrays.equals(ms.pixels, entry.getValue())) {
                    System.arraycopy(entry.getValue(), 0, ms.pixels, 0, ms.pixels.length);
                    ms.revision = REVISION_SEQ.incrementAndGet();
                    anyChanged = true;
                }
                if (!ms.hasPaintedPixels()) {
                    surfaces.remove(entry.getKey());
                    anyChanged = true;
                }
            }
        }
        if (anyChanged) {
            canvasVersion++;
        }
    }

    /**
     * Проецирует мазок кисти (или ластика) из экранных координат GUI в реальном времени
     * непосредственно на видимые 3D-квады моделей блоков. Тексели вне рамки clip не закрашиваются.
     */
    public synchronized void applyScreenBrushStroke(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow zoom,
            FrozenCameraSnapshot.NormalizedWindow clip,
            double mx0,
            double my0,
            double mx1,
            double my1,
            int guiWidth,
            int guiHeight,
            float radiusGuiPx,
            GraffitiCanvas.BrushShape shape,
            int mapArtArgb) {
        if (client == null || level == null || snapshot == null || zoom == null || clip == null
                || guiWidth <= 0 || guiHeight <= 0) {
            return;
        }
        if (!strokeInProgress) {
            beginStroke(false);
        }
        if (!activeStrokeIsEraser && !MapArtPalette.isAllowedArgb(mapArtArgb)) {
            throw new IllegalArgumentException(
                    "Color is outside the survival map-art palette: " + ColorUtils.toHexRgb(mapArtArgb));
        }

        // zoom — что сейчас развёрнуто на экран (с учётом пользовательского зума), clip — выделенная рабочая рамка.
        FrozenCameraSnapshot.NormalizedWindow zb = clip.boundsOnScreen(zoom);
        double zx1 = zb.left() * guiWidth;
        double zy1 = zb.top() * guiHeight;
        double zx2 = zb.right() * guiWidth;
        double zy2 = zb.bottom() * guiHeight;

        float effRadius = Math.max(0.75f, radiusGuiPx);
        double minScreenX = Math.max(zx1, Math.min(mx0, mx1) - effRadius - 1.0);
        double maxScreenX = Math.min(zx2 - 0.01, Math.max(mx0, mx1) + effRadius + 1.0);
        double minScreenY = Math.max(zy1, Math.min(my0, my1) - effRadius - 1.0);
        double maxScreenY = Math.min(zy2 - 0.01, Math.max(my0, my1) + effRadius + 1.0);
        if (maxScreenX < minScreenX || maxScreenY < minScreenY) {
            return;
        }

        // 1. Находим задетые поверхности моделей.
        Map<SurfaceKey, HitSurfaceCandidate> candidates = new LinkedHashMap<>();
        double step = Math.max(0.9, Math.min(2.0, effRadius * 0.28));
        double segDx = mx1 - mx0;
        double segDy = my1 - my0;
        double segLen = Math.hypot(segDx, segDy);

        // Плотный проход по центральной линии: тонкая кисть не теряет тексели между узлами сетки.
        int centerSteps = Math.max(1, (int) Math.ceil(segLen / CENTERLINE_STEP_PX));
        for (int i = 0; i <= centerSteps; i++) {
            double t = i / (double) centerSteps;
            double cx = mx0 + segDx * t;
            double cy = my0 + segDy * t;
            if (cx >= zx1 && cx < zx2 && cy >= zy1 && cy < zy2) {
                collectRayHit(client, level, snapshot, zoom, cx, cy, guiWidth, guiHeight, candidates);
            }
        }

        // Полоса кисти: сетка выровнена по кратным step (а не по краю окна), поэтому одна ячейка —
        // всегда одна и та же точка, и посещённой она становится только после попадания в форму кисти.
        double ux = segLen > 1e-9 ? segDx / segLen : 0.0;
        double uy = segLen > 1e-9 ? segDy / segLen : 0.0;
        double pad = effRadius + 1.0;
        Set<Long> sampledCells = new HashSet<>();
        for (double dAlong = 0.0; dAlong <= segLen + step * 0.5; dAlong += step) {
            double tAlong = Math.min(segLen, dAlong);
            double cx = mx0 + ux * tAlong;
            double cy = my0 + uy * tAlong;
            long iyMin = (long) Math.ceil(Math.max(minScreenY, cy - pad) / step);
            long iyMax = (long) Math.floor(Math.min(maxScreenY, cy + pad) / step);
            long ixMin = (long) Math.ceil(Math.max(minScreenX, cx - pad) / step);
            long ixMax = (long) Math.floor(Math.min(maxScreenX, cx + pad) / step);
            for (long iy = iyMin; iy <= iyMax; iy++) {
                double sy = iy * step;
                for (long ix = ixMin; ix <= ixMax; ix++) {
                    long cell = (ix << 32) | (iy & 0xFFFFFFFFL);
                    if (sampledCells.contains(cell)) {
                        continue;
                    }
                    double sx = ix * step;
                    if (!hitsScreenBrushSegment(sx, sy, mx0, my0, mx1, my1, effRadius, shape)) {
                        continue;
                    }
                    sampledCells.add(cell);
                    collectRayHit(client, level, snapshot, zoom, sx, sy, guiWidth, guiHeight, candidates);
                }
            }
        }
        collectRayHit(client, level, snapshot, zoom, mx0, my0, guiWidth, guiHeight, candidates);
        collectRayHit(client, level, snapshot, zoom, mx1, my1, guiWidth, guiHeight, candidates);

        // Для ластика также проверяем все уже начатые поверхности, попадающие в экранный бокс кисти.
        if (activeStrokeIsEraser) {
            for (MutableSurface existing : surfaces.values()) {
                if (!candidates.containsKey(existing.key) && surfaceOverlapsScreenBox(existing, snapshot, zoom, minScreenX, minScreenY, maxScreenX, maxScreenY, guiWidth, guiHeight)) {
                    candidates.put(existing.key, new HitSurfaceCandidate(
                            existing.key, existing.pos, existing.modelSurface, existing.blockHash, Set.of()));
                }
            }
        }

        int writeColor = activeStrokeIsEraser ? 0 : mapArtArgb;

        // 2. Для каждого задетого квада проверяем проекцию каждого текселя на мазок кисти.
        for (HitSurfaceCandidate cand : candidates.values()) {
            MutableSurface ms = surfaces.get(cand.key());
            if (ms == null) {
                if (activeStrokeIsEraser) {
                    continue;
                }
                RayTriangleMath.SurfaceDims dims = RayTriangleMath.computeSurfaceResolution(
                        cand.modelSurface().p0(),
                        cand.modelSurface().p1(),
                        cand.modelSurface().p2(),
                        cand.modelSurface().p3(),
                        texelsPerBlock,
                        1,
                        64);
                ms = new MutableSurface(
                        cand.key(),
                        cand.pos(),
                        cand.modelSurface(),
                        dims.width(),
                        dims.height(),
                        cand.blockHash(),
                        REVISION_SEQ.incrementAndGet());
                surfaces.put(cand.key(), ms);
            }

            if (!strokeBeforeSnapshots.containsKey(ms.key)) {
                strokeBeforeSnapshots.put(ms.key, ms.pixels.clone());
            }

            boolean modified = false;
            Vector3fc p0 = ms.modelSurface.p0();
            Vector3fc p1 = ms.modelSurface.p1();
            Vector3fc p2 = ms.modelSurface.p2();
            Vector3fc p3 = ms.modelSurface.p3();

            // Для тонкой кисти тексель может быть крупнее неё: тогда проверяем пересечение мазка с экранным
            // четырёхугольником текселя, а не только попадание его центра.
            double[][] cornerScreen = effRadius < THIN_BRUSH_RADIUS_PX
                    ? projectTexelCorners(ms, snapshot, zoom, guiWidth, guiHeight)
                    : null;

            for (int ty = 0; ty < ms.height; ty++) {
                double qV = (ty + 0.5) / ms.height;
                for (int tx = 0; tx < ms.width; tx++) {
                    double qU = (tx + 0.5) / ms.width;
                    int idx = ty * ms.width + tx;
                    int packedDirect = (ty << 16) | (tx & 0xFFFF);
                    boolean directHit = cand.directTexels().contains(packedDirect);

                    Vec3 localPt = RayTriangleMath.bilinearQuadPoint(p0, p1, p2, p3, qU, qV);
                    Vec3 worldPt = new Vec3(
                            ms.pos.getX() + localPt.x,
                            ms.pos.getY() + localPt.y,
                            ms.pos.getZ() + localPt.z);

                    boolean screenHit = directHit;
                    if (!screenHit) {
                        FrozenCameraSnapshot.ScreenPoint sp = snapshot.worldToScreen(worldPt, zoom);
                        if (sp != null) {
                            double sxGui = sp.normX() * guiWidth;
                            double syGui = sp.normY() * guiHeight;
                            if (sxGui >= zx1 && sxGui < zx2 && syGui >= zy1 && syGui < zy2) {
                                screenHit = hitsScreenBrushSegment(sxGui, syGui, mx0, my0, mx1, my1, effRadius, shape)
                                        || (cornerScreen != null && texelQuadTouchesSegment(
                                                cornerScreen, ms.width, tx, ty, mx0, my0, mx1, my1, effRadius));
                            }
                        }
                    }

                    if (!screenHit) {
                        continue;
                    }
                    if (!activeStrokeIsEraser) {
                        if (directHit) {
                            // Прямой луч камеры попал в непрозрачный участок этого текселя — видим гарантированно.
                            ms.visibilityCache[idx] = VIS_VISIBLE;
                        } else if (!isTexelVisibleAndOpaque(client, level, snapshot, ms, tx, ty, worldPt)) {
                            continue;
                        }
                    }
                    if (ms.pixels[idx] != writeColor) {
                        ms.pixels[idx] = writeColor;
                        modified = true;
                    }
                }
            }

            if (modified) {
                ms.revision = REVISION_SEQ.incrementAndGet();
                canvasVersion++;
            }
        }
    }

    // Слои редактируемого рисунка, которые не удалось развернуть в холст (поверхность сейчас не видна,
    // блок другой и т.п.): при сохранении правки они уходят без изменений, а не теряются.
    private List<GraffitiLayerData> preservedEditLayers = List.of();

    /**
     * Загружает слои существующего рисунка в холст для редактирования (без шага Undo — это исходное состояние).
     * Возвращает число загруженных поверхностей.
     */
    public synchronized int loadForEditing(Minecraft client, ClientLevel level, List<GraffitiLayerData> layers) {
        surfaces.clear();
        undoStack.clear();
        redoStack.clear();
        strokeBeforeSnapshots.clear();
        strokeInProgress = false;
        List<GraffitiLayerData> preserved = new ArrayList<>();
        int loaded = 0;
        for (GraffitiLayerData d : layers) {
            BakedModelCache.ModelSurface model = null;
            if (client != null && level != null) {
                BlockState state = level.getBlockState(d.blockPos());
                if (d.blockHash() == 0L || computeBlockStateHash(state) == d.blockHash()) {
                    for (BakedModelCache.ModelSurface m : BakedModelCache.getVisibleModelSurfaces(client, level, d.blockPos(), state)) {
                        if (m.surfaceId() == d.surfaceId()) {
                            model = m;
                            break;
                        }
                    }
                }
            }
            if (model == null) {
                preserved.add(d);
                continue;
            }
            SurfaceKey key = SurfaceKey.of(d.blockPos(), d.surfaceId());
            MutableSurface ms = new MutableSurface(key, d.blockPos(), model, d.width(), d.height(), d.blockHash(),
                    REVISION_SEQ.incrementAndGet());
            System.arraycopy(d.pixelsArgb(), 0, ms.pixels, 0, Math.min(ms.pixels.length, d.pixelsArgb().length));
            surfaces.put(key, ms);
            loaded++;
        }
        preservedEditLayers = List.copyOf(preserved);
        canvasVersion++;
        return loaded;
    }

    /** Полный набор слоёв правки: всё, что на холсте, плюс нетронутые слои, которые не попали в холст. */
    public synchronized List<GraffitiLayerData> exportForEdit() {
        List<GraffitiLayerData> out = new ArrayList<>(exportPaintedLayers());
        out.addAll(preservedEditLayers);
        return out;
    }

    /** Сбрасывает холст без шага Undo (выход из режима правки). */
    public synchronized void resetAll() {
        surfaces.clear();
        undoStack.clear();
        redoStack.clear();
        strokeBeforeSnapshots.clear();
        strokeInProgress = false;
        preservedEditLayers = List.of();
        canvasVersion++;
    }

    /** Префикс ключей превью вставки шаблона (тоже «живые», рисуются поверх). */
    private static final String PREVIEW_KEY_PREFIX = LIVE_KEY_PREFIX + "preview:";
    /** Сколько лучей максимум на поиск поверхностей под шаблоном за один пересчёт. */
    private static final int MAX_TEMPLATE_DISCOVERY_RAYS = 6000;

    // Поверхности только для проверок видимости (без пикселей холста): их кэш видимости живёт, пока камера заморожена.
    private final Map<SurfaceKey, MutableSurface> visibilityProbes = new HashMap<>();
    private List<GraffitiLayerData> previewLayers = List.of();

    /** Слои полупрозрачного превью вставки шаблона (не входят в рисунок и не отправляются). */
    public synchronized List<GraffitiLayerData> exportPreviewLayers() {
        return previewLayers;
    }

    public synchronized void clearTemplatePreview() {
        if (!previewLayers.isEmpty()) {
            previewLayers = List.of();
            canvasVersion++;
        }
    }

    /**
     * Накладывает шаблон на видимые поверхности блоков обратной гомографией: каждый целевой тексель внутри
     * рамки clip берёт пиксель шаблона под своим центром, поэтому дыр нет при любом растяжении и перспективе.
     * quadX/quadY — углы шаблона (0,0), (1,0), (1,1), (0,1) в нормализованных координатах исходного кадра
     * (без зума), так что привязка к стене не зависит от зума и панорамы.
     *
     * preview = true строит полупрозрачное (шахматное) превью отдельным слоем; false — записывает непрозрачные
     * пиксели шаблона в холст одним шагом Undo. Прозрачные пиксели шаблона холст не трогают.
     * Возвращает число затронутых текселей.
     */
    public synchronized int projectTemplate(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow view,
            FrozenCameraSnapshot.NormalizedWindow clip,
            int guiWidth,
            dev.graffiti.template.GraffitiTemplate template,
            double[] quadX,
            double[] quadY,
            boolean preview) {
        if (client == null || level == null || snapshot == null || template == null || view == null || clip == null) {
            return 0;
        }
        Homography h = Homography.fromUnitSquare(quadX, quadY);
        if (h == null) {
            if (preview) {
                clearTemplatePreview();
            }
            return 0;
        }

        // 1. Поверхности под шаблоном: лучи по сетке его экранного бокса (в пределах рамки).
        double bx1 = Math.max(clip.left(), min4(quadX));
        double bx2 = Math.min(clip.right(), max4(quadX));
        double by1 = Math.max(clip.top(), min4(quadY));
        double by2 = Math.min(clip.bottom(), max4(quadY));
        Map<SurfaceKey, HitSurfaceCandidate> candidates = new LinkedHashMap<>();
        if (bx2 > bx1 && by2 > by1) {
            // Шаг ~3 GUI-пикселя текущего вида, но не больше лимита лучей.
            double guiStep = 3.0 * view.zoomNormScale() / Math.max(1, guiWidth);
            double area = (bx2 - bx1) * (by2 - by1);
            double step = Math.max(guiStep, Math.sqrt(area / MAX_TEMPLATE_DISCOVERY_RAYS));
            for (double y = by1 + step * 0.5; y < by2; y += step) {
                for (double x = bx1 + step * 0.5; x < bx2; x += step) {
                    collectOriginalRayHit(client, level, snapshot, x, y, candidates);
                }
            }
            for (int i = 0; i < 4; i++) {
                collectOriginalRayHit(client, level, snapshot,
                        Math.max(bx1, Math.min(bx2, quadX[i])), Math.max(by1, Math.min(by2, quadY[i])), candidates);
            }
        }

        // 2. Обратное отображение каждого текселя кандидатов.
        int touched = 0;
        List<GraffitiLayerData> nextPreview = new ArrayList<>();
        boolean wasInStroke = strokeInProgress;
        if (!preview && !wasInStroke) {
            beginStroke(false);
        }
        for (HitSurfaceCandidate cand : candidates.values()) {
            MutableSurface probe = probeForTemplate(cand);
            int[] previewPixels = preview ? new int[probe.width * probe.height] : null;
            boolean any = false;
            for (int ty = 0; ty < probe.height; ty++) {
                for (int tx = 0; tx < probe.width; tx++) {
                    if (preview && ((tx + ty) & 1) != 0) {
                        continue;
                    }
                    Vec3 center = texelWorldPoint(probe, (tx + 0.5) / probe.width, (ty + 0.5) / probe.height);
                    FrozenCameraSnapshot.ScreenPoint sp = snapshot.worldToScreen(center, null);
                    if (sp == null || sp.normX() < clip.left() || sp.normX() >= clip.right()
                            || sp.normY() < clip.top() || sp.normY() >= clip.bottom()) {
                        continue;
                    }
                    double[] uv = h.inverse(sp.normX(), sp.normY());
                    if (!(uv[0] >= 0.0 && uv[0] < 1.0 && uv[1] >= 0.0 && uv[1] < 1.0)) {
                        continue;
                    }
                    int argb = template.pixel(
                            Math.min(template.width() - 1, (int) (uv[0] * template.width())),
                            Math.min(template.height() - 1, (int) (uv[1] * template.height())));
                    if ((argb >>> 24) != 255 || !MapArtPalette.isAllowedArgb(argb)) {
                        continue;
                    }
                    if (!isTexelVisibleAndOpaque(client, level, snapshot, probe, tx, ty, center)) {
                        continue;
                    }
                    int idx = ty * probe.width + tx;
                    if (preview) {
                        previewPixels[idx] = argb;
                    } else {
                        MutableSurface ms = surfaces.computeIfAbsent(probe.key, k -> probe);
                        strokeBeforeSnapshots.computeIfAbsent(ms.key, k -> ms.pixels.clone());
                        ms.pixels[idx] = argb;
                        ms.revision = REVISION_SEQ.incrementAndGet();
                    }
                    any = true;
                    touched++;
                }
            }
            if (preview && any) {
                nextPreview.add(new GraffitiLayerData(
                        PREVIEW_KEY_PREFIX + probe.key.packedPos() + ":" + probe.surfaceId,
                        0L, 0L, "", probe.pos, probe.surfaceId, probe.face,
                        probe.modelSurface.p0(), probe.modelSurface.p1(), probe.modelSurface.p2(), probe.modelSurface.p3(),
                        probe.normal, probe.width, probe.height, probe.blockHash, previewPixels,
                        REVISION_SEQ.incrementAndGet()));
            }
        }
        if (preview) {
            previewLayers = List.copyOf(nextPreview);
        } else if (!wasInStroke) {
            endStroke();
        }
        canvasVersion++;
        return touched;
    }

    private MutableSurface probeForTemplate(HitSurfaceCandidate cand) {
        MutableSurface registered = surfaces.get(cand.key());
        if (registered != null) {
            return registered;
        }
        return visibilityProbes.computeIfAbsent(cand.key(), k -> {
            RayTriangleMath.SurfaceDims dims = RayTriangleMath.computeSurfaceResolution(
                    cand.modelSurface().p0(), cand.modelSurface().p1(), cand.modelSurface().p2(), cand.modelSurface().p3(),
                    texelsPerBlock, 1, 64);
            return new MutableSurface(k, cand.pos(), cand.modelSurface(), dims.width(), dims.height(),
                    cand.blockHash(), REVISION_SEQ.incrementAndGet());
        });
    }

    /** Луч через точку исходного (незазумленного) кадра. */
    private void collectOriginalRayHit(
            Minecraft client, ClientLevel level, FrozenCameraSnapshot snapshot,
            double normX, double normY, Map<SurfaceKey, HitSurfaceCandidate> out) {
        Vec3 dir = snapshot.screenRay(normX, normY, null);
        ModelRaycaster.TexelHit hit = ModelRaycaster.raycastVisibleTexel(client, level, snapshot.position(), dir, maxRaycastDistance);
        if (hit == null || hit.modelSurface() == null) {
            return;
        }
        SurfaceKey key = SurfaceKey.of(hit.pos(), hit.surfaceId());
        if (!out.containsKey(key)) {
            out.put(key, new HitSurfaceCandidate(key, hit.pos(), hit.modelSurface(),
                    computeBlockStateHash(level.getBlockState(hit.pos())), Set.of()));
        }
    }

    private static double min4(double[] a) {
        return Math.min(Math.min(a[0], a[1]), Math.min(a[2], a[3]));
    }

    private static double max4(double[] a) {
        return Math.max(Math.max(a[0], a[1]), Math.max(a[2], a[3]));
    }

    /** Итог заливки: что произошло, чтобы экран мог объяснить игроку. */
    public enum FillResult {
        FILLED,
        /** Под курсором нет поверхности блока. */
        NO_SURFACE,
        /** Область уже этого цвета. */
        NOTHING_TO_FILL,
        /** Область больше лимита текселей одного рисунка. */
        TOO_LARGE
    }

    /** Лимит одной заливки — как лимит текселей рисунка на сервере по умолчанию. */
    static final int MAX_FILL_TEXELS = 65536;

    private record FillNode(SurfaceKey key, int tx, int ty) {
    }

    /** Ребро текселя в мировых координатах (концы квантованы и упорядочены) — общий ключ для соседних граней. */
    record EdgeKey(long a, long b) {
    }

    /**
     * Заливка замкнутого контура текущего слоя (живого холста), начиная с текселя под точкой экрана.
     *
     * Область — связные тексели того же значения в текущем слое (пустые или того же цвета); чужие и
     * сохранённые граффити не считаются границей. Соседи — 4 соседа внутри грани и тексели других граней
     * с общим ребром в мире: так заливка перетекает на соседние блоки и через углы, но не уходит в воздух.
     * Принимаются только тексели, видимые из камеры, непрозрачные в текстуре блока и с центром внутри
     * рабочей рамки clip. Вся заливка — один шаг Undo.
     */
    public synchronized FillResult floodFill(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow zoom,
            FrozenCameraSnapshot.NormalizedWindow clip,
            int guiWidth,
            int guiHeight,
            double screenX,
            double screenY,
            int mapArtArgb) {
        if (client == null || level == null || snapshot == null || zoom == null || clip == null
                || guiWidth <= 0 || guiHeight <= 0) {
            return FillResult.NO_SURFACE;
        }
        if (!MapArtPalette.isAllowedArgb(mapArtArgb)) {
            throw new IllegalArgumentException("Color is outside the survival map-art palette: " + ColorUtils.toHexRgb(mapArtArgb));
        }
        Vec3 dir = snapshot.screenRay(screenX / guiWidth, screenY / guiHeight, zoom);
        ModelRaycaster.TexelHit hit = ModelRaycaster.raycastVisibleTexel(client, level, snapshot.position(), dir, maxRaycastDistance);
        if (hit == null || hit.modelSurface() == null) {
            return FillResult.NO_SURFACE;
        }

        BlockPos origin = hit.pos();
        Map<SurfaceKey, MutableSurface> probes = new HashMap<>();
        MutableSurface startSurface = probeSurface(probes, level, hit.pos(), hit.modelSurface());
        int startTx = Math.max(0, Math.min(startSurface.width - 1, (int) Math.floor(hit.quadU() * startSurface.width)));
        int startTy = Math.max(0, Math.min(startSurface.height - 1, (int) Math.floor(hit.quadV() * startSurface.height)));
        int target = startSurface.pixels[startTy * startSurface.width + startTx];
        if (target == mapArtArgb) {
            return FillResult.NOTHING_TO_FILL;
        }

        FrozenCameraSnapshot.NormalizedWindow zb = clip.boundsOnScreen(zoom);
        double cx1 = zb.left() * guiWidth;
        double cy1 = zb.top() * guiHeight;
        double cx2 = zb.right() * guiWidth;
        double cy2 = zb.bottom() * guiHeight;

        Map<EdgeKey, List<FillNode>> edgeIndex = new HashMap<>();
        Set<Long> indexedBlocks = new HashSet<>();
        Map<SurfaceKey, java.util.BitSet> visited = new HashMap<>();
        List<FillNode> accepted = new ArrayList<>();
        ArrayDeque<FillNode> queue = new ArrayDeque<>();
        FillNode startNode = new FillNode(startSurface.key, startTx, startTy);
        markVisited(visited, startNode, startSurface.width);
        queue.add(startNode);

        while (!queue.isEmpty()) {
            FillNode n = queue.poll();
            MutableSurface ms = probes.get(n.key());
            if (ms.pixels[n.ty() * ms.width + n.tx()] != target) {
                continue;
            }
            Vec3 center = texelWorldPoint(ms, (n.tx() + 0.5) / ms.width, (n.ty() + 0.5) / ms.height);
            FrozenCameraSnapshot.ScreenPoint sp = snapshot.worldToScreen(center, zoom);
            if (sp == null) {
                continue;
            }
            double sx = sp.normX() * guiWidth;
            double sy = sp.normY() * guiHeight;
            if (sx < cx1 || sx >= cx2 || sy < cy1 || sy >= cy2) {
                continue;
            }
            if (!isTexelVisibleAndOpaque(client, level, snapshot, ms, n.tx(), n.ty(), center)) {
                continue;
            }
            accepted.add(n);
            if (accepted.size() > MAX_FILL_TEXELS) {
                return FillResult.TOO_LARGE;
            }

            int[][] inner = {{n.tx() - 1, n.ty()}, {n.tx() + 1, n.ty()}, {n.tx(), n.ty() - 1}, {n.tx(), n.ty() + 1}};
            for (int[] c : inner) {
                if (c[0] >= 0 && c[0] < ms.width && c[1] >= 0 && c[1] < ms.height) {
                    FillNode next = new FillNode(n.key(), c[0], c[1]);
                    if (markVisited(visited, next, ms.width)) {
                        queue.add(next);
                    }
                }
            }
            for (int[] e : boundaryEdges(ms, n.tx(), n.ty())) {
                Vec3 a = texelWorldPoint(ms, e[0] / (double) ms.width, e[1] / (double) ms.height);
                Vec3 b = texelWorldPoint(ms, e[2] / (double) ms.width, e[3] / (double) ms.height);
                indexBlocksAround(client, level, a.add(b).scale(0.5), origin, probes, edgeIndex, indexedBlocks);
                List<FillNode> owners = edgeIndex.get(edgeKey(a, b, origin));
                if (owners == null) {
                    continue;
                }
                for (FillNode other : owners) {
                    if (other.key().equals(n.key())) {
                        continue;
                    }
                    if (markVisited(visited, other, probes.get(other.key()).width)) {
                        queue.add(other);
                    }
                }
            }
        }

        if (accepted.isEmpty()) {
            return FillResult.NOTHING_TO_FILL;
        }
        boolean wasInStroke = strokeInProgress;
        if (!wasInStroke) {
            beginStroke(false);
        }
        for (FillNode n : accepted) {
            MutableSurface ms = surfaces.computeIfAbsent(n.key(), k -> probes.get(k));
            strokeBeforeSnapshots.computeIfAbsent(ms.key, k -> ms.pixels.clone());
            ms.pixels[n.ty() * ms.width + n.tx()] = mapArtArgb;
            ms.revision = REVISION_SEQ.incrementAndGet();
        }
        canvasVersion++;
        if (!wasInStroke) {
            endStroke();
        }
        return FillResult.FILLED;
    }

    /** Поверхность для заливки: уже начатая на холсте или временная (регистрируется, только если закрашена). */
    private MutableSurface probeSurface(
            Map<SurfaceKey, MutableSurface> probes, ClientLevel level, BlockPos pos, BakedModelCache.ModelSurface model) {
        SurfaceKey key = SurfaceKey.of(pos, model.surfaceId());
        MutableSurface existing = probes.get(key);
        if (existing != null) {
            return existing;
        }
        MutableSurface ms = surfaces.get(key);
        if (ms == null) {
            RayTriangleMath.SurfaceDims dims = RayTriangleMath.computeSurfaceResolution(
                    model.p0(), model.p1(), model.p2(), model.p3(), texelsPerBlock, 1, 64);
            ms = new MutableSurface(key, pos, model, dims.width(), dims.height(),
                    computeBlockStateHash(level.getBlockState(pos)), REVISION_SEQ.incrementAndGet());
        }
        probes.put(key, ms);
        return ms;
    }

    /** Индексирует граничные рёбра видимых поверхностей блоков, касающихся точки (до 8 блоков на углу). */
    private void indexBlocksAround(
            Minecraft client,
            ClientLevel level,
            Vec3 point,
            BlockPos origin,
            Map<SurfaceKey, MutableSurface> probes,
            Map<EdgeKey, List<FillNode>> edgeIndex,
            Set<Long> indexedBlocks) {
        double eps = 1e-3;
        for (int dx = -1; dx <= 1; dx += 2) {
            for (int dy = -1; dy <= 1; dy += 2) {
                for (int dz = -1; dz <= 1; dz += 2) {
                    BlockPos bp = BlockPos.containing(point.x + dx * eps, point.y + dy * eps, point.z + dz * eps);
                    if (!indexedBlocks.add(bp.asLong())) {
                        continue;
                    }
                    BlockState state = level.getBlockState(bp);
                    if (state.isAir()) {
                        continue;
                    }
                    for (BakedModelCache.ModelSurface model : BakedModelCache.getVisibleModelSurfaces(client, level, bp, state)) {
                        MutableSurface ms = probeSurface(probes, level, bp, model);
                        for (int ty = 0; ty < ms.height; ty++) {
                            for (int tx = 0; tx < ms.width; tx++) {
                                for (int[] e : boundaryEdges(ms, tx, ty)) {
                                    Vec3 a = texelWorldPoint(ms, e[0] / (double) ms.width, e[1] / (double) ms.height);
                                    Vec3 b = texelWorldPoint(ms, e[2] / (double) ms.width, e[3] / (double) ms.height);
                                    edgeIndex.computeIfAbsent(edgeKey(a, b, origin), k -> new ArrayList<>(2))
                                            .add(new FillNode(ms.key, tx, ty));
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Рёбра текселя на краю грани в узлах сетки (cx0, cy0, cx1, cy1); внутренние тексели рёбер не дают. */
    private static List<int[]> boundaryEdges(MutableSurface ms, int tx, int ty) {
        List<int[]> out = new ArrayList<>(2);
        if (ty == 0) {
            out.add(new int[]{tx, 0, tx + 1, 0});
        }
        if (ty == ms.height - 1) {
            out.add(new int[]{tx, ms.height, tx + 1, ms.height});
        }
        if (tx == 0) {
            out.add(new int[]{0, ty, 0, ty + 1});
        }
        if (tx == ms.width - 1) {
            out.add(new int[]{ms.width, ty, ms.width, ty + 1});
        }
        return out;
    }

    private static Vec3 texelWorldPoint(MutableSurface ms, double u, double v) {
        Vec3 local = RayTriangleMath.bilinearQuadPoint(
                ms.modelSurface.p0(), ms.modelSurface.p1(), ms.modelSurface.p2(), ms.modelSurface.p3(), u, v);
        return new Vec3(ms.pos.getX() + local.x, ms.pos.getY() + local.y, ms.pos.getZ() + local.z);
    }

    /** Ключ ребра: концы квантуются к 1/4096 блока относительно origin и упорядочиваются (направление неважно). */
    static EdgeKey edgeKey(Vec3 a, Vec3 b, BlockPos origin) {
        long pa = packQuantized(a, origin);
        long pb = packQuantized(b, origin);
        return pa <= pb ? new EdgeKey(pa, pb) : new EdgeKey(pb, pa);
    }

    private static long packQuantized(Vec3 p, BlockPos origin) {
        long qx = Math.round((p.x - origin.getX()) * 4096.0) & 0x1FFFFFL;
        long qy = Math.round((p.y - origin.getY()) * 4096.0) & 0x1FFFFFL;
        long qz = Math.round((p.z - origin.getZ()) * 4096.0) & 0x1FFFFFL;
        return (qx << 42) | (qy << 21) | qz;
    }

    private static boolean markVisited(Map<SurfaceKey, java.util.BitSet> visited, FillNode n, int width) {
        java.util.BitSet bits = visited.computeIfAbsent(n.key(), k -> new java.util.BitSet());
        int idx = n.ty() * width + n.tx();
        if (bits.get(idx)) {
            return false;
        }
        bits.set(idx);
        return true;
    }

    public synchronized boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public synchronized boolean canRedo() {
        return !redoStack.isEmpty();
    }

    public synchronized boolean undo() {
        if (undoStack.isEmpty()) {
            return false;
        }
        List<SurfaceUndoEntry> entries = undoStack.pop();
        List<SurfaceUndoEntry> redoEntries = new ArrayList<>(entries.size());
        for (SurfaceUndoEntry e : entries) {
            MutableSurface ms = e.surface();
            redoEntries.add(new SurfaceUndoEntry(ms, ms.pixels.clone()));
            System.arraycopy(e.snapshotPixels(), 0, ms.pixels, 0, ms.pixels.length);
            ms.revision = REVISION_SEQ.incrementAndGet();
            if (ms.hasPaintedPixels()) {
                surfaces.put(ms.key, ms);
            } else {
                surfaces.remove(ms.key);
            }
        }
        redoStack.push(redoEntries);
        canvasVersion++;
        return true;
    }

    public synchronized boolean redo() {
        if (redoStack.isEmpty()) {
            return false;
        }
        List<SurfaceUndoEntry> entries = redoStack.pop();
        List<SurfaceUndoEntry> undoEntries = new ArrayList<>(entries.size());
        for (SurfaceUndoEntry e : entries) {
            MutableSurface ms = e.surface();
            undoEntries.add(new SurfaceUndoEntry(ms, ms.pixels.clone()));
            System.arraycopy(e.snapshotPixels(), 0, ms.pixels, 0, ms.pixels.length);
            ms.revision = REVISION_SEQ.incrementAndGet();
            if (ms.hasPaintedPixels()) {
                surfaces.put(ms.key, ms);
            } else {
                surfaces.remove(ms.key);
            }
        }
        undoStack.push(undoEntries);
        canvasVersion++;
        return true;
    }

    public synchronized void clear() {
        if (surfaces.isEmpty()) {
            return;
        }
        List<SurfaceUndoEntry> undoEntries = new ArrayList<>(surfaces.size());
        for (MutableSurface ms : surfaces.values()) {
            if (ms.hasPaintedPixels()) {
                undoEntries.add(new SurfaceUndoEntry(ms, ms.pixels.clone()));
                Arrays.fill(ms.pixels, 0);
                ms.revision = REVISION_SEQ.incrementAndGet();
            }
        }
        surfaces.clear();
        if (!undoEntries.isEmpty()) {
            pushUndoBatch(undoEntries);
        }
        canvasVersion++;
    }

    public synchronized boolean hasPaintedPixels() {
        for (MutableSurface ms : surfaces.values()) {
            if (ms.hasPaintedPixels()) {
                return true;
            }
        }
        return false;
    }

    public synchronized int countPaintedTexels() {
        int total = 0;
        for (MutableSurface ms : surfaces.values()) {
            for (int p : ms.pixels) {
                if ((p >>> 24) == 255) {
                    total++;
                }
            }
        }
        return total;
    }

    public synchronized int surfaceCount() {
        int cnt = 0;
        for (MutableSurface ms : surfaces.values()) {
            if (ms.hasPaintedPixels()) {
                cnt++;
            }
        }
        return cnt;
    }

    public long getCanvasVersion() {
        return canvasVersion;
    }

    /**
     * Возвращает все непустые 3D-слои для немедленного рендера в мире и отправки на Go-сервер.
     */
    public synchronized List<GraffitiLayerData> exportPaintedLayers() {
        long ver = canvasVersion;
        if (cachedExportVersion == ver && cachedExportedLayers != null) {
            return cachedExportedLayers;
        }
        if (surfaces.isEmpty()) {
            cachedExportedLayers = List.of();
            cachedExportVersion = ver;
            return cachedExportedLayers;
        }
        List<GraffitiLayerData> out = new ArrayList<>(surfaces.size());
        for (MutableSurface ms : surfaces.values()) {
            if (ms.hasPaintedPixels()) {
                out.add(ms.toImmutableLayerData());
            }
        }
        List<GraffitiLayerData> immutable = List.copyOf(out);
        cachedExportedLayers = immutable;
        cachedExportVersion = ver;
        return immutable;
    }

    public static long computeBlockStateHash(BlockState state) {
        if (state == null) {
            return 0L;
        }
        Long cached = BLOCK_HASH_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        long h = 0xcbf29ce484222325L;
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        h = fnv1aString(h, id);
        if (!state.getProperties().isEmpty()) {
            h = fnv1aString(h, state.toString());
        }
        long result = h == 0L ? 1L : h;
        if (BLOCK_HASH_CACHE.size() >= BLOCK_HASH_CACHE_MAX) {
            BLOCK_HASH_CACHE.clear();
        }
        BLOCK_HASH_CACHE.put(state, result);
        return result;
    }

    public static boolean hitsScreenBrushSegment(
            double px,
            double py,
            double x0,
            double y0,
            double x1,
            double y1,
            float radius,
            GraffitiCanvas.BrushShape shape) {
        return GraffitiCanvas.hitsShapeSegment(px, py, x0, y0, x1, y1, radius, shape);
    }

    private void collectRayHit(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow zoom,
            double sxGui,
            double syGui,
            int guiWidth,
            int guiHeight,
            Map<SurfaceKey, HitSurfaceCandidate> out) {
        double normX = Math.max(0.0, Math.min(1.0, sxGui / guiWidth));
        double normY = Math.max(0.0, Math.min(1.0, syGui / guiHeight));
        Vec3 dir = snapshot.screenRay(normX, normY, zoom);
        ModelRaycaster.TexelHit hit = ModelRaycaster.raycastVisibleTexel(
                client, level, snapshot.position(), dir, maxRaycastDistance);
        if (hit == null || hit.modelSurface() == null) {
            return;
        }

        SurfaceKey key = SurfaceKey.of(hit.pos(), hit.surfaceId());
        HitSurfaceCandidate cand = out.get(key);
        if (cand == null) {
            BlockState state = level.getBlockState(hit.pos());
            long blockHash = computeBlockStateHash(state);
            cand = new HitSurfaceCandidate(key, hit.pos(), hit.modelSurface(), blockHash, new HashSet<>());
            out.put(key, cand);
        }
        RayTriangleMath.SurfaceDims dims = RayTriangleMath.computeSurfaceResolution(
                cand.modelSurface().p0(),
                cand.modelSurface().p1(),
                cand.modelSurface().p2(),
                cand.modelSurface().p3(),
                texelsPerBlock,
                1,
                64);
        int tx = Math.max(0, Math.min(dims.width() - 1, (int) Math.floor(hit.quadU() * dims.width())));
        int ty = Math.max(0, Math.min(dims.height() - 1, (int) Math.floor(hit.quadV() * dims.height())));
        cand.directTexels().add((ty << 16) | (tx & 0xFFFF));
    }

    /**
     * Экранные координаты узлов сетки текселей поверхности: [0] — x, [1] — y, индекс (ty * (w + 1) + tx).
     * NaN — узел позади камеры.
     */
    private static double[][] projectTexelCorners(
            MutableSurface ms,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow zoom,
            int guiWidth,
            int guiHeight) {
        int cols = ms.width + 1;
        int rows = ms.height + 1;
        double[] xs = new double[cols * rows];
        double[] ys = new double[cols * rows];
        Vector3fc p0 = ms.modelSurface.p0();
        Vector3fc p1 = ms.modelSurface.p1();
        Vector3fc p2 = ms.modelSurface.p2();
        Vector3fc p3 = ms.modelSurface.p3();
        for (int cy = 0; cy < rows; cy++) {
            for (int cx = 0; cx < cols; cx++) {
                Vec3 local = RayTriangleMath.bilinearQuadPoint(p0, p1, p2, p3, cx / (double) ms.width, cy / (double) ms.height);
                FrozenCameraSnapshot.ScreenPoint sp = snapshot.worldToScreen(new Vec3(
                        ms.pos.getX() + local.x, ms.pos.getY() + local.y, ms.pos.getZ() + local.z), zoom);
                int i = cy * cols + cx;
                xs[i] = sp != null ? sp.normX() * guiWidth : Double.NaN;
                ys[i] = sp != null ? sp.normY() * guiHeight : Double.NaN;
            }
        }
        return new double[][]{xs, ys};
    }

    private static boolean texelQuadTouchesSegment(
            double[][] corners, int surfaceWidth, int tx, int ty,
            double x0, double y0, double x1, double y1, double radius) {
        int cols = surfaceWidth + 1;
        int[] idx = {ty * cols + tx, ty * cols + tx + 1, (ty + 1) * cols + tx + 1, (ty + 1) * cols + tx};
        double[] qx = new double[4];
        double[] qy = new double[4];
        for (int i = 0; i < 4; i++) {
            qx[i] = corners[0][idx[i]];
            qy[i] = corners[1][idx[i]];
            if (Double.isNaN(qx[i])) {
                return false;
            }
        }
        return segmentTouchesQuad(qx, qy, x0, y0, x1, y1, radius);
    }

    /** Касается ли мазок (отрезок с радиусом) выпуклого четырёхугольника на экране. */
    static boolean segmentTouchesQuad(double[] qx, double[] qy, double x0, double y0, double x1, double y1, double radius) {
        if (pointInConvexQuad(qx, qy, x0, y0) || pointInConvexQuad(qx, qy, x1, y1)) {
            return true;
        }
        double r2 = radius * radius;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            if (segmentSegmentDistSq(x0, y0, x1, y1, qx[i], qy[i], qx[j], qy[j]) <= r2) {
                return true;
            }
        }
        return false;
    }

    private static boolean pointInConvexQuad(double[] qx, double[] qy, double px, double py) {
        boolean pos = false;
        boolean neg = false;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            double cross = (qx[j] - qx[i]) * (py - qy[i]) - (qy[j] - qy[i]) * (px - qx[i]);
            pos |= cross > 0;
            neg |= cross < 0;
        }
        return !(pos && neg);
    }

    private static double segmentSegmentDistSq(
            double ax, double ay, double bx, double by, double cx, double cy, double dx, double dy) {
        if (segmentsIntersect(ax, ay, bx, by, cx, cy, dx, dy)) {
            return 0.0;
        }
        return Math.min(
                Math.min(pointSegmentDistSq(ax, ay, cx, cy, dx, dy), pointSegmentDistSq(bx, by, cx, cy, dx, dy)),
                Math.min(pointSegmentDistSq(cx, cy, ax, ay, bx, by), pointSegmentDistSq(dx, dy, ax, ay, bx, by)));
    }

    private static boolean segmentsIntersect(
            double ax, double ay, double bx, double by, double cx, double cy, double dx, double dy) {
        double d1 = cross(cx, cy, dx, dy, ax, ay);
        double d2 = cross(cx, cy, dx, dy, bx, by);
        double d3 = cross(ax, ay, bx, by, cx, cy);
        double d4 = cross(ax, ay, bx, by, dx, dy);
        return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0));
    }

    private static double cross(double ax, double ay, double bx, double by, double px, double py) {
        return (bx - ax) * (py - ay) - (by - ay) * (px - ax);
    }

    private static double pointSegmentDistSq(double px, double py, double ax, double ay, double bx, double by) {
        double vx = bx - ax;
        double vy = by - ay;
        double len2 = vx * vx + vy * vy;
        double t = len2 > 1e-12 ? Math.max(0.0, Math.min(1.0, ((px - ax) * vx + (py - ay) * vy) / len2)) : 0.0;
        double ex = ax + vx * t - px;
        double ey = ay + vy * t - py;
        return ex * ex + ey * ey;
    }

    private boolean surfaceOverlapsScreenBox(
            MutableSurface ms,
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow zoom,
            double minX,
            double minY,
            double maxX,
            double maxY,
            int guiW,
            int guiH) {
        Vector3fc[] verts = {ms.modelSurface.p0(), ms.modelSurface.p1(), ms.modelSurface.p2(), ms.modelSurface.p3()};
        double sMinX = Double.POSITIVE_INFINITY;
        double sMinY = Double.POSITIVE_INFINITY;
        double sMaxX = Double.NEGATIVE_INFINITY;
        double sMaxY = Double.NEGATIVE_INFINITY;
        boolean anyVisible = false;
        for (Vector3fc v : verts) {
            Vec3 wp = new Vec3(ms.pos.getX() + v.x(), ms.pos.getY() + v.y(), ms.pos.getZ() + v.z());
            FrozenCameraSnapshot.ScreenPoint sp = snapshot.worldToScreen(wp, zoom);
            if (sp == null) {
                continue;
            }
            anyVisible = true;
            double sx = sp.normX() * guiW;
            double sy = sp.normY() * guiH;
            sMinX = Math.min(sMinX, sx);
            sMinY = Math.min(sMinY, sy);
            sMaxX = Math.max(sMaxX, sx);
            sMaxY = Math.max(sMaxY, sy);
        }
        if (!anyVisible) {
            return false;
        }
        return sMaxX >= minX && sMinX <= maxX && sMaxY >= minY && sMinY <= maxY;
    }

    private boolean isTexelVisibleAndOpaque(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            MutableSurface ms,
            int tx,
            int ty,
            Vec3 centerWorldPt) {
        int idx = ty * ms.width + tx;
        byte cached = ms.visibilityCache[idx];
        if (cached != VIS_UNKNOWN) {
            return cached == VIS_VISIBLE;
        }

        double centerU = (tx + 0.5) / ms.width;
        double centerV = (ty + 0.5) / ms.height;
        if (isSubPointVisibleAndOpaque(client, level, snapshot, ms, centerU, centerV, centerWorldPt)) {
            ms.visibilityCache[idx] = VIS_VISIBLE;
            return true;
        }

        // Если центр текселя слегка закрыт углом переднего блока, проверяем 4 его внутренних угла:
        // если хотя бы край текселя торчит наружу и непрозрачен — позволяем его закрасить.
        double du = 0.36 / ms.width;
        double dv = 0.36 / ms.height;
        double[][] offsets = {
                {-du, -dv},
                {du, -dv},
                {-du, dv},
                {du, dv}
        };
        Vector3fc p0 = ms.modelSurface.p0();
        Vector3fc p1 = ms.modelSurface.p1();
        Vector3fc p2 = ms.modelSurface.p2();
        Vector3fc p3 = ms.modelSurface.p3();

        for (double[] off : offsets) {
            double qU = Math.max(0.01, Math.min(0.99, centerU + off[0]));
            double qV = Math.max(0.01, Math.min(0.99, centerV + off[1]));
            Vec3 localPt = RayTriangleMath.bilinearQuadPoint(p0, p1, p2, p3, qU, qV);
            Vec3 subWorldPt = new Vec3(
                    ms.pos.getX() + localPt.x,
                    ms.pos.getY() + localPt.y,
                    ms.pos.getZ() + localPt.z);
            if (isSubPointVisibleAndOpaque(client, level, snapshot, ms, qU, qV, subWorldPt)) {
                ms.visibilityCache[idx] = VIS_VISIBLE;
                return true;
            }
        }

        ms.visibilityCache[idx] = VIS_OCCLUDED_OR_TRANSPARENT;
        return false;
    }

    private boolean isSubPointVisibleAndOpaque(
            Minecraft client,
            ClientLevel level,
            FrozenCameraSnapshot snapshot,
            MutableSurface ms,
            double qU,
            double qV,
            Vec3 worldPt) {
        BakedModelCache.ModelSurface m = ms.modelSurface;
        float uAtlas = RayTriangleMath.bilinearScalar(m.u0(), m.u1(), m.u2(), m.u3(), qU, qV);
        float vAtlas = RayTriangleMath.bilinearScalar(m.v0(), m.v1(), m.v2(), m.v3(), qU, qV);
        if (TexturePixelLookup.isTransparent(client, m, uAtlas, vAtlas)) {
            return false;
        }

        if (snapshot != null) {
            Vec3 toPt = worldPt.subtract(snapshot.position());
            double dist = toPt.length();
            if (dist > 1e-4) {
                if (dist > maxRaycastDistance + 0.05) {
                    return false;
                }
                ModelRaycaster.TexelHit blocker = ModelRaycaster.raycastVisibleTexel(
                        client, level, snapshot.position(), toPt, dist + 0.05);
                if (blocker != null) {
                    SurfaceKey blockerKey = SurfaceKey.of(blocker.pos(), blocker.surfaceId());
                    if (!blockerKey.equals(ms.key) && blocker.distance() < dist - 0.03) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void pushUndoBatch(List<SurfaceUndoEntry> entries) {
        if (undoStack.size() >= MAX_UNDO_HISTORY) {
            undoStack.removeLast();
        }
        undoStack.push(entries);
        redoStack.clear();
    }

    private static int resolveFaceCode(BakedModelCache.ModelSurface s, Vec3 n) {
        if (s.cullDirection() != null) {
            return s.cullDirection().get3DDataValue();
        }
        double ax = Math.abs(n.x);
        double ay = Math.abs(n.y);
        double az = Math.abs(n.z);
        if (ax >= 0.99 && ay < 0.05 && az < 0.05) {
            return (n.x >= 0 ? Direction.EAST : Direction.WEST).get3DDataValue();
        }
        if (ay >= 0.99 && ax < 0.05 && az < 0.05) {
            return (n.y >= 0 ? Direction.UP : Direction.DOWN).get3DDataValue();
        }
        if (az >= 0.99 && ax < 0.05 && ay < 0.05) {
            return (n.z >= 0 ? Direction.SOUTH : Direction.NORTH).get3DDataValue();
        }
        return 6; // FaceArbitrary на Go-сервере.
    }

    private static long fnv1aString(long h, String s) {
        for (int i = 0; i < s.length(); i++) {
            h ^= (s.charAt(i) & 0xFFFF);
            h *= 0x100000001b3L;
        }
        return h;
    }
}
