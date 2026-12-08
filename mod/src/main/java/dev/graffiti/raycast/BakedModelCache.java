package dev.graffiti.raycast;

import net.fabricmc.fabric.api.client.rendering.v1.InvalidateRenderStateCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Извлекает и кэширует треугольные/четырёхугольные квады BakedQuad 3D-моделей блоков
 * и модели BlockEntity (черепа, головы, сундуки, таблички, знамёна и др.)
 * с учётом случайного смещения state.getOffset и отсечения соседних закрытых граней.
 */
public final class BakedModelCache {
    public record ModelSurface(
            int surfaceId,
            Direction cullDirection,
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3,
            float u0,
            float v0,
            float u1,
            float v1,
            float u2,
            float v2,
            float u3,
            float v3,
            TextureAtlasSprite sprite,
            Identifier directTextureId,
            int spriteWidth,
            int spriteHeight,
            int tintIndex) {
        public ModelSurface(
                int surfaceId,
                Direction cullDirection,
                Vector3fc p0,
                Vector3fc p1,
                Vector3fc p2,
                Vector3fc p3,
                float u0,
                float v0,
                float u1,
                float v1,
                float u2,
                float v2,
                float u3,
                float v3,
                TextureAtlasSprite sprite,
                int spriteWidth,
                int spriteHeight,
                int tintIndex) {
            this(surfaceId, cullDirection, p0, p1, p2, p3, u0, v0, u1, v1, u2, v2, u3, v3,
                    sprite, null, spriteWidth, spriteHeight, tintIndex);
        }
    }

    private record CacheKey(BlockState state, List<BlockStateModelPart> parts) {
    }

    private record OffsetCacheKey(List<ModelSurface> baseRef, int oxBits, int oyBits, int ozBits) {
        @Override
        public boolean equals(Object o) {
            return o instanceof OffsetCacheKey other
                    && this.baseRef == other.baseRef
                    && this.oxBits == other.oxBits
                    && this.oyBits == other.oyBits
                    && this.ozBits == other.ozBits;
        }

        @Override
        public int hashCode() {
            int h = System.identityHashCode(baseRef);
            h = 31 * h + oxBits;
            h = 31 * h + oyBits;
            h = 31 * h + ozBits;
            return h;
        }
    }

    private record BlockEntityCacheKey(long packedPos, BlockState state) {
    }

    private record CachedBeSurfaces(long expiresAtMs, List<ModelSurface> surfaces) {
    }

    private static final int MAX_CACHE_ENTRIES = 2048;
    private static final long BLOCK_ENTITY_CACHE_TTL_MS = 250L;
    private static final Map<CacheKey, List<ModelSurface>> CACHE = new ConcurrentHashMap<>();
    private static final Map<OffsetCacheKey, List<ModelSurface>> OFFSET_CACHE = new ConcurrentHashMap<>();
    private static final Map<BlockEntityCacheKey, CachedBeSurfaces> BLOCK_ENTITY_CACHE = new ConcurrentHashMap<>();

    static {
        InvalidateRenderStateCallback.EVENT.register(BakedModelCache::clear);
    }

    private BakedModelCache() {
    }

    public static void clear() {
        CACHE.clear();
        OFFSET_CACHE.clear();
        BLOCK_ENTITY_CACHE.clear();
        TexturePixelLookup.clear();
    }

    /**
     * Returns true when a block state can visually present either a baked block model
     * or a BlockEntity mesh in the world (excluding air, light blocks, barriers, fluids, etc.).
     */
    public static boolean isRenderableBlockState(BlockState state) {
        return state != null && isRenderableProperties(state.isAir(), state.getRenderShape(), state.hasBlockEntity());
    }

    static boolean isRenderableProperties(boolean air, RenderShape renderShape, boolean hasBlockEntity) {
        return !air && (renderShape == RenderShape.MODEL || hasBlockEntity);
    }

