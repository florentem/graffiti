package dev.graffiti.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.projection.SurfaceKey;
import dev.graffiti.projection.SurfaceProjectionCanvas;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 3D-рендерер граффити прямо на квадах моделей блоков в мире (живой черновик + локальные и серверные рисунки).
 * Стопка слоёв одной поверхности склеивается в одну картинку (LayerCompositor), живой черновик рисуется поверх.
 * Пиксели слоёв лежат в общем атласе (LayerAtlas): один вызов отрисовки на страницу атласа, а не на слой.
 * Использует LevelRenderEvents.COLLECT_SUBMITS и RenderTypes.entityCutoutZOffset,
 * обеспечивая глубину, затенение по освещённости мира и отсутствие Z-fighting.
 */
public final class GraffitiWorldRenderer {
    private static final class CachedLayer {
        LayerAtlas.Slot slot;
        int width;
        int height;
        long uploadedRevision = -1L;
        long lastUsedFrame;
    }

    private static final class CachedComposite {
        final long signature;
        final GraffitiLayerData data;
        long lastUsedFrame;

        CachedComposite(long signature, GraffitiLayerData data) {
            this.signature = signature;
            this.data = data;
        }
    }

    /** Квад в координатах относительно камеры: 4 вершины × (x, y, z, u, v). */
    private record AtlasQuad(float[] verts, int light, float nx, float ny, float nz) {
    }

    private static final AtomicInteger TEX_SEQ = new AtomicInteger();
    private static final AtomicLong COMPOSITE_REVISION_SEQ = new AtomicLong();
    // Постоянное радиальное масштабирование к камере (дополнительно к VIEW_OFFSET_Z_LAYERING):
    // исключает Z-fighting без смещения вдоль нормали, поэтому на внешних углах нет щелей.
    private static final double BASE_CAMERA_Z_PULL = 0.00045;
    private static final double STACK_CAMERA_Z_STEP = 0.00025;
    private static final long TEXTURE_IDLE_GC_FRAMES = 180L;
    // Порядок UV вершин p0..p3 внутри ячейки атласа: (0,0), (0,1), (1,1), (1,0).
    private static final int[] CORNER_U = {0, 0, 1, 1};
    private static final int[] CORNER_V = {0, 1, 1, 0};

    private final GraffitiWorldStore store;
    private final LayerAtlas atlas = new LayerAtlas();
    private final Map<String, CachedLayer> layerCache = new HashMap<>();
    private final Map<SurfaceKey, CachedComposite> compositeCache = new HashMap<>();
    // BlockState — общие неизменяемые экземпляры, поэтому хеш (строковый и дорогой) считаем один раз на состояние.
    private final Map<BlockState, Long> blockHashCache = new IdentityHashMap<>();
    private long frameCounter = 0L;

    public GraffitiWorldRenderer(GraffitiWorldStore store) {
        this.store = store;
    }

    public void registerEvents() {
        LevelRenderEvents.COLLECT_SUBMITS.register(this::onCollectSubmits);
    }

    public void releaseAllTextures() {
        Minecraft mc = Minecraft.getInstance();
        TextureManager tm = mc != null ? mc.getTextureManager() : null;
        for (LayerAtlas.Page page : atlas.clear()) {
            releasePage(tm, page);
        }
        layerCache.clear();
        compositeCache.clear();
        blockHashCache.clear();
    }

