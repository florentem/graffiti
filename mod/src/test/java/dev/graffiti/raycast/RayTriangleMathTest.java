package dev.graffiti.raycast;

import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RayTriangleMathTest {
    @Test
    void intersectsFrontFacingSlabAndFenceQuadsAndCullsBackfaces() {
        // Квад верхней половины полублока с севера (z = 0.0, y ∈ [0, 0.5]):
        // CCW-порядок вершин при взгляде с -Z: (1, 0.5, 0) -> (1, 0, 0) -> (0, 0, 0) -> (0, 0.5, 0).
        Vector3f p0 = new Vector3f(1, 0.5f, 0);
        Vector3f p1 = new Vector3f(1, 0, 0);
        Vector3f p2 = new Vector3f(0, 0, 0);
        Vector3f p3 = new Vector3f(0, 0.5f, 0);

        // Попадание в нижнюю половину (y = 0.25) должно быть засчитано и интерполировать UV.
        RayTriangleMath.QuadHit lowHit = RayTriangleMath.intersectFrontQuad(
                0.5, 0.25, -3.0,
                0.0, 0.0, 1.0,
                p0, p1, p2, p3,
                0.0f, 0.5f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.5f,
                16.0);
        assertNotNull(lowHit);
        assertEquals(3.0, lowHit.distance(), 1e-5);
        assertEquals(0.5f, lowHit.uAtlas(), 1e-4f);
        assertEquals(0.75f, lowHit.vAtlas(), 1e-4f);
        assertEquals(0.5f, lowHit.quadU(), 1e-4f);
        assertEquals(0.5f, lowHit.quadV(), 1e-4f);

        Vec3 reconstructed = RayTriangleMath.bilinearQuadPoint(p0, p1, p2, p3, lowHit.quadU(), lowHit.quadV());
        assertEquals(0.5, reconstructed.x, 1e-5);
        assertEquals(0.25, reconstructed.y, 1e-5);
        assertEquals(0.0, reconstructed.z, 1e-5);

        RayTriangleMath.SurfaceDims slabDims = RayTriangleMath.computeSurfaceResolution(p0, p1, p2, p3, 16, 1, 64);
        assertEquals(16, slabDims.width());
        assertEquals(8, slabDims.height());

        // Столбик забора (ширина 0.25, высота 1.0) -> 4x16.
        Vector3f f0 = new Vector3f(0.625f, 1, 0.375f);
        Vector3f f1 = new Vector3f(0.625f, 0, 0.375f);
        Vector3f f2 = new Vector3f(0.375f, 0, 0.375f);
        Vector3f f3 = new Vector3f(0.375f, 1, 0.375f);
        RayTriangleMath.SurfaceDims fenceDims = RayTriangleMath.computeSurfaceResolution(f0, f1, f2, f3, 16, 1, 64);
        assertEquals(4, fenceDims.width());
        assertEquals(16, fenceDims.height());

        float[] unpacked = RayTriangleMath.unpackQuadVerts(RayTriangleMath.packQuadVerts(f0, f1, f2, f3));
        assertEquals(0.625f, unpacked[0], 1e-6f);
        assertEquals(0.375f, unpacked[8], 1e-6f);

        // Промах по верхней половине полублока (y = 0.75 > 0.5) — воздух!
        assertNull(RayTriangleMath.intersectFrontQuad(
                0.5, 0.75, -3.0,
                0.0, 0.0, 1.0,
                p0, p1, p2, p3,
                0.0f, 0.5f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.5f,
                16.0));

        // Луч с тыльной стороны квада отсекается (GL_CULL_FACE).
        assertNull(RayTriangleMath.intersectFrontQuad(
                0.5, 0.25, 3.0,
                0.0, 0.0, -1.0,
                p0, p1, p2, p3,
                0.0f, 0.5f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.5f,
                16.0));
    }

    @Test
    void ddaTraversesExactVoxelsIncludingNegativeCoordinates() {
        List<String> visited = new ArrayList<>();
        RayTriangleMath.traverseVoxels(
                new Vec3(-0.5, 64.5, -0.5),
                new Vec3(1.0, 0.0, 0.5),
                2.5,
                (bx, by, bz, t0, t1) -> {
                    visited.add(bx + "," + by + "," + bz);
                    return true;
                });
        assertFalse(visited.isEmpty());
        assertEquals("-1,64,-1", visited.get(0));
        assertTrue(visited.contains("0,64,-1") || visited.contains("0,64,0"));
    }

    @Test
    void translatesQuadVerticesForCoordinateBlockOffsetAndIntersectsAccurately() {
        Vector3f p0 = new Vector3f(0.95f, 1.0f, 0.05f);
        Vector3f p1 = new Vector3f(0.95f, 0.0f, 0.05f);
        Vector3f p2 = new Vector3f(0.05f, 0.0f, 0.05f);
        Vector3f p3 = new Vector3f(0.05f, 1.0f, 0.05f);
        BakedModelCache.ModelSurface base = new BakedModelCache.ModelSurface(
                3, null, p0, p1, p2, p3,
                0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f,
                null, 16, 16, -1);

        // Смещаем квад так, как делает Minecraft state.getOffset(pos) (например, +0.25 по X за пределы [0..1]).
        BakedModelCache.ModelSurface shifted = BakedModelCache.translateSurface(base, 0.25f, -0.10f, 0.20f);
        assertEquals(3, shifted.surfaceId());
        assertEquals(1.20f, shifted.p0().x(), 1e-5f);
        assertEquals(0.90f, shifted.p0().y(), 1e-5f);
        assertEquals(0.25f, shifted.p0().z(), 1e-5f);

        // Луч на вынесенной в соседний воксель точке (x=1.10, y=0.50) должен попадать именно в смещённый квад.
        RayTriangleMath.QuadHit hit = RayTriangleMath.intersectFrontQuad(
                1.10, 0.50, -2.0,
                0.0, 0.0, 1.0,
                shifted.p0(), shifted.p1(), shifted.p2(), shifted.p3(),
                0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f,
                16.0);
        assertNotNull(hit);
        assertEquals(2.25, hit.distance(), 1e-5);
    }
}
