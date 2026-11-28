package dev.graffiti.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.projection.SurfaceProjectionCanvas;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 3D-рендерер граффити прямо на квадах моделей блоков в мире (живой черновик + локальные и серверные рисунки).
 * Использует LevelRenderEvents.COLLECT_SUBMITS и RenderTypes.entityCutoutZOffset,
 * обеспечивая глубину, затенение по освещённости мира и отсутствие Z-fighting.
 */
public final class GraffitiWorldRenderer {
    private static final class CachedGpuTexture {
        final Identifier texId;
        DynamicTexture texture;
        int width;
        int height;
        long uploadedRevision = -1L;
        long lastUsedFrame;

        CachedGpuTexture(Identifier texId) {
            this.texId = texId;
        }
    }

    private static final AtomicInteger TEX_SEQ = new AtomicInteger();
    // Постоянное радиальное масштабирование к камере (дополнительно к VIEW_OFFSET_Z_LAYERING):
    // исключает Z-fighting без смещения вдоль нормали, поэтому на внешних углах нет щелей.
    private static final double BASE_CAMERA_Z_PULL = 0.00045;
    private static final double STACK_CAMERA_Z_STEP = 0.00025;
    private static final long TEXTURE_IDLE_GC_FRAMES = 180L;

    private final GraffitiWorldStore store;
    private final Map<String, CachedGpuTexture> textureCache = new HashMap<>();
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
        for (CachedGpuTexture entry : textureCache.values()) {
            if (tm != null && entry.texture != null) {
                tm.release(entry.texId);
            }
            entry.texture = null;
        }
        textureCache.clear();
    }

    private void onCollectSubmits(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        ClientLevel level = mc.level;
        frameCounter++;

        List<GraffitiWorldStore.RenderableLayer> layers = store.collectRenderableLayers();
        if (layers.isEmpty()) {
            pruneIdleTextures(mc.getTextureManager());
            return;
        }

        Vec3 camPos = context.levelState().cameraRenderState.pos;
        PoseStack poseStack = context.poseStack();
        TextureManager tm = mc.getTextureManager();

        for (GraffitiWorldStore.RenderableLayer rl : layers) {
            GraffitiLayerData d = rl.data();
            BlockPos pos = d.blockPos();
            if (!level.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
                continue;
            }
            BlockState state = level.getBlockState(pos);
            if (state.isAir()) {
                continue;
            }
            if (d.blockHash() != 0L && SurfaceProjectionCanvas.computeBlockStateHash(state) != d.blockHash()) {
                continue;
            }

            Vec3 n = d.normal();
            Vector3fc p0 = d.p0();
            if (!isQuadFrontFacing(camPos, pos, p0, n)) {
                continue;
            }

            CachedGpuTexture gpuTex = getOrUploadTexture(tm, d);
            gpuTex.lastUsedFrame = frameCounter;

            float nx = (float) n.x;
            float ny = (float) n.y;
            float nz = (float) n.z;
            float layerScale = computeLayerCameraScale(rl.stackIndex());

            int packedLight = computeSurfaceLight(level, pos, d.p0(), d.p1(), d.p2(), d.p3(), nx, ny, nz);

            poseStack.pushPose();
            poseStack.scale(layerScale, layerScale, layerScale);
            poseStack.translate(
                    pos.getX() - camPos.x,
                    pos.getY() - camPos.y,
                    pos.getZ() - camPos.z);

            Vector3fc p1 = d.p1();
            Vector3fc p2 = d.p2();
            Vector3fc p3 = d.p3();

            context.submitNodeCollector().submitCustomGeometry(
                    poseStack,
                    RenderTypes.entityCutoutZOffset(gpuTex.texId, false),
                    (pose, vc) -> {
                        vc.addVertex(pose, p0.x(), p0.y(), p0.z())
                                .setColor(255, 255, 255, 255)
                                .setUv(0.0f, 0.0f)
                                .setOverlay(OverlayTexture.NO_OVERLAY)
                                .setLight(packedLight)
                                .setNormal(pose, nx, ny, nz);

                        vc.addVertex(pose, p1.x(), p1.y(), p1.z())
                                .setColor(255, 255, 255, 255)
                                .setUv(0.0f, 1.0f)
                                .setOverlay(OverlayTexture.NO_OVERLAY)
                                .setLight(packedLight)
                                .setNormal(pose, nx, ny, nz);

                        vc.addVertex(pose, p2.x(), p2.y(), p2.z())
                                .setColor(255, 255, 255, 255)
                                .setUv(1.0f, 1.0f)
                                .setOverlay(OverlayTexture.NO_OVERLAY)
                                .setLight(packedLight)
                                .setNormal(pose, nx, ny, nz);

                        vc.addVertex(pose, p3.x(), p3.y(), p3.z())
                                .setColor(255, 255, 255, 255)
                                .setUv(1.0f, 0.0f)
                                .setOverlay(OverlayTexture.NO_OVERLAY)
                                .setLight(packedLight)
                                .setNormal(pose, nx, ny, nz);
                    });

            poseStack.popPose();
        }

        pruneIdleTextures(tm);
    }

    private CachedGpuTexture getOrUploadTexture(TextureManager tm, GraffitiLayerData d) {
        CachedGpuTexture entry = textureCache.get(d.cacheKey());
        if (entry != null && (entry.width != d.width() || entry.height != d.height())) {
            if (entry.texture != null) {
                tm.release(entry.texId);
                entry.texture = null;
            }
            entry.uploadedRevision = -1L;
        }
        if (entry == null) {
            int id = TEX_SEQ.incrementAndGet();
            Identifier texId = Identifier.fromNamespaceAndPath("graffiti", "world/layer_" + id);
            entry = new CachedGpuTexture(texId);
            textureCache.put(d.cacheKey(), entry);
        }
        if (entry.texture == null) {
            entry.width = d.width();
            entry.height = d.height();
            String label = "graffiti_world_" + entry.texId.getPath();
            entry.texture = new DynamicTexture(() -> label, d.width(), d.height(), true);
            tm.register(entry.texId, entry.texture);
            entry.uploadedRevision = -1L;
        }
        if (entry.uploadedRevision != d.revision()) {
            NativeImage img = entry.texture.getPixels();
            int w = d.width();
            int h = d.height();
            int[] px = d.pixelsArgb();
            for (int y = 0; y < h; y++) {
                int rowOff = y * w;
                for (int x = 0; x < w; x++) {
                    img.setPixel(x, y, px[rowOff + x]);
                }
            }
            entry.texture.upload();
            entry.uploadedRevision = d.revision();
        }
        return entry;
    }

    private void pruneIdleTextures(TextureManager tm) {
        if (textureCache.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, CachedGpuTexture>> it = textureCache.entrySet().iterator();
        while (it.hasNext()) {
            CachedGpuTexture entry = it.next().getValue();
            if (frameCounter - entry.lastUsedFrame > TEXTURE_IDLE_GC_FRAMES) {
                if (entry.texture != null) {
                    tm.release(entry.texId);
                }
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