    private void onCollectSubmits(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        ClientLevel level = mc.level;
        frameCounter++;
        TextureManager tm = mc.getTextureManager();

        List<GraffitiWorldStore.RenderableLayer> layers = store.collectRenderableLayers();
        if (layers.isEmpty()) {
            pruneIdleLayers(tm);
            return;
        }

        CameraRenderState camera = context.levelState().cameraRenderState;
        Vec3 camPos = camera.pos;
        Frustum frustum = camera.cullFrustum;
        Map<LayerAtlas.Page, List<AtlasQuad>> quadsByPage = new HashMap<>();

        // Сохранённые слои группируются по поверхности (в порядке стопки снизу вверх), живой черновик — отдельно поверх.
        Map<SurfaceKey, List<GraffitiLayerData>> bySurface = new LinkedHashMap<>();
        List<GraffitiLayerData> live = new ArrayList<>();
        for (GraffitiWorldStore.RenderableLayer rl : layers) {
            GraffitiLayerData d = rl.data();
            if (d.cacheKey().startsWith(SurfaceProjectionCanvas.LIVE_KEY_PREFIX)) {
                live.add(d);
            } else {
                bySurface.computeIfAbsent(SurfaceKey.of(d.blockPos(), d.surfaceId()), k -> new ArrayList<>(2)).add(d);
            }
        }

        for (Map.Entry<SurfaceKey, List<GraffitiLayerData>> entry : bySurface.entrySet()) {
            List<GraffitiLayerData> valid = filterValidForCurrentBlock(level, entry.getValue());
            if (valid.isEmpty()) {
                continue;
            }
            GraffitiLayerData top = valid.size() == 1 ? valid.get(0) : getOrBuildComposite(entry.getKey(), valid);
            appendQuad(tm, level, camPos, frustum, quadsByPage, top, 0);
        }
        for (GraffitiLayerData d : live) {
            if (!filterValidForCurrentBlock(level, List.of(d)).isEmpty()) {
                int stack = bySurface.containsKey(SurfaceKey.of(d.blockPos(), d.surfaceId())) ? 1 : 0;
                appendQuad(tm, level, camPos, frustum, quadsByPage, d, stack);
            }
        }

        PoseStack poseStack = context.poseStack();
        for (Map.Entry<LayerAtlas.Page, List<AtlasQuad>> entry : quadsByPage.entrySet()) {
            LayerAtlas.Page page = entry.getKey();
            if (page.dirty) {
                page.texture.upload();
                page.dirty = false;
            }
            List<AtlasQuad> quads = entry.getValue();
            context.submitNodeCollector().submitCustomGeometry(
                    poseStack,
                    RenderTypes.entityCutoutZOffset(page.texId, false),
                    (pose, vc) -> {
                        for (AtlasQuad q : quads) {
                            float[] v = q.verts();
                            for (int i = 0; i < 20; i += 5) {
                                vc.addVertex(pose, v[i], v[i + 1], v[i + 2])
                                        .setColor(255, 255, 255, 255)
                                        .setUv(v[i + 3], v[i + 4])
                                        .setOverlay(OverlayTexture.NO_OVERLAY)
                                        .setLight(q.light())
                                        .setNormal(pose, q.nx(), q.ny(), q.nz());
                            }
                        }
                    });
        }

        pruneIdleLayers(tm);
    }

