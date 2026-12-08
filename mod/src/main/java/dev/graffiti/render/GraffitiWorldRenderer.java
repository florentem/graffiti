package dev.graffiti.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.graffiti.mixin.FrustumAccessor;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.projection.SurfaceKey;
import dev.graffiti.projection.SurfaceProjectionCanvas;
import dev.graffiti.raycast.BakedModelCache;
import net.fabricmc.fabric.api.client.rendering.v1.InvalidateRenderStateCallback;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * High-performance 3D graffiti world renderer:
 * - Flattens stacked persisted layers per block surface into a single quad via LayerCompositor,
 *   while rendering active live strokes smoothly on top.
 * - Packs layer/composite textures into shared 1024x1024 dynamic texture atlases (1px extruded borders),
 *   rendering hundreds/thousands of layers in a single GPU draw call per atlas page.
 * - Uses partial sub-rectangle GPU uploads via CommandEncoder.writeToTexture on live strokes.
 * - Groups render entries by chunk with tight world-space AABBs and performs two-level Frustum culling.
 * - Caches BlockState hash validation and staggered 10Hz surface lighting with zero steady-state allocations.
 */
public final class GraffitiWorldRenderer {
    private static final int ATLAS_SIZE = GraffitiAtlasPacker.DEFAULT_ATLAS_SIZE;
    private static final int MAX_SCRATCH_IMAGES = 64;
    private static final double AABB_MARGIN = 0.02;
    private static final long LIGHT_REFRESH_INTERVAL_MS = 100L;
    private static final long LIGHT_REFRESH_STAGGER_MS = 12L;
    private static final int ATLAS_COMPACT_STALE_THRESHOLD = 128;

    private static final double BASE_CAMERA_Z_PULL = 0.00045;
    private static final double STACK_CAMERA_Z_STEP = 0.00025;
    private static final AtomicLong COMPOSITE_REVISION_SEQ = new AtomicLong(1L);

    private static final class AtlasPage {
        final Identifier texId;
        DynamicTexture texture;
        RenderType renderType;
        RenderEntry[] batchEntries = new RenderEntry[256];
        GraffitiAtlasPacker.Slot[] batchSlots = new GraffitiAtlasPacker.Slot[256];
        int[] batchLights = new int[256];
        int batchCount = 0;

        AtlasPage(Identifier texId) {
            this.texId = texId;
        }

        void addToBatch(RenderEntry entry, GraffitiAtlasPacker.Slot slot, int packedLight) {
            if (batchCount == batchEntries.length) {
                int nextCap = batchEntries.length * 2;
                batchEntries = Arrays.copyOf(batchEntries, nextCap);
                batchSlots = Arrays.copyOf(batchSlots, nextCap);
                batchLights = Arrays.copyOf(batchLights, nextCap);
            }
            batchEntries[batchCount] = entry;
            batchSlots[batchCount] = slot;
            batchLights[batchCount] = packedLight;
            batchCount++;
        }

        void clearBatch() {
            if (batchCount > 0) {
                Arrays.fill(batchEntries, 0, batchCount, null);
                Arrays.fill(batchSlots, 0, batchCount, null);
                batchCount = 0;
            }
        }
    }

    private static final class AtlasTile {
        final String cacheKey;
        final GraffitiAtlasPacker.Slot slot;
        long uploadedRevision = -1L;
        boolean valid = true;

        AtlasTile(String cacheKey, GraffitiAtlasPacker.Slot slot) {
            this.cacheKey = cacheKey;
            this.slot = slot;
        }
    }

    private static final class CachedComposite {
        final GraffitiLayerData[] inputs;
        final GraffitiLayerData composite;

        CachedComposite(GraffitiLayerData[] inputs, GraffitiLayerData composite) {
            this.inputs = inputs;
            this.composite = composite;
        }

        boolean matches(List<GraffitiLayerData> valid) {
            if (inputs.length != valid.size()) {
                return false;
            }
            for (int i = 0; i < inputs.length; i++) {
                if (inputs[i] != valid.get(i)) {
                    return false;
                }
            }
            return true;
        }
    }

    private static final class RenderEntry {
        final String entryKey;
        final SurfaceKey surfaceKey;
        final boolean isLive;
        final GraffitiLayerData[] stackLayers;
        final BlockPos pos;
        final int blockX;
        final int blockY;
        final int blockZ;
        final float layerScale;
        final double minX, minY, minZ, maxX, maxY, maxZ;
        final BlockPos frontLightPos;
        final int lightPhase;

