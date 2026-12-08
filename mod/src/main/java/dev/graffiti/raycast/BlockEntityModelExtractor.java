package dev.graffiti.raycast;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.graffiti.mixin.RenderSetupAccessor;
import dev.graffiti.mixin.RenderTypeAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Извлекает актуальную 3D-геометрию и текстуры любых BlockEntity (черепа и головы игроков,
 * сундуки всех типов, таблички, знамёна, шалкеры, декоративные горшки, колокола, книги и др.)
 * через штатный конвейер Minecraft BlockEntityRenderDispatcher -> SubmitNodeCollector.
 */
public final class BlockEntityModelExtractor {
    private static final ClassValue<Optional<Method>> LOCATION_METHOD_CACHE = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            try {
                Method m = type.getDeclaredMethod("location");
                m.setAccessible(true);
                return Optional.of(m);
            } catch (Throwable ignored) {
                return Optional.empty();
            }
        }
    };

    public record CapturedQuad(
            Vector3f p0, float u0, float v0,
            Vector3f p1, float u1, float v1,
            Vector3f p2, float u2, float v2,
            Vector3f p3, float u3, float v3) {
    }

    private BlockEntityModelExtractor() {
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static List<BakedModelCache.ModelSurface> extractSurfaces(
            Minecraft client,
            ClientLevel level,
            BlockPos pos,
            BlockEntity blockEntity,
            int startSurfaceId) {
        if (client == null || level == null || pos == null || blockEntity == null) {
            return List.of();
        }
        BlockEntityRenderDispatcher dispatcher = client.getBlockEntityRenderDispatcher();
        if (dispatcher == null) {
            return List.of();
        }
        BlockEntityRenderer renderer = dispatcher.getRenderer(blockEntity);
        if (renderer == null) {
            return List.of();
        }

        Vec3 camPos = client.gameRenderer != null && client.gameRenderer.mainCamera() != null
                ? client.gameRenderer.mainCamera().position()
                : Vec3.atCenterOf(pos);
        float partialTick = client.getDeltaTracker() != null
                ? client.getDeltaTracker().getGameTimeDeltaPartialTick(false)
                : 0.0f;

        List<BakedModelCache.ModelSurface> out = new ArrayList<>();
        Set<String> seenQuadGeometry = new HashSet<>();
        int[] nextSurfaceId = {startSurfaceId};

        try {
            BlockEntityRenderState renderState = renderer.createRenderState();
            renderer.extractRenderState(blockEntity, renderState, partialTick, camPos, null);

            CameraRenderState cameraState = new CameraRenderState();
            cameraState.pos = camPos;
            cameraState.blockPos = pos;
            cameraState.orientation = new Quaternionf();

            PoseStack poseStack = new PoseStack();
            RecordingCollector collector = new RecordingCollector(
                    client, out, seenQuadGeometry, nextSurfaceId);
            renderer.submit(renderState, poseStack, collector, cameraState);
        } catch (Throwable ignored) {
            // Защита от нестандартных BlockEntityRenderer модов/особых состояний.
        }
        return out;
    }

    /**
     * Нормализует 4 вершины квада к CCW-обходу относительно переданной нормали и отфильтровывает вырожденные полигоны.
     */
    public static CapturedQuad buildNormalizedQuad(
            float x0, float y0, float z0, float u0, float v0, float nx0, float ny0, float nz0,
            float x1, float y1, float z1, float u1, float v1, float nx1, float ny1, float nz1,
            float x2, float y2, float z2, float u2, float v2, float nx2, float ny2, float nz2,
            float x3, float y3, float z3, float u3, float v3, float nx3, float ny3, float nz3) {
        Vector3f p0 = new Vector3f(x0, y0, z0);
        Vector3f p1 = new Vector3f(x1, y1, z1);
        Vector3f p2 = new Vector3f(x2, y2, z2);
        Vector3f p3 = new Vector3f(x3, y3, z3);

        float e1x = p1.x - p0.x, e1y = p1.y - p0.y, e1z = p1.z - p0.z;
        float e2x = p2.x - p0.x, e2y = p2.y - p0.y, e2z = p2.z - p0.z;
        float e3x = p3.x - p0.x, e3y = p3.y - p0.y, e3z = p3.z - p0.z;

        float gnx = e1y * e2z - e1z * e2y;
        float gny = e1z * e2x - e1x * e2z;
        float gnz = e1x * e2y - e1y * e2x;

        float c2x = e2y * e3z - e2z * e3y;
        float c2y = e2z * e3x - e2x * e3z;
        float c2z = e2x * e3y - e2y * e3x;
        double area2 = Math.sqrt(gnx * gnx + gny * gny + gnz * gnz) + Math.sqrt(c2x * c2x + c2y * c2y + c2z * c2z);
        if (area2 < 1e-6) {
            return null;
        }

        float snx = nx0 + nx1 + nx2 + nx3;
        float sny = ny0 + ny1 + ny2 + ny3;
        float snz = nz0 + nz1 + nz2 + nz3;
        float snLenSq = snx * snx + sny * sny + snz * snz;
        if (snLenSq > 1e-8f) {
            float dot = gnx * snx + gny * sny + gnz * snz;
            if (dot < 0.0f) {
                return new CapturedQuad(
                        p0, u0, v0,
                        p3, u3, v3,
                        p2, u2, v2,
                        p1, u1, v1);
            }
        }
        return new CapturedQuad(
                p0, u0, v0,
                p1, u1, v1,
                p2, u2, v2,
                p3, u3, v3);
    }

    private static Identifier extractPrimaryTexture(RenderType renderType) {
        if (renderType == null) {
            return null;
        }
        try {
            RenderSetup setup = ((RenderTypeAccessor) renderType).graffiti_getState();
            if (setup == null) {
                return null;
            }
            Map<String, ?> textures = ((RenderSetupAccessor) (Object) setup).graffiti_getTextures();
            if (textures == null || textures.isEmpty()) {
                return null;
            }
            Object binding = textures.get("Sampler0");
            if (binding == null) {
                binding = textures.values().iterator().next();
            }
            if (binding == null) {
                return null;
            }
            Method locMethod = LOCATION_METHOD_CACHE.get(binding.getClass()).orElse(null);
            if (locMethod == null) {
                return null;
            }
            Object res = locMethod.invoke(binding);
            return res instanceof Identifier id ? id : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void appendCapturedQuad(
            List<BakedModelCache.ModelSurface> out,
            Set<String> seenQuadGeometry,
            int[] nextSurfaceId,
            CapturedQuad q,
            TextureAtlasSprite sprite,
            Identifier directTexId,
            int width,
            int height,
            int tintIndex) {
        if (q == null || width <= 0 || height <= 0) {
            return;
        }
        String dedupKey = quantizeKey(q.p0(), q.p1(), q.p2(), q.p3());
        if (!seenQuadGeometry.add(dedupKey)) {
            return;
        }
        out.add(new BakedModelCache.ModelSurface(
                nextSurfaceId[0]++,
                null,
                q.p0(), q.p1(), q.p2(), q.p3(),
                q.u0(), q.v0(), q.u1(), q.v1(), q.u2(), q.v2(), q.u3(), q.v3(),
                sprite,
                directTexId,
                width,
                height,
                tintIndex));
    }

    private static void appendBakedQuads(
            List<BakedQuad> quads,
            Matrix4f matrix,
            List<BakedModelCache.ModelSurface> out,
            Set<String> seenQuadGeometry,
            int[] nextSurfaceId) {
        if (quads == null || quads.isEmpty()) {
            return;
        }
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (sprite == null) {
                continue;
            }
            SpriteContents contents = sprite.contents();
            if (contents == null || contents.width() <= 0 || contents.height() <= 0) {
                continue;
            }
            Vector3f p0 = matrix.transformPosition(quad.position0(), new Vector3f());
            Vector3f p1 = matrix.transformPosition(quad.position1(), new Vector3f());
            Vector3f p2 = matrix.transformPosition(quad.position2(), new Vector3f());
            Vector3f p3 = matrix.transformPosition(quad.position3(), new Vector3f());
            String dedupKey = quantizeKey(p0, p1, p2, p3);
            if (!seenQuadGeometry.add(dedupKey)) {
                continue;
            }
            out.add(new BakedModelCache.ModelSurface(
                    nextSurfaceId[0]++,
                    null,
                    p0, p1, p2, p3,
                    UVPair.unpackU(quad.packedUV0()), UVPair.unpackV(quad.packedUV0()),
                    UVPair.unpackU(quad.packedUV1()), UVPair.unpackV(quad.packedUV1()),
                    UVPair.unpackU(quad.packedUV2()), UVPair.unpackV(quad.packedUV2()),
                    UVPair.unpackU(quad.packedUV3()), UVPair.unpackV(quad.packedUV3()),
                    sprite,
                    null,
                    contents.width(),
                    contents.height(),
                    quad.materialInfo().tintIndex()));
        }
    }

    private static String quantizeKey(Vector3fc a, Vector3fc b, Vector3fc c, Vector3fc d) {
        return Math.round(a.x() * 4096f) + "," + Math.round(a.y() * 4096f) + "," + Math.round(a.z() * 4096f)
                + ";" + Math.round(b.x() * 4096f) + "," + Math.round(b.y() * 4096f) + "," + Math.round(b.z() * 4096f)
                + ";" + Math.round(c.x() * 4096f) + "," + Math.round(c.y() * 4096f) + "," + Math.round(c.z() * 4096f)
                + ";" + Math.round(d.x() * 4096f) + "," + Math.round(d.y() * 4096f) + "," + Math.round(d.z() * 4096f);
    }

    private static final class RecordingCollector implements SubmitNodeCollector {
        private final Minecraft client;
        private final List<BakedModelCache.ModelSurface> out;
        private final Set<String> seenQuadGeometry;
        private final int[] nextSurfaceId;

        RecordingCollector(
                Minecraft client,
                List<BakedModelCache.ModelSurface> out,
                Set<String> seenQuadGeometry,
                int[] nextSurfaceId) {
            this.client = client;
            this.out = out;
            this.seenQuadGeometry = seenQuadGeometry;
            this.nextSurfaceId = nextSurfaceId;
        }

        @Override
        public OrderedSubmitNodeCollector order(int order) {
            return this;
        }

        @Override
        public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
        }

        @Override
        public void submitNameTag(PoseStack poseStack, Vec3 offset, int yOffset, Component text, boolean seeThrough, int light, CameraRenderState cameraState) {
        }

        @Override
        public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence text, boolean dropShadow, Font.DisplayMode displayMode, int backgroundColor, int packedLight, int color, int outlineColor) {
        }

        @Override
        public void submitTextBackground(PoseStack poseStack, float minX, float minY, float maxX, float maxY, int color, Font.DisplayMode displayMode, int packedLight) {
        }

        @Override
        public void submitFlame(PoseStack poseStack, EntityRenderState state, Quaternionf rotation) {
        }

        @Override
        public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
        }

        @Override
        public <S> void submitModel(
                Model<? super S> model,
                S state,
                PoseStack poseStack,
                RenderType renderType,
                int light,
                int overlay,
                int tintedColor,
                UvMapping uvMapping,
                int outlineColor) {
            if (model == null) {
                return;
            }
            TextureAtlasSprite sprite = uvMapping instanceof TextureAtlasSprite s ? s : null;
            Identifier directTexId = sprite == null ? extractPrimaryTexture(renderType) : null;
            if (sprite == null && directTexId == null) {
                return;
            }

            int texW;
            int texH;
            if (sprite != null) {
                SpriteContents sc = sprite.contents();
                if (sc == null || sc.width() <= 0 || sc.height() <= 0) {
                    return;
                }
                texW = sc.width();
                texH = sc.height();
            } else {
                int[] dims = TexturePixelLookup.getDirectTextureSize(client, directTexId);
                texW = dims[0];
                texH = dims[1];
            }

            QuadCaptureConsumer rawConsumer = new QuadCaptureConsumer(
                    out, seenQuadGeometry, nextSurfaceId, sprite, directTexId, texW, texH);
            VertexConsumer wrapped = uvMapping != null ? uvMapping.wrap(rawConsumer) : rawConsumer;
            model.setupAnim(state);
            model.renderToBuffer(poseStack, wrapped, light, overlay, tintedColor);
            rawConsumer.flushPending();
        }

        @Override
        public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType, int light, int overlay, int tintedColor, ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
        }

        @Override
        public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState state, int outlineColor) {
        }

        @Override
        public void submitBlockModel(
                PoseStack poseStack,
                RenderType renderType,
                List<BlockStateModelPart> parts,
                int[] tintLayers,
                int light,
                int overlay,
                int outlineColor) {
            if (parts == null || parts.isEmpty()) {
                return;
            }
            Matrix4f matrix = new Matrix4f(poseStack.last().pose());
            for (BlockStateModelPart part : parts) {
                appendBakedQuads(part.getQuads(null), matrix, out, seenQuadGeometry, nextSurfaceId);
                for (Direction dir : Direction.values()) {
                    appendBakedQuads(part.getQuads(dir), matrix, out, seenQuadGeometry, nextSurfaceId);
                }
            }
        }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress, boolean something) {
        }

        @Override
        public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color, float width, boolean depth) {
        }

        @Override
        public void submitItem(
                PoseStack poseStack,
                ItemDisplayContext displayContext,
                int light,
                int overlay,
                int outlineColor,
                int[] tintLayers,
                ItemQuads itemQuads,
                ItemStackRenderState.FoilType foilType) {
            if (itemQuads == null || itemQuads.isEmpty()) {
                return;
            }
            Matrix4f matrix = new Matrix4f(poseStack.last().pose());
            appendBakedQuads(itemQuads.all(), matrix, out, seenQuadGeometry, nextSurfaceId);
        }

        @Override
        public void submitCustomGeometry(
                PoseStack poseStack,
                RenderType renderType,
                CustomGeometryRenderer customGeometryRenderer) {
            if (customGeometryRenderer == null) {
                return;
            }
            Identifier directTexId = extractPrimaryTexture(renderType);
            if (directTexId == null) {
                return;
            }
            int[] dims = TexturePixelLookup.getDirectTextureSize(client, directTexId);
            QuadCaptureConsumer consumer = new QuadCaptureConsumer(
                    out, seenQuadGeometry, nextSurfaceId, null, directTexId, dims[0], dims[1]);
            customGeometryRenderer.render(poseStack.last(), consumer);
            consumer.flushPending();
        }

        @Override
        public void submitQuadParticleGroup(QuadParticleRenderState state) {
        }

        @Override
        public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState cameraState, boolean depthTest) {
        }
    }

    private static final class QuadCaptureConsumer implements VertexConsumer {
        private final List<BakedModelCache.ModelSurface> out;
        private final Set<String> seenQuadGeometry;
        private final int[] nextSurfaceId;
        private final TextureAtlasSprite sprite;
        private final Identifier directTexId;
        private final int width;
        private final int height;

        private final float[] vx = new float[4];
        private final float[] vy = new float[4];
        private final float[] vz = new float[4];
        private final float[] vu = new float[4];
        private final float[] vv = new float[4];
        private final float[] vnx = new float[4];
        private final float[] vny = new float[4];
        private final float[] vnz = new float[4];
        private int count = 0;
        private int activeIdx = -1;

        QuadCaptureConsumer(
                List<BakedModelCache.ModelSurface> out,
                Set<String> seenQuadGeometry,
                int[] nextSurfaceId,
                TextureAtlasSprite sprite,
                Identifier directTexId,
                int width,
                int height) {
            this.out = out;
            this.seenQuadGeometry = seenQuadGeometry;
            this.nextSurfaceId = nextSurfaceId;
            this.sprite = sprite;
            this.directTexId = directTexId;
            this.width = width;
            this.height = height;
        }

        void flushPending() {
            if (count == 4) {
                CapturedQuad q = buildNormalizedQuad(
                        vx[0], vy[0], vz[0], vu[0], vv[0], vnx[0], vny[0], vnz[0],
                        vx[1], vy[1], vz[1], vu[1], vv[1], vnx[1], vny[1], vnz[1],
                        vx[2], vy[2], vz[2], vu[2], vv[2], vnx[2], vny[2], vnz[2],
                        vx[3], vy[3], vz[3], vu[3], vv[3], vnx[3], vny[3], vnz[3]);
                appendCapturedQuad(out, seenQuadGeometry, nextSurfaceId, q, sprite, directTexId, width, height, -1);
                count = 0;
                activeIdx = -1;
            }
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (count == 4) {
                flushPending();
            }
            activeIdx = count++;
            vx[activeIdx] = x;
            vy[activeIdx] = y;
            vz[activeIdx] = z;
            vu[activeIdx] = 0.0f;
            vv[activeIdx] = 0.0f;
            vnx[activeIdx] = 0.0f;
            vny[activeIdx] = 0.0f;
            vnz[activeIdx] = 0.0f;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return this;
        }

        @Override
        public VertexConsumer setColor(int argb) {
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            if (activeIdx >= 0) {
                vu[activeIdx] = u;
                vv[activeIdx] = v;
            }
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float nx, float ny, float nz) {
            if (activeIdx >= 0) {
                vnx[activeIdx] = nx;
                vny[activeIdx] = ny;
                vnz[activeIdx] = nz;
            }
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }
}