    /**
     * Возвращает все потенциально видимые квады модели BlockState в позиции pos
     * (с учётом сида вариаций модели, случайного смещения state.getOffset,
     * моделей BlockEntity и отсечения соседних закрытых граней).
     */
    public static List<ModelSurface> getVisibleModelSurfaces(
            Minecraft client,
            ClientLevel level,
            BlockPos pos,
            BlockState state) {
        if (!isRenderableBlockState(state)) {
            return List.of();
        }
        boolean hasBlockEntity = state.hasBlockEntity();
        List<ModelSurface> allSurfaces = List.of();
        if (state.getRenderShape() == RenderShape.MODEL) {
            long seed = state.getSeed(pos);
            BlockStateModelSet modelSet = client.getModelManager().getBlockStateModelSet();
            BlockStateModel model = modelSet.get(state);
            List<BlockStateModelPart> collected = new ArrayList<>();
            model.collectParts(RandomSource.create(seed), collected);
            if (!collected.isEmpty()) {
                List<BlockStateModelPart> immutableParts = List.copyOf(collected);
                CacheKey key = new CacheKey(state, immutableParts);
                allSurfaces = CACHE.get(key);
                if (allSurfaces == null) {
                    allSurfaces = extractAllSurfacesFromParts(immutableParts);
                    if (CACHE.size() >= MAX_CACHE_ENTRIES) {
                        CACHE.clear();
                        OFFSET_CACHE.clear();
                    }
                    CACHE.put(key, allSurfaces);
                }
            }
        }
        if (allSurfaces.isEmpty() && !hasBlockEntity) {
            return List.of();
        }

        int blockSurfaceCount = allSurfaces.size();
        if (!allSurfaces.isEmpty() && state.hasOffsetFunction()) {
            Vec3 offset = state.getOffset(pos);
            float ox = (float) offset.x;
            float oy = (float) offset.y;
            float oz = (float) offset.z;
            if (Math.abs(ox) > 1e-6f || Math.abs(oy) > 1e-6f || Math.abs(oz) > 1e-6f) {
                OffsetCacheKey offKey = new OffsetCacheKey(
                        allSurfaces,
                        Float.floatToRawIntBits(ox),
                        Float.floatToRawIntBits(oy),
                        Float.floatToRawIntBits(oz));
                List<ModelSurface> shifted = OFFSET_CACHE.get(offKey);
                if (shifted == null) {
                    shifted = translateSurfaces(allSurfaces, ox, oy, oz);
                    if (OFFSET_CACHE.size() >= MAX_CACHE_ENTRIES) {
                        OFFSET_CACHE.clear();
                    }
                    OFFSET_CACHE.put(offKey, shifted);
                }
                allSurfaces = shifted;
            }
        }

        List<ModelSurface> visible = new ArrayList<>(allSurfaces.size());
        if (!allSurfaces.isEmpty()) {
            // Отфильтровываем только те квады с cullDirection != null, которые наглухо закрыты соседним блоком.
            BlockPos.MutableBlockPos neighborPos = new BlockPos.MutableBlockPos();
            boolean[] dirChecked = new boolean[6];
            boolean[] dirVisible = new boolean[6];

            for (ModelSurface s : allSurfaces) {
                Direction cull = s.cullDirection();
                if (cull != null) {
                    int idx = cull.ordinal();
                    if (!dirChecked[idx]) {
                        dirChecked[idx] = true;
                        neighborPos.setWithOffset(pos, cull);
                        BlockState neighborState = level.getBlockState(neighborPos);
                        dirVisible[idx] = Block.shouldRenderFace(state, neighborState, cull);
                    }
                    if (!dirVisible[idx]) {
                        continue;
                    }
                }
                visible.add(s);
            }
        }

        if (hasBlockEntity) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be != null) {
                visible.addAll(getOrExtractBlockEntitySurfaces(client, level, pos, state, be, blockSurfaceCount));
            }
        }
        return visible;
    }

    private static List<ModelSurface> getOrExtractBlockEntitySurfaces(
            Minecraft client,
            ClientLevel level,
            BlockPos pos,
            BlockState state,
            BlockEntity be,
            int startSurfaceId) {
        BlockEntityCacheKey beKey = new BlockEntityCacheKey(pos.asLong(), state);
        long now = System.currentTimeMillis();
        CachedBeSurfaces cached = BLOCK_ENTITY_CACHE.get(beKey);
        if (cached != null && now < cached.expiresAtMs()) {
            return cached.surfaces();
        }
        List<ModelSurface> extracted = BlockEntityModelExtractor.extractSurfaces(
                client, level, pos, be, startSurfaceId);
        if (BLOCK_ENTITY_CACHE.size() >= MAX_CACHE_ENTRIES) {
            BLOCK_ENTITY_CACHE.clear();
        }
        BLOCK_ENTITY_CACHE.put(beKey, new CachedBeSurfaces(now + BLOCK_ENTITY_CACHE_TTL_MS, extracted));
        return extracted;
    }

    private static List<ModelSurface> extractAllSurfacesFromParts(List<BlockStateModelPart> parts) {
        if (parts.isEmpty()) {
            return List.of();
        }

        List<ModelSurface> result = new ArrayList<>();
        int surfaceId = 0;

        for (BlockStateModelPart part : parts) {
            // Сначала внутренние / неосевые квады модели (заборы, полублоки, ступени, фонари и т.д.).
            for (BakedQuad quad : part.getQuads(null)) {
                ModelSurface surface = convertQuad(surfaceId++, null, quad);
                if (surface != null) {
                    result.add(surface);
                }
            }
            // Затем осевые грани модели с cullface.
            for (Direction dir : Direction.values()) {
                for (BakedQuad quad : part.getQuads(dir)) {
                    ModelSurface surface = convertQuad(surfaceId++, dir, quad);
                    if (surface != null) {
                        result.add(surface);
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    private static ModelSurface convertQuad(int surfaceId, Direction cullDir, BakedQuad quad) {
        TextureAtlasSprite sprite = quad.materialInfo().sprite();
        if (sprite == null) {
            return null;
        }
        SpriteContents contents = sprite.contents();
        if (contents == null || contents.width() <= 0 || contents.height() <= 0) {
            return null;
        }
        return new ModelSurface(
                surfaceId,
                cullDir,
                quad.position0(),
                quad.position1(),
                quad.position2(),
                quad.position3(),
                UVPair.unpackU(quad.packedUV0()),
                UVPair.unpackV(quad.packedUV0()),
                UVPair.unpackU(quad.packedUV1()),
                UVPair.unpackV(quad.packedUV1()),
                UVPair.unpackU(quad.packedUV2()),
                UVPair.unpackV(quad.packedUV2()),
                UVPair.unpackU(quad.packedUV3()),
                UVPair.unpackV(quad.packedUV3()),
                sprite,
                contents.width(),
                contents.height(),
                quad.materialInfo().tintIndex());
    }

    public static List<ModelSurface> translateSurfaces(List<ModelSurface> surfaces, float ox, float oy, float oz) {
        if (surfaces == null || surfaces.isEmpty()) {
            return List.of();
        }
        List<ModelSurface> out = new ArrayList<>(surfaces.size());
        for (ModelSurface s : surfaces) {
            out.add(translateSurface(s, ox, oy, oz));
        }
        return out;
    }

    public static ModelSurface translateSurface(ModelSurface s, float ox, float oy, float oz) {
        return new ModelSurface(
                s.surfaceId(),
                s.cullDirection(),
                shiftVec(s.p0(), ox, oy, oz),
                shiftVec(s.p1(), ox, oy, oz),
                shiftVec(s.p2(), ox, oy, oz),
                shiftVec(s.p3(), ox, oy, oz),
                s.u0(),
                s.v0(),
                s.u1(),
                s.v1(),
                s.u2(),
                s.v2(),
                s.u3(),
                s.v3(),
                s.sprite(),
                s.directTextureId(),
                s.spriteWidth(),
                s.spriteHeight(),
                s.tintIndex());
    }

    private static Vector3f shiftVec(Vector3fc v, float ox, float oy, float oz) {
        return new Vector3f(v.x() + ox, v.y() + oy, v.z() + oz);
    }
}