        float p0x, p0y, p0z;
        float p1x, p1y, p1z;
        float p2x, p2y, p2z;
        float p3x, p3y, p3z;
        float nx, ny, nz;

        BlockState lastBlockState;
        GraffitiLayerData activeLayer;
        int cachedLight;
        long nextLightRefreshMs = Long.MIN_VALUE;
        boolean lightValid;
        AtlasTile atlasTile;

        RenderEntry(
                String entryKey,
                SurfaceKey surfaceKey,
                boolean isLive,
                GraffitiLayerData[] stackLayers,
                int stackIndex) {
            this.entryKey = entryKey;
            this.surfaceKey = surfaceKey;
            this.isLive = isLive;
            this.stackLayers = stackLayers;

            GraffitiLayerData primary = stackLayers[stackLayers.length - 1];
            this.pos = primary.blockPos();
            this.blockX = pos.getX();
            this.blockY = pos.getY();
            this.blockZ = pos.getZ();
            this.layerScale = computeLayerCameraScale(stackIndex);
            this.lightPhase = (int) ((pos.asLong() ^ (blockY * 31L)) & 7L);

            applyGeometry(primary);

            float lMinX = Float.POSITIVE_INFINITY;
            float lMinY = Float.POSITIVE_INFINITY;
            float lMinZ = Float.POSITIVE_INFINITY;
            float lMaxX = Float.NEGATIVE_INFINITY;
            float lMaxY = Float.NEGATIVE_INFINITY;
            float lMaxZ = Float.NEGATIVE_INFINITY;
            for (GraffitiLayerData d : stackLayers) {
                lMinX = Math.min(lMinX, min4(d.p0().x(), d.p1().x(), d.p2().x(), d.p3().x()));
                lMinY = Math.min(lMinY, min4(d.p0().y(), d.p1().y(), d.p2().y(), d.p3().y()));
                lMinZ = Math.min(lMinZ, min4(d.p0().z(), d.p1().z(), d.p2().z(), d.p3().z()));
                lMaxX = Math.max(lMaxX, max4(d.p0().x(), d.p1().x(), d.p2().x(), d.p3().x()));
                lMaxY = Math.max(lMaxY, max4(d.p0().y(), d.p1().y(), d.p2().y(), d.p3().y()));
                lMaxZ = Math.max(lMaxZ, max4(d.p0().z(), d.p1().z(), d.p2().z(), d.p3().z()));
            }
            this.minX = blockX + lMinX - AABB_MARGIN;
            this.minY = blockY + lMinY - AABB_MARGIN;
            this.minZ = blockZ + lMinZ - AABB_MARGIN;
            this.maxX = blockX + lMaxX + AABB_MARGIN;
            this.maxY = blockY + lMaxY + AABB_MARGIN;
            this.maxZ = blockZ + lMaxZ + AABB_MARGIN;

            double cx = 0.25 * (p0x + p1x + p2x + p3x);
            double cy = 0.25 * (p0y + p1y + p2y + p3y);
            double cz = 0.25 * (p0z + p1z + p2z + p3z);
            this.frontLightPos = BlockPos.containing(
                    blockX + cx + nx * 0.52,
                    blockY + cy + ny * 0.52,
                    blockZ + cz + nz * 0.52);
        }

        void applyGeometry(GraffitiLayerData d) {
            Vector3fc q0 = d.p0();
            Vector3fc q1 = d.p1();
            Vector3fc q2 = d.p2();
            Vector3fc q3 = d.p3();
            this.p0x = q0.x();
            this.p0y = q0.y();
            this.p0z = q0.z();
            this.p1x = q1.x();
            this.p1y = q1.y();
            this.p1z = q1.z();
            this.p2x = q2.x();
            this.p2y = q2.y();
            this.p2z = q2.z();
            this.p3x = q3.x();
            this.p3y = q3.y();
            this.p3z = q3.z();
            Vec3 n = d.normal();
            this.nx = (float) n.x;
            this.ny = (float) n.y;
            this.nz = (float) n.z;
        }

