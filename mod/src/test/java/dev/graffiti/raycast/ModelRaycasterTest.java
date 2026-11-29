package dev.graffiti.raycast;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelRaycasterTest {
    @Test
    void hitsNormalBlocksEvenAfterPassingAdjacentAirVoxelAndHitsProtrudingOffsetBlocks() {
        // 1. Нормальный блок (без hasOffsetFunction) на (0, 64, 5) — верхняя грань y=1.
        BakedModelCache.ModelSurface stoneTop = new BakedModelCache.ModelSurface(
                1,
                Direction.UP,
                new Vector3f(0, 1, 0),
                new Vector3f(0, 1, 1),
                new Vector3f(1, 1, 1),
                new Vector3f(1, 1, 0),
                0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f,
                null, 16, 16, -1);

        // 2. Смещённый цветок/трава (hasOffsetFunction == true) на (2, 64, 5), смещённый на +0.25 в (3, 64, 5), грань смотрит на +X (CCW).
        BakedModelCache.ModelSurface offsetFlower = new BakedModelCache.ModelSurface(
                2,
                null,
                new Vector3f(1.20f, 1.0f, 1.0f),
                new Vector3f(1.20f, 0.0f, 1.0f),
                new Vector3f(1.20f, 0.0f, 0.0f),
                new Vector3f(1.20f, 1.0f, 0.0f),
                0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f,
                null, 16, 16, -1);

        ModelRaycaster.BlockSurfaceLookup lookup = (bx, by, bz, onlyIfHasOffset) -> {
            if (bx == 0 && by == 64 && bz == 5) {
                return onlyIfHasOffset ? null : List.of(stoneTop);
            }
            if (bx == 2 && by == 64 && bz == 5) {
                return List.of(offsetFlower);
            }
            return onlyIfHasOffset ? null : List.of();
        };

        // Луч сверху через воздух (0, 65, 5) обязан попасть в обычный блок камня (0, 64, 5)!
        ModelRaycaster.TexelHit stoneHit = ModelRaycaster.raycastVisibleTexel(
                new Vec3(0.5, 65.8, 5.5),
                new Vec3(0.0, -1.0, 0.0),
                10.0,
                lookup);
        assertNotNull(stoneHit, "Обычный блок под воздухом должен всегда тестироваться");
        assertEquals(new BlockPos(0, 64, 5), stoneHit.pos());
        assertEquals(1, stoneHit.surfaceId());

        // Луч из (3.8, 64.5, 5.5) влево проходит через воздух (3, 64, 5) и обязан зацепить вылезшую в (3, 64, 5) грань цветка (2, 64, 5)!
        ModelRaycaster.TexelHit flowerHit = ModelRaycaster.raycastVisibleTexel(
                new Vec3(3.8, 64.5, 5.5),
                new Vec3(-1.0, 0.0, 0.0),
                10.0,
                lookup);
        assertNotNull(flowerHit, "Смещённый край цветка, выходящий за границу блока, должен попадать под луч");
        assertEquals(new BlockPos(2, 64, 5), flowerHit.pos());
        assertEquals(2, flowerHit.surfaceId());
    }

    @Test
    void normalizesBlockEntityQuadWindingAndSupportsDirectTextureHeadFaces() {
        // Квад с перевёрнутым CW-обходом относительно нормали (0, 0, -1) -> обязан нормализоваться к CCW.
        BlockEntityModelExtractor.CapturedQuad reversed = BlockEntityModelExtractor.buildNormalizedQuad(
                0.75f, 0.50f, 0.25f, 8 / 64f, 8 / 64f, 0f, 0f, -1f,
                0.25f, 0.50f, 0.25f, 16 / 64f, 8 / 64f, 0f, 0f, -1f,
                0.25f, 0.00f, 0.25f, 16 / 64f, 16 / 64f, 0f, 0f, -1f,
                0.75f, 0.00f, 0.25f, 8 / 64f, 16 / 64f, 0f, 0f, -1f);
        assertNotNull(reversed);
        Vec3 computedNormal = RayTriangleMath.computeNormal(reversed.p0(), reversed.p1(), reversed.p2());
        assertEquals(-1.0, computedNormal.z, 1e-4);

        // Передняя грань головы игрока размером 0.5 x 0.5 блока -> разрешение 8x8 и прямая текстура скина.
        Identifier skinId = Identifier.fromNamespaceAndPath("minecraft", "textures/entity/player/wide/steve.png");
        BakedModelCache.ModelSurface skullFace = new BakedModelCache.ModelSurface(
                0,
                null,
                reversed.p0(), reversed.p1(), reversed.p2(), reversed.p3(),
                reversed.u0(), reversed.v0(), reversed.u1(), reversed.v1(),
                reversed.u2(), reversed.v2(), reversed.u3(), reversed.v3(),
                null, skinId, 64, 64, -1);

        RayTriangleMath.SurfaceDims dims = RayTriangleMath.computeSurfaceResolution(
                skullFace.p0(), skullFace.p1(), skullFace.p2(), skullFace.p3(), 16, 1, 64);
        assertEquals(8, dims.width());
        assertEquals(8, dims.height());

        ModelRaycaster.TexelHit hit = ModelRaycaster.raycastVisibleTexel(
                new Vec3(10.5, 64.25, 19.0),
                new Vec3(0.0, 0.0, 1.0),
                8.0,
                (bx, by, bz, onlyIfSpecial) -> (bx == 10 && by == 64 && bz == 20)
                        ? List.of(skullFace)
                        : (onlyIfSpecial ? null : List.of()));
        assertNotNull(hit);
        assertEquals(new BlockPos(10, 64, 20), hit.pos());
        assertTrue(hit.texelX() >= 8 && hit.texelX() < 16);
        assertTrue(hit.texelY() >= 8 && hit.texelY() < 16);
    }

    @Test
    void ignoresInvisibleNonEntityBlocksSuchAsLightAndBarriers() {
        assertFalse(BakedModelCache.isRenderableBlockState(null));
        assertFalse(BakedModelCache.isRenderableProperties(true, RenderShape.INVISIBLE, false));
        assertFalse(BakedModelCache.isRenderableProperties(true, RenderShape.MODEL, false));
        assertFalse(BakedModelCache.isRenderableProperties(false, RenderShape.INVISIBLE, false));
        assertTrue(BakedModelCache.isRenderableProperties(false, RenderShape.MODEL, false));
        assertTrue(BakedModelCache.isRenderableProperties(false, RenderShape.MODEL, true));
        assertTrue(BakedModelCache.isRenderableProperties(false, RenderShape.INVISIBLE, true));
    }
}
