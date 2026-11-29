package dev.graffiti.camera;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ViewZoomTest {
    private static final FrozenCameraSnapshot SNAP = new FrozenCameraSnapshot(
            new Vec3(0, 64, 0), 0f, 0f, 70f,
            new Vec3(0, 0, -1), new Vec3(0, 1, 0), new Vec3(1, 0, 0), 16f / 9f);
    private static final FrozenCameraSnapshot.NormalizedWindow SEL =
            new FrozenCameraSnapshot.NormalizedWindow(0.3, 0.2, 0.6, 0.7);

    @Test
    void zoomKeepsWorldPointUnderCursor() {
        FrozenCameraSnapshot.NormalizedWindow view = SEL;
        double fx = 0.71;
        double fy = 0.34;
        Vec3 before = SNAP.screenRay(fx, fy, view);
        FrozenCameraSnapshot.NormalizedWindow zoomed = FrozenCameraSnapshot.zoomView(
                view, 1 / 1.25, fx, fy, 0.01, SEL.zoomNormScale(), SEL);
        assertTrue(zoomed.zoomNormScale() < view.zoomNormScale());
        assertTrue(before.distanceTo(SNAP.screenRay(fx, fy, zoomed)) < 1e-6);
    }

    @Test
    void selectionBoundsOnScreenFollowTheViewExactly() {
        FrozenCameraSnapshot.NormalizedWindow view = FrozenCameraSnapshot.viewWindow(0.42, 0.55, 0.12);
        FrozenCameraSnapshot.NormalizedWindow onScreen = SEL.boundsOnScreen(view);
        // Угол рамки на экране и в исходных координатах — один и тот же 3D-луч.
        Vec3 viaView = SNAP.screenRay(onScreen.left(), onScreen.top(), view);
        Vec3 original = SNAP.screenRay(SEL.left(), SEL.top(), null);
        assertTrue(viaView.distanceTo(original) < 1e-6);
        assertEquals(SEL.boundsOnZoomedScreen(), SEL.boundsOnScreen(SEL));
    }

    @Test
    void zoomIsClampedAndPanStaysInsideSelection() {
        double base = SEL.zoomNormScale();
        FrozenCameraSnapshot.NormalizedWindow out = FrozenCameraSnapshot.zoomView(SEL, 10, 0.5, 0.5, base / 24, base, SEL);
        assertEquals(base, out.zoomNormScale(), 1e-12);
        FrozenCameraSnapshot.NormalizedWindow in = FrozenCameraSnapshot.zoomView(SEL, 1e-6, 0.5, 0.5, base / 24, base, SEL);
        assertEquals(base / 24, in.zoomNormScale(), 1e-12);

        FrozenCameraSnapshot.NormalizedWindow panned = FrozenCameraSnapshot.panView(in, -100, -100, SEL);
        assertEquals(SEL.right(), panned.centerX(), 1e-12);
        assertEquals(SEL.bottom(), panned.centerY(), 1e-12);
    }
}