    /** Слои стопки, которые ещё подходят к блоку на этой позиции (блок не сменился). Все слои группы на одном блоке. */
    private List<GraffitiLayerData> filterValidForCurrentBlock(ClientLevel level, List<GraffitiLayerData> stack) {
        BlockPos pos = stack.get(0).blockPos();
        if (!level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
            return List.of();
        }
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return List.of();
        }
        long currentHash = blockHashCache.computeIfAbsent(state, SurfaceProjectionCanvas::computeBlockStateHash);
        List<GraffitiLayerData> out = new ArrayList<>(stack.size());
        for (GraffitiLayerData d : stack) {
            if (d.blockHash() == 0L || d.blockHash() == currentHash) {
                out.add(d);
            }
        }
        return out;
    }

    /** Склейка стопки; пересобирается только если состав или ревизии слоёв поменялись. */
    private GraffitiLayerData getOrBuildComposite(SurfaceKey key, List<GraffitiLayerData> bottomToTop) {
        long signature = 1L;
        for (GraffitiLayerData d : bottomToTop) {
            signature = signature * 31L + d.cacheKey().hashCode();
            signature = signature * 31L + d.revision();
        }
        CachedComposite cached = compositeCache.get(key);
        if (cached == null || cached.signature != signature) {
            GraffitiLayerData top = bottomToTop.get(bottomToTop.size() - 1);
            int w = LayerCompositor.compositeWidth(bottomToTop);
            int h = LayerCompositor.compositeHeight(bottomToTop);
            GraffitiLayerData data = new GraffitiLayerData(
                    "composite:" + key.packedPos() + ":" + key.surfaceId(),
                    top.drawingId(), top.seq(), top.authorName(),
                    top.blockPos(), top.surfaceId(), top.face(),
                    top.p0(), top.p1(), top.p2(), top.p3(), top.normal(),
                    w, h, top.blockHash(),
                    LayerCompositor.composite(bottomToTop, w, h),
                    COMPOSITE_REVISION_SEQ.incrementAndGet());
            cached = new CachedComposite(signature, data);
            compositeCache.put(key, cached);
        }
        cached.lastUsedFrame = frameCounter;
        return cached.data;
    }

    private void appendQuad(
            TextureManager tm,
            ClientLevel level,
            Vec3 camPos,
            Frustum frustum,
            Map<LayerAtlas.Page, List<AtlasQuad>> quadsByPage,
            GraffitiLayerData d,
            int stackIndex) {
        BlockPos pos = d.blockPos();
        Vec3 n = d.normal();
        if (!isQuadFrontFacing(camPos, pos, d.p0(), n)) {
            return;
        }
        // Квады моделей могут чуть выходить за пределы блока, поэтому коробка с запасом.
        if (frustum != null && !frustum.isVisible(new AABB(pos).inflate(0.5))) {
            return;
        }
        CachedLayer cached = getOrUploadLayer(tm, d);
        if (cached == null) {
            return;
        }
        cached.lastUsedFrame = frameCounter;

        float nx = (float) n.x;
        float ny = (float) n.y;
        float nz = (float) n.z;
        int packedLight = computeSurfaceLight(level, pos, d.p0(), d.p1(), d.p2(), d.p3(), nx, ny, nz);
        quadsByPage.computeIfAbsent(cached.slot.page(), k -> new ArrayList<>())
                .add(new AtlasQuad(buildVerts(camPos, d, stackIndex, cached), packedLight, nx, ny, nz));
    }

    /** Вершины квада относительно камеры с тем же радиальным масштабом, что раньше давал poseStack (scale, затем translate). */
    private static float[] buildVerts(Vec3 camPos, GraffitiLayerData d, int stackIndex, CachedLayer cached) {
        BlockPos pos = d.blockPos();
        double scale = computeLayerCameraScale(stackIndex);
        double ox = pos.getX() - camPos.x;
        double oy = pos.getY() - camPos.y;
        double oz = pos.getZ() - camPos.z;
        float u0 = (float) cached.slot.x() / LayerAtlas.PAGE_SIZE;
        float v0 = (float) cached.slot.y() / LayerAtlas.PAGE_SIZE;
        float du = (float) cached.width / LayerAtlas.PAGE_SIZE;
        float dv = (float) cached.height / LayerAtlas.PAGE_SIZE;
        Vector3fc[] corners = {d.p0(), d.p1(), d.p2(), d.p3()};
        float[] out = new float[20];
        for (int i = 0; i < 4; i++) {
            Vector3fc p = corners[i];
            int o = i * 5;
            out[o] = (float) (scale * (ox + p.x()));
            out[o + 1] = (float) (scale * (oy + p.y()));
            out[o + 2] = (float) (scale * (oz + p.z()));
            out[o + 3] = u0 + CORNER_U[i] * du;
            out[o + 4] = v0 + CORNER_V[i] * dv;
        }
        return out;
    }

    private CachedLayer getOrUploadLayer(TextureManager tm, GraffitiLayerData d) {
        CachedLayer entry = layerCache.get(d.cacheKey());
        if (entry != null && (entry.width != d.width() || entry.height != d.height())) {
            freeSlot(tm, entry.slot);
            layerCache.remove(d.cacheKey());
            entry = null;
        }
        if (entry == null) {
            LayerAtlas.Slot slot = atlas.allocate(d.width(), d.height());
            if (slot == null) {
                return null;
            }
            ensurePageTexture(tm, slot.page());
            entry = new CachedLayer();
            entry.slot = slot;
            entry.width = d.width();
            entry.height = d.height();
            layerCache.put(d.cacheKey(), entry);
        }
        if (entry.uploadedRevision != d.revision()) {
            LayerAtlas.Page page = entry.slot.page();
            NativeImage img = page.texture.getPixels();
            int w = d.width();
            int h = d.height();
            int baseX = entry.slot.x();
            int baseY = entry.slot.y();
            int[] px = d.pixelsArgb();
            for (int y = 0; y < h; y++) {
                int rowOff = y * w;
                for (int x = 0; x < w; x++) {
                    img.setPixel(baseX + x, baseY + y, px[rowOff + x]);
                }
            }
            // shortcut: страница грузится в GPU целиком (4 МБ) раз в кадр, если что-то изменилось;
            // перейти на writeToTexture по подобласти, если живое рисование начнёт проседать.
            page.dirty = true;
            entry.uploadedRevision = d.revision();
        }
        return entry;
    }

    private static void ensurePageTexture(TextureManager tm, LayerAtlas.Page page) {
        if (page.texture != null) {
            return;
        }
        page.texId = Identifier.fromNamespaceAndPath("graffiti", "world/atlas_" + TEX_SEQ.incrementAndGet());
        String label = "graffiti_atlas_" + page.texId.getPath();
        page.texture = new DynamicTexture(() -> label, LayerAtlas.PAGE_SIZE, LayerAtlas.PAGE_SIZE, true);
        tm.register(page.texId, page.texture);
    }

    private void freeSlot(TextureManager tm, LayerAtlas.Slot slot) {
        LayerAtlas.Page emptied = atlas.free(slot);
        if (emptied != null) {
            releasePage(tm, emptied);
        }
    }

    private static void releasePage(TextureManager tm, LayerAtlas.Page page) {
        if (tm != null && page.texture != null) {
            tm.release(page.texId);
        }
        page.texture = null;
    }

    private void pruneIdleLayers(TextureManager tm) {
        compositeCache.values().removeIf(c -> frameCounter - c.lastUsedFrame > TEXTURE_IDLE_GC_FRAMES);
        if (layerCache.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, CachedLayer>> it = layerCache.entrySet().iterator();
        while (it.hasNext()) {
            CachedLayer entry = it.next().getValue();
            if (frameCounter - entry.lastUsedFrame > TEXTURE_IDLE_GC_FRAMES) {
                freeSlot(tm, entry.slot);
                it.remove();
            }
        }
    }

    private static int computeSurfaceLight(
            ClientLevel level,
            BlockPos pos,
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3,
            float nx,
            float ny,
            float nz) {
        double cx = 0.25 * (p0.x() + p1.x() + p2.x() + p3.x());
        double cy = 0.25 * (p0.y() + p1.y() + p2.y() + p3.y());
        double cz = 0.25 * (p0.z() + p1.z() + p2.z() + p3.z());
        BlockPos frontPos = BlockPos.containing(
                pos.getX() + cx + nx * 0.52,
                pos.getY() + cy + ny * 0.52,
                pos.getZ() + cz + nz * 0.52);
        int selfLight = LightCoordsUtil.getLightCoords(level, pos);
        int frontLight = LightCoordsUtil.getLightCoords(level, frontPos);
        return LightCoordsUtil.max(selfLight, frontLight);
    }

    static float computeLayerCameraScale(int stackIndex) {
        int clamped = Math.max(0, stackIndex);
        return (float) (1.0 - (BASE_CAMERA_Z_PULL + clamped * STACK_CAMERA_Z_STEP));
    }

    static boolean isQuadFrontFacing(Vec3 camPos, BlockPos pos, Vector3fc p0, Vec3 normal) {
        double dx = camPos.x - (pos.getX() + p0.x());
        double dy = camPos.y - (pos.getY() + p0.y());
        double dz = camPos.z - (pos.getZ() + p0.z());
        return normal.x * dx + normal.y * dy + normal.z * dz > -1e-4;
    }
}