        boolean hasSameStackPointers(GraffitiLayerData[] other) {
            if (stackLayers.length != other.length) {
                return false;
            }
            for (int i = 0; i < stackLayers.length; i++) {
                if (stackLayers[i] != other[i]) {
                    return false;
                }
            }
            return true;
        }

        private static float min4(float a, float b, float c, float d) {
            return Math.min(Math.min(a, b), Math.min(c, d));
        }

        private static float max4(float a, float b, float c, float d) {
            return Math.max(Math.max(a, b), Math.max(c, d));
        }
    }

    private static final class ChunkBucket {
        final int chunkX;
        final int chunkZ;
        final double minX, minY, minZ, maxX, maxY, maxZ;
        final RenderEntry[] entries;

        ChunkBucket(int chunkX, int chunkZ, List<RenderEntry> list) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            double x0 = Double.POSITIVE_INFINITY;
            double y0 = Double.POSITIVE_INFINITY;
            double z0 = Double.POSITIVE_INFINITY;
            double x1 = Double.NEGATIVE_INFINITY;
            double y1 = Double.NEGATIVE_INFINITY;
            double z1 = Double.NEGATIVE_INFINITY;
            for (RenderEntry entry : list) {
                if (entry.minX < x0) x0 = entry.minX;
                if (entry.minY < y0) y0 = entry.minY;
                if (entry.minZ < z0) z0 = entry.minZ;
                if (entry.maxX > x1) x1 = entry.maxX;
                if (entry.maxY > y1) y1 = entry.maxY;
                if (entry.maxZ > z1) z1 = entry.maxZ;
            }
            this.minX = x0;
            this.minY = y0;
            this.minZ = z0;
            this.maxX = x1;
            this.maxY = y1;
            this.maxZ = z1;
            this.entries = list.toArray(new RenderEntry[0]);
        }
    }

    private final GraffitiWorldStore store;
    private final GraffitiAtlasPacker packer = new GraffitiAtlasPacker(ATLAS_SIZE);
    private final List<AtlasPage> atlasPages = new ArrayList<>();
    private final Map<String, AtlasTile> atlasTiles = new HashMap<>();
    private final Map<SurfaceKey, CachedComposite> compositeCache = new HashMap<>();
    private final Map<Long, NativeImage> scratchTileCache = new HashMap<>();

    private long cachedSnapshotVersion = -1L;
    private ChunkBucket[] cachedBuckets = new ChunkBucket[0];
    private Map<String, RenderEntry> entryByKey = new HashMap<>();
    private Set<SurfaceKey> activeSurfaceKeys = Set.of();
    private int activeEntryCount = 0;
    private boolean needsCompaction = false;

    public GraffitiWorldRenderer(GraffitiWorldStore store) {
        this.store = store;
    }

    public void registerEvents() {
        LevelRenderEvents.COLLECT_SUBMITS.register(this::onCollectSubmits);
        InvalidateRenderStateCallback.EVENT.register(this::releaseAllTextures);
    }

    public void releaseAllTextures() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && !mc.isSameThread()) {
            mc.execute(this::releaseAllTextures);
            return;
        }
        TextureManager tm = mc != null ? mc.getTextureManager() : null;
        for (AtlasPage page : atlasPages) {
            if (tm != null && page.texture != null) {
                tm.release(page.texId);
            }
            page.texture = null;
            page.renderType = null;
            page.clearBatch();
        }
        atlasPages.clear();
        for (AtlasTile tile : atlasTiles.values()) {
            tile.valid = false;
        }
        atlasTiles.clear();
        compositeCache.clear();
        packer.reset();
        for (NativeImage scratch : scratchTileCache.values()) {
            if (!scratch.isClosed()) {
                scratch.close();
            }
        }
        scratchTileCache.clear();
        for (RenderEntry entry : entryByKey.values()) {
            entry.atlasTile = null;
            entry.lightValid = false;
            entry.lastBlockState = null;
            entry.activeLayer = null;
        }
        needsCompaction = false;
    }

    private void onCollectSubmits(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        ClientLevel level = mc.level;
        TextureManager tm = mc.getTextureManager();

        GraffitiWorldStore.RenderSnapshot snapshot = store.getRenderSnapshot();
        List<GraffitiWorldStore.RenderableLayer> layers = snapshot.layers();
        if (layers.isEmpty()) {
            if (cachedBuckets.length > 0) {
                cachedBuckets = new ChunkBucket[0];
                entryByKey.clear();
                activeSurfaceKeys = Set.of();
                activeEntryCount = 0;
                cachedSnapshotVersion = snapshot.snapshotVersion();
            }
            if (atlasPages.size() > 1
                    || atlasTiles.size() > ATLAS_COMPACT_STALE_THRESHOLD
                    || compositeCache.size() > ATLAS_COMPACT_STALE_THRESHOLD) {
                compactAtlas(tm);
            }
            return;
        }

        if (snapshot.snapshotVersion() != cachedSnapshotVersion) {
            rebuildBuckets(snapshot);
        }

        if (needsCompaction
                || atlasTiles.size() > activeEntryCount + ATLAS_COMPACT_STALE_THRESHOLD
                || compositeCache.size() > activeSurfaceKeys.size() + ATLAS_COMPACT_STALE_THRESHOLD) {
            compactAtlas(tm);
        }

        CameraRenderState camState = context.levelState().cameraRenderState;
        Vec3 camPos = camState.pos;
        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        Frustum frustum = (camState.initialized && !camState.isPanoramicMode) ? camState.cullFrustum : null;
        long nowMs = System.currentTimeMillis();

        for (int p = 0; p < atlasPages.size(); p++) {
            atlasPages.get(p).clearBatch();
        }

        var chunkSource = level.getChunkSource();
        for (ChunkBucket bucket : cachedBuckets) {
            int chunkVis = -1;
            if (frustum != null) {
                chunkVis = ((FrustumAccessor) frustum).graffiti_cubeInFrustum(
                        bucket.minX, bucket.minY, bucket.minZ,
                        bucket.maxX, bucket.maxY, bucket.maxZ);
                if (chunkVis >= 0) {
                    continue;
                }
            }

            LevelChunk chunk = chunkSource.getChunk(bucket.chunkX, bucket.chunkZ, ChunkStatus.FULL, false);
            if (chunk == null) {
                continue;
            }

            boolean checkItemFrustum = (frustum != null && chunkVis == -1);
            RenderEntry[] entries = bucket.entries;
            for (int i = 0; i < entries.length; i++) {
                RenderEntry entry = entries[i];

                double dx = camX - (entry.blockX + entry.p0x);
                double dy = camY - (entry.blockY + entry.p0y);
                double dz = camZ - (entry.blockZ + entry.p0z);
                if (entry.nx * dx + entry.ny * dy + entry.nz * dz <= -1e-4) {
                    continue;
                }

                if (checkItemFrustum) {
                    int itemVis = ((FrustumAccessor) frustum).graffiti_cubeInFrustum(
                            entry.minX, entry.minY, entry.minZ,
                            entry.maxX, entry.maxY, entry.maxZ);
                    if (itemVis >= 0) {
                        continue;
                    }
                }

                BlockState state = chunk.getBlockState(entry.pos);
                GraffitiLayerData renderLayer = resolveActiveLayer(entry, state);
                if (renderLayer == null) {
                    continue;
                }

                if (!entry.lightValid || nowMs >= entry.nextLightRefreshMs) {
                    int selfLight = LightCoordsUtil.getLightCoords(level, entry.pos);
                    int frontLight = LightCoordsUtil.getLightCoords(level, entry.frontLightPos);
                    entry.cachedLight = LightCoordsUtil.max(selfLight, frontLight);
                    entry.nextLightRefreshMs = nowMs + LIGHT_REFRESH_INTERVAL_MS + entry.lightPhase * LIGHT_REFRESH_STAGGER_MS;
                    entry.lightValid = true;
                }

                AtlasTile tile = entry.atlasTile;
                if (tile == null || !tile.valid || tile.uploadedRevision != renderLayer.revision()) {
                    tile = getOrUploadTile(tm, renderLayer);
                    entry.atlasTile = tile;
                }
                if (tile == null) {
                    continue;
                }

                atlasPages.get(tile.slot.pageIndex()).addToBatch(entry, tile.slot, entry.cachedLight);
            }
        }

        PoseStack poseStack = context.poseStack();
        var collector = context.submitNodeCollector();
        for (int p = 0; p < atlasPages.size(); p++) {
            AtlasPage page = atlasPages.get(p);
            if (page.batchCount == 0 || page.renderType == null) {
                continue;
            }
            final int batchCount = page.batchCount;
            final RenderEntry[] batchEntries = Arrays.copyOf(page.batchEntries, batchCount);
            final GraffitiAtlasPacker.Slot[] batchSlots = Arrays.copyOf(page.batchSlots, batchCount);
            final int[] batchLights = Arrays.copyOf(page.batchLights, batchCount);

            collector.submitCustomGeometry(
                    poseStack,
                    page.renderType,
                    (pose, vc) -> {
                        for (int idx = 0; idx < batchCount; idx++) {
                            RenderEntry entry = batchEntries[idx];
                            GraffitiAtlasPacker.Slot slot = batchSlots[idx];
                            int packedLight = batchLights[idx];
                            float s = entry.layerScale;
                            float ox = (float) (entry.blockX - camX);
                            float oy = (float) (entry.blockY - camY);
                            float oz = (float) (entry.blockZ - camZ);
                            float nx = entry.nx;
                            float ny = entry.ny;
                            float nz = entry.nz;
                            float u0 = slot.u0();
                            float v0 = slot.v0();
                            float u1 = slot.u1();
                            float v1 = slot.v1();

                            vc.addVertex(pose, (ox + entry.p0x) * s, (oy + entry.p0y) * s, (oz + entry.p0z) * s)
                                    .setColor(255, 255, 255, 255)
                                    .setUv(u0, v0)
                                    .setOverlay(OverlayTexture.NO_OVERLAY)
                                    .setLight(packedLight)
                                    .setNormal(pose, nx, ny, nz);

                            vc.addVertex(pose, (ox + entry.p1x) * s, (oy + entry.p1y) * s, (oz + entry.p1z) * s)
                                    .setColor(255, 255, 255, 255)
                                    .setUv(u0, v1)
                                    .setOverlay(OverlayTexture.NO_OVERLAY)
                                    .setLight(packedLight)
                                    .setNormal(pose, nx, ny, nz);

                            vc.addVertex(pose, (ox + entry.p2x) * s, (oy + entry.p2y) * s, (oz + entry.p2z) * s)
                                    .setColor(255, 255, 255, 255)
                                    .setUv(u1, v1)
                                    .setOverlay(OverlayTexture.NO_OVERLAY)
                                    .setLight(packedLight)
                                    .setNormal(pose, nx, ny, nz);

                            vc.addVertex(pose, (ox + entry.p3x) * s, (oy + entry.p3y) * s, (oz + entry.p3z) * s)
                                    .setColor(255, 255, 255, 255)
                                    .setUv(u1, v0)
                                    .setOverlay(OverlayTexture.NO_OVERLAY)
                                    .setLight(packedLight)
                                    .setNormal(pose, nx, ny, nz);
                        }
                    });
        }
    }

    private GraffitiLayerData resolveActiveLayer(RenderEntry entry, BlockState state) {
        if (state == entry.lastBlockState && entry.lastBlockState != null) {
            return entry.activeLayer;
        }
        entry.lastBlockState = state;
        if (!BakedModelCache.isRenderableBlockState(state)) {
            applyResolvedLayer(entry, null);
            return null;
        }

        long currentHash = SurfaceProjectionCanvas.computeBlockStateHash(state);
        GraffitiLayerData[] stack = entry.stackLayers;
        GraffitiLayerData resolved;

        if (stack.length == 1) {
            GraffitiLayerData single = stack[0];
            resolved = (single.blockHash() == 0L || single.blockHash() == currentHash) ? single : null;
        } else {
            List<GraffitiLayerData> valid = new ArrayList<>(stack.length);
            for (GraffitiLayerData d : stack) {
                if (d.blockHash() == 0L || d.blockHash() == currentHash) {
                    valid.add(d);
                }
            }
            if (valid.isEmpty()) {
                resolved = null;
            } else if (valid.size() == 1) {
                resolved = valid.get(0);
            } else {
                resolved = getOrBuildComposite(entry.surfaceKey, valid);
            }
        }

        applyResolvedLayer(entry, resolved);
        return resolved;
    }

    private void applyResolvedLayer(RenderEntry entry, GraffitiLayerData resolved) {
        if (entry.activeLayer == resolved) {
            return;
        }
        entry.activeLayer = resolved;
        entry.lightValid = false;
        entry.atlasTile = null;
        if (resolved != null) {
            entry.applyGeometry(resolved);
            AtlasTile existingTile = atlasTiles.get(resolved.cacheKey());
            if (existingTile != null && existingTile.valid
                    && existingTile.slot.contentW() == resolved.width()
                    && existingTile.slot.contentH() == resolved.height()) {
                entry.atlasTile = existingTile;
            }
        }
    }

    private GraffitiLayerData getOrBuildComposite(SurfaceKey key, List<GraffitiLayerData> validBottomToTop) {
        CachedComposite cached = compositeCache.get(key);
        if (cached != null && cached.matches(validBottomToTop)) {
            return cached.composite;
        }
        GraffitiLayerData composite = buildCompositeData(key, validBottomToTop, COMPOSITE_REVISION_SEQ.incrementAndGet());
        compositeCache.put(key, new CachedComposite(validBottomToTop.toArray(new GraffitiLayerData[0]), composite));
        return composite;
    }

    static GraffitiLayerData buildCompositeData(
            SurfaceKey key,
            List<GraffitiLayerData> bottomToTop,
            long revision) {
        GraffitiLayerData top = bottomToTop.get(bottomToTop.size() - 1);
        int w = LayerCompositor.compositeWidth(bottomToTop);
        int h = LayerCompositor.compositeHeight(bottomToTop);
        return new GraffitiLayerData(
                "composite:" + key.packedPos() + ":" + key.surfaceId(),
                top.drawingId(),
                top.seq(),
                top.authorName(),
                top.blockPos(),
                top.surfaceId(),
                top.face(),
                top.p0(),
                top.p1(),
                top.p2(),
                top.p3(),
                top.normal(),
                w,
                h,
                top.blockHash(),
                LayerCompositor.composite(bottomToTop, w, h),
                revision);
    }

    private void rebuildBuckets(GraffitiWorldStore.RenderSnapshot snapshot) {
        List<GraffitiWorldStore.RenderableLayer> layers = snapshot.layers();

        Map<SurfaceKey, List<GraffitiLayerData>> staticStacks = new LinkedHashMap<>();
        List<GraffitiWorldStore.RenderableLayer> liveLayers = new ArrayList<>();
        Set<SurfaceKey> nextSurfaceKeys = new HashSet<>(layers.size());

        for (GraffitiWorldStore.RenderableLayer rl : layers) {
            GraffitiLayerData d = rl.data();
            SurfaceKey sKey = SurfaceKey.of(d.blockPos(), d.surfaceId());
            if (SurfaceProjectionCanvas.isLiveLayerKey(d.cacheKey())) {
                liveLayers.add(rl);
            } else {
                nextSurfaceKeys.add(sKey);
                staticStacks.computeIfAbsent(sKey, k -> new ArrayList<>(2)).add(d);
            }
        }

        Map<Long, List<RenderEntry>> byChunk = new LinkedHashMap<>();
        Map<String, RenderEntry> nextByKey = new HashMap<>(staticStacks.size() + liveLayers.size());
        int count = 0;

        for (Map.Entry<SurfaceKey, List<GraffitiLayerData>> st : staticStacks.entrySet()) {
            SurfaceKey sKey = st.getKey();
            GraffitiLayerData[] stackArr = st.getValue().toArray(new GraffitiLayerData[0]);
            String entryKey = "S:" + sKey.packedPos() + ":" + sKey.surfaceId();

            RenderEntry prev = entryByKey.get(entryKey);
            RenderEntry entry;
            if (prev != null && !prev.isLive && prev.hasSameStackPointers(stackArr)) {
                entry = prev;
            } else {
                entry = new RenderEntry(entryKey, sKey, false, stackArr, 0);
                if (prev != null && prev.pos.equals(entry.pos) && stackArr.length == 1 && prev.stackLayers.length == 1
                        && prev.stackLayers[0].blockHash() == stackArr[0].blockHash()) {
                    entry.cachedLight = prev.cachedLight;
                    entry.nextLightRefreshMs = prev.nextLightRefreshMs;
                    entry.lightValid = prev.lightValid;
                }
            }
            nextByKey.put(entryKey, entry);
            count++;

            long chunkKey = ChunkPos.pack(entry.blockX >> 4, entry.blockZ >> 4);
            byChunk.computeIfAbsent(chunkKey, k -> new ArrayList<>()).add(entry);
        }

        for (GraffitiWorldStore.RenderableLayer rl : liveLayers) {
            GraffitiLayerData d = rl.data();
            SurfaceKey sKey = SurfaceKey.of(d.blockPos(), d.surfaceId());
            String entryKey = d.cacheKey();
            int effectiveStack = staticStacks.containsKey(sKey) ? Math.max(1, rl.stackIndex()) : rl.stackIndex();
            float targetScale = computeLayerCameraScale(effectiveStack);

            RenderEntry prev = entryByKey.get(entryKey);
            RenderEntry entry;
            if (prev != null && prev.isLive && prev.stackLayers[0] == d
                    && Math.abs(prev.layerScale - targetScale) < 1e-7f) {
                entry = prev;
            } else {
                entry = new RenderEntry(entryKey, sKey, true, new GraffitiLayerData[]{d}, effectiveStack);
                if (prev != null && prev.pos.equals(entry.pos) && prev.stackLayers[0].blockHash() == d.blockHash()) {
                    entry.lastBlockState = prev.lastBlockState;
                    entry.cachedLight = prev.cachedLight;
                    entry.nextLightRefreshMs = prev.nextLightRefreshMs;
                    entry.lightValid = prev.lightValid;
                    if (prev.activeLayer != null) {
                        entry.activeLayer = d;
                    }
                }
                AtlasTile existingTile = atlasTiles.get(d.cacheKey());
                if (existingTile != null && existingTile.valid
                        && existingTile.slot.contentW() == d.width()
                        && existingTile.slot.contentH() == d.height()) {
                    entry.atlasTile = existingTile;
                }
            }
            nextByKey.put(entryKey, entry);
            count++;

            long chunkKey = ChunkPos.pack(entry.blockX >> 4, entry.blockZ >> 4);
            byChunk.computeIfAbsent(chunkKey, k -> new ArrayList<>()).add(entry);
        }

        ChunkBucket[] buckets = new ChunkBucket[byChunk.size()];
        int idx = 0;
        for (Map.Entry<Long, List<RenderEntry>> e : byChunk.entrySet()) {
            long packed = e.getKey();
            buckets[idx++] = new ChunkBucket(ChunkPos.getX(packed), ChunkPos.getZ(packed), e.getValue());
        }

        this.cachedBuckets = buckets;
        this.entryByKey = nextByKey;
        this.activeSurfaceKeys = nextSurfaceKeys;
        this.activeEntryCount = count;
        this.cachedSnapshotVersion = snapshot.snapshotVersion();
    }

    private void compactAtlas(TextureManager tm) {
        for (AtlasTile tile : atlasTiles.values()) {
            tile.valid = false;
        }
        atlasTiles.clear();
        packer.reset();
        compositeCache.keySet().retainAll(activeSurfaceKeys);
        for (RenderEntry entry : entryByKey.values()) {
            entry.atlasTile = null;
        }
        // Reclaim VRAM/native RAM for overflow pages > 0; keep page 0 to avoid reallocating on the current frame.
        for (int p = atlasPages.size() - 1; p >= 1; p--) {
            AtlasPage extra = atlasPages.remove(p);
            if (tm != null && extra.texture != null) {
                tm.release(extra.texId);
            }
            extra.texture = null;
            extra.renderType = null;
            extra.clearBatch();
        }
        needsCompaction = false;
        wastedAtlasSlots = 0;
        wastedAtlasPixels = 0L;
    }

    private int wastedAtlasSlots = 0;
    private long wastedAtlasPixels = 0L;
    private static final long ATLAS_COMPACT_WASTED_PIXELS_THRESHOLD = 262_144L;

    private AtlasTile getOrUploadTile(TextureManager tm, GraffitiLayerData d) {
        int w = d.width();
        int h = d.height();
        if (w <= 0 || h <= 0 || w + GraffitiAtlasPacker.BORDER_PX * 2 > ATLAS_SIZE
                || h + GraffitiAtlasPacker.BORDER_PX * 2 > ATLAS_SIZE) {
            return null;
        }

        AtlasTile tile = atlasTiles.get(d.cacheKey());
        if (tile != null) {
            AtlasPage existingPage = tile.slot.pageIndex() < atlasPages.size()
                    ? atlasPages.get(tile.slot.pageIndex())
                    : null;
            if (!tile.valid
                    || tile.slot.contentW() != w
                    || tile.slot.contentH() != h
                    || existingPage == null
                    || existingPage.texture == null
                    || existingPage.texture.getTexture() == null
                    || existingPage.texture.getTexture().isClosed()) {
                tile.valid = false;
                wastedAtlasSlots++;
                wastedAtlasPixels += (long) tile.slot.contentW() * tile.slot.contentH();
                if (wastedAtlasSlots >= ATLAS_COMPACT_STALE_THRESHOLD
                        || wastedAtlasPixels >= ATLAS_COMPACT_WASTED_PIXELS_THRESHOLD) {
                    needsCompaction = true;
                }
                atlasTiles.remove(d.cacheKey());
                tile = null;
            }
        }

        if (tile == null) {
            int pagesBefore = packer.pageCount();
            GraffitiAtlasPacker.Slot slot = packer.allocate(w, h);
            if (slot.pageIndex() > 0 && slot.pageIndex() >= pagesBefore && atlasTiles.size() > activeEntryCount) {
                needsCompaction = true;
            }
            ensureAtlasPage(tm, slot.pageIndex());
            tile = new AtlasTile(d.cacheKey(), slot);
            atlasTiles.put(d.cacheKey(), tile);
        }

        if (tile.uploadedRevision != d.revision()) {
            AtlasPage page = atlasPages.get(tile.slot.pageIndex());
            NativeImage tileImg = getScratchTile(tile.slot.allocW(), tile.slot.allocH());
            GraffitiAtlasPacker.fillPaddedTile(d.pixelsArgb(), w, h, tileImg::setPixel);
            RenderSystem.getDevice().createCommandEncoder().writeToTexture(
                    page.texture.getTexture(),
                    tileImg,
                    0,
                    0,
                    tile.slot.allocX(),
                    tile.slot.allocY());
            tile.uploadedRevision = d.revision();
        }
        return tile;
    }

    private void ensureAtlasPage(TextureManager tm, int pageIndex) {
        while (atlasPages.size() <= pageIndex) {
            int idx = atlasPages.size();
            Identifier texId = Identifier.fromNamespaceAndPath("graffiti", "world/atlas_page_" + idx);
            AtlasPage page = new AtlasPage(texId);
            String label = "graffiti_world_atlas_page_" + idx;
            page.texture = new DynamicTexture(() -> label, ATLAS_SIZE, ATLAS_SIZE, true);
            page.texture.upload();
            tm.register(texId, page.texture);
            page.renderType = RenderTypes.entityCutoutZOffset(texId, false);
            atlasPages.add(page);
        }
        AtlasPage page = atlasPages.get(pageIndex);
        if (page.texture == null || page.texture.getTexture() == null || page.texture.getTexture().isClosed()) {
            if (page.texture != null) {
                tm.release(page.texId);
            }
            String label = "graffiti_world_atlas_page_" + pageIndex;
            page.texture = new DynamicTexture(() -> label, ATLAS_SIZE, ATLAS_SIZE, true);
            page.texture.upload();
            tm.register(page.texId, page.texture);
            page.renderType = RenderTypes.entityCutoutZOffset(page.texId, false);
        }
    }

    private NativeImage getScratchTile(int allocW, int allocH) {
        long key = (((long) allocW) << 32) | (allocH & 0xFFFFFFFFL);
        NativeImage existing = scratchTileCache.get(key);
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        if (scratchTileCache.size() >= MAX_SCRATCH_IMAGES) {
            for (NativeImage img : scratchTileCache.values()) {
                if (!img.isClosed()) {
                    img.close();
                }
            }
            scratchTileCache.clear();
        }
        NativeImage created = new NativeImage(allocW, allocH, false);
        scratchTileCache.put(key, created);
        return created;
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

    static org.joml.Vector3f transformVertex(Vec3 camPos, BlockPos pos, Vector3fc local, float layerScale) {
        float ox = (float) (pos.getX() - camPos.x);
        float oy = (float) (pos.getY() - camPos.y);
        float oz = (float) (pos.getZ() - camPos.z);
        return new org.joml.Vector3f(
                (ox + local.x()) * layerScale,
                (oy + local.y()) * layerScale,
                (oz + local.z()) * layerScale);
    }
}
