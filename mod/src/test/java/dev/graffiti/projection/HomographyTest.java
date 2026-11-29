package dev.graffiti.projection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HomographyTest {
    @Test
    void cornersMapExactlyAndInverseRoundTrips() {
        double[] qx = {0.2, 0.7, 0.9, 0.1};
        double[] qy = {0.1, 0.25, 0.8, 0.6};
        Homography h = Homography.fromUnitSquare(qx, qy);
        assertNotNull(h);
        double[][] uv = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};
        for (int i = 0; i < 4; i++) {
            double[] p = h.forward(uv[i][0], uv[i][1]);
            assertEquals(qx[i], p[0], 1e-12);
            assertEquals(qy[i], p[1], 1e-12);
        }
        double[] mid = h.forward(0.3, 0.7);
        double[] back = h.inverse(mid[0], mid[1]);
        assertEquals(0.3, back[0], 1e-9);
        assertEquals(0.7, back[1], 1e-9);
    }

    @Test
    void perspectiveIsNotJustBilinear() {
        // Трапеция: центр квадрата уезжает к узкой стороне, как в настоящей перспективе.
        Homography h = Homography.fromUnitSquare(new double[]{0, 1, 0.75, 0.25}, new double[]{0, 0, 1, 1});
        double[] center = h.forward(0.5, 0.5);
        assertEquals(0.5, center[0], 1e-12);
        assertTrue(center[1] > 0.5, "центр сдвинут к дальнему (узкому) краю");
    }

    @Test
    void degenerateQuadIsRejected() {
        assertNull(Homography.fromUnitSquare(new double[]{0, 1, 2, 3}, new double[]{0, 0, 0, 0}));
    }
}
