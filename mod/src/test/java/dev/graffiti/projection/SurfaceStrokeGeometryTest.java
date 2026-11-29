package dev.graffiti.projection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SurfaceStrokeGeometryTest {
    // Тексель 10×10 GUI-пикселей: (0,0)-(10,10).
    private static final double[] QX = {0, 10, 10, 0};
    private static final double[] QY = {0, 0, 10, 10};

    @Test
    void thinStrokeGrazingTexelEdgeTouchesItWhileItsCenterIsFar() {
        // Линия радиусом 1 идёт вдоль y = 10.5: центр текселя (5,5) далеко, но нижний край задет.
        assertTrue(SurfaceProjectionCanvas.segmentTouchesQuad(QX, QY, -20, 10.5, 30, 10.5, 1.0));
        assertFalse(SurfaceProjectionCanvas.segmentTouchesQuad(QX, QY, -20, 11.5, 30, 11.5, 1.0));
    }

    @Test
    void strokeCrossingOrInsideTexelTouchesIt() {
        assertTrue(SurfaceProjectionCanvas.segmentTouchesQuad(QX, QY, -5, -5, 15, 15, 0.1));
        assertTrue(SurfaceProjectionCanvas.segmentTouchesQuad(QX, QY, 3, 3, 4, 4, 0.1));
        assertFalse(SurfaceProjectionCanvas.segmentTouchesQuad(QX, QY, 20, 20, 30, 30, 0.5));
    }

    @Test
    void windingOrderDoesNotMatter() {
        double[] rx = {0, 0, 10, 10};
        double[] ry = {0, 10, 10, 0};
        assertTrue(SurfaceProjectionCanvas.segmentTouchesQuad(rx, ry, 5, 5, 5, 5, 0.1));
    }

    @Test
    void sharedWorldEdgeOfNeighbouringFacesGivesTheSameKeyInAnyDirection() {
        net.minecraft.core.BlockPos origin = new net.minecraft.core.BlockPos(100, 64, -30);
        // Правое ребро северной грани блока (100,64,-30) == левое ребро северной грани блока (101,64,-30).
        net.minecraft.world.phys.Vec3 top = new net.minecraft.world.phys.Vec3(101, 64 + 0.25, -30);
        net.minecraft.world.phys.Vec3 bottom = new net.minecraft.world.phys.Vec3(101, 64 + 0.1875, -30);
        assertEquals(SurfaceProjectionCanvas.edgeKey(top, bottom, origin),
                SurfaceProjectionCanvas.edgeKey(bottom, top, origin));
        assertEquals(SurfaceProjectionCanvas.edgeKey(top, bottom, origin),
                SurfaceProjectionCanvas.edgeKey(new net.minecraft.world.phys.Vec3(101, 64.25 + 1e-6, -30), bottom, origin),
                "погрешность float в вершинах не рвёт соседство");
        assertNotEquals(SurfaceProjectionCanvas.edgeKey(top, bottom, origin),
                SurfaceProjectionCanvas.edgeKey(top, new net.minecraft.world.phys.Vec3(101, 64.25, -29.9375), origin));
    }
}
