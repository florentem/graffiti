package dev.graffiti.camera;

import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrozenCameraSnapshotTest {
    @Test
    void zoomFrustumPreservesExactPerspectiveRaysAtWindowEdgesAndCenter() {
        FrozenCameraSnapshot snap = new FrozenCameraSnapshot(
                new Vec3(10.0, 70.0, -5.0),
                0.0f,
                0.0f,
                70.0f,
                new Vec3(0.0, 0.0, -1.0),
                new Vec3(0.0, 1.0, 0.0),
                new Vec3(1.0, 0.0, 0.0),
                16.0f / 9.0f);

        // Окошко в правой верхней части экрана (квадратное в пикселях при 16:9).
        double h = 0.25;
        double w = h / (16.0 / 9.0);
        FrozenCameraSnapshot.NormalizedWindow win =
                new FrozenCameraSnapshot.NormalizedWindow(0.6, 0.2, 0.6 + w, 0.2 + h);

        // Луч через центр окна до зума == луч через (0.5, 0.5) после зума!
        Vec3 rayCenterBefore = snap.screenRay(win.centerX(), win.centerY(), null);
        Vec3 rayCenterAfter = snap.screenRay(0.5, 0.5, win);
        assertTrue(rayCenterBefore.distanceTo(rayCenterAfter) < 1e-6);

        // Границы окошка на зазумленном экране обязаны давать те же самые 3D-лучи, что и исходное окно!
        FrozenCameraSnapshot.NormalizedWindow zoomedBounds = win.boundsOnZoomedScreen();
        assertEquals(0.0, zoomedBounds.top(), 1e-6);
        assertEquals(1.0, zoomedBounds.bottom(), 1e-6);

        Vec3 topLeftBefore = snap.screenRay(win.left(), win.top(), null);
        Vec3 topLeftAfter = snap.screenRay(zoomedBounds.left(), zoomedBounds.top(), win);
        assertTrue(topLeftBefore.distanceTo(topLeftAfter) < 1e-6);

        Vec3 bottomRightBefore = snap.screenRay(win.right(), win.bottom(), null);
        Vec3 bottomRightAfter = snap.screenRay(zoomedBounds.right(), zoomedBounds.bottom(), win);
        assertTrue(bottomRightBefore.distanceTo(bottomRightAfter) < 1e-6);
    }

    @Test
    void zoomProjectionMatrixMatchesScreenRaysWithReversedZ() {
        float fov = 70.0f;
        float aspect = 16.0f / 9.0f;
        float zNear = 0.05f;
        float zFar = 512.0f;

        FrozenCameraSnapshot snap = new FrozenCameraSnapshot(
                Vec3.ZERO,
                0.0f,
                0.0f,
                fov,
                new Vec3(0.0, 0.0, -1.0),
                new Vec3(0.0, 1.0, 0.0),
                new Vec3(1.0, 0.0, 0.0),
                aspect);

        double h = 0.30;
        double w = h / aspect;
        FrozenCameraSnapshot.NormalizedWindow win =
                new FrozenCameraSnapshot.NormalizedWindow(0.55, 0.15, 0.55 + w, 0.15 + h);
        FrozenCameraSnapshot.NormalizedWindow zb = win.boundsOnZoomedScreen();

        Matrix4f proj = new Matrix4f().setPerspective(
                (float) Math.toRadians(fov), aspect, zFar, zNear, true);
        FrozenCameraSnapshot.applyZoomToPerspectiveMatrix(proj, win);

        // Проверяем, что reversed-Z глубина сохранена (zNear -> 1.0, zFar -> 0.0).
        Vector4f nearPt = new Vector4f(0.0f, 0.0f, -zNear, 1.0f).mul(proj);
        assertEquals(1.0f, nearPt.z / nearPt.w, 1e-4f);
        Vector4f farPt = new Vector4f(0.0f, 0.0f, -zFar, 1.0f).mul(proj);
        assertEquals(0.0f, farPt.z / farPt.w, 1e-4f);

        // Проверяем, что лучи углов и центра окошка после зума проецируются в точные NDC-координаты!
        double[][] checkCoords = {
                {0.5, 0.5},
                {zb.left(), zb.top()},
                {zb.right(), zb.bottom()},
                {zb.left() + 0.12, zb.top() + 0.37}
        };
        for (double[] uv : checkCoords) {
            Vec3 ray = snap.screenRay(uv[0], uv[1], win);
            double tScale = 10.0 / (-ray.z);
            Vector4f clip = new Vector4f(
                    (float) (ray.x * tScale),
                    (float) (ray.y * tScale),
                    -10.0f,
                    1.0f).mul(proj);
            float expectedNdcX = (float) (2.0 * uv[0] - 1.0);
            float expectedNdcY = (float) (1.0 - 2.0 * uv[1]);
            assertEquals(expectedNdcX, clip.x / clip.w, 1e-4f);
            assertEquals(expectedNdcY, clip.y / clip.w, 1e-4f);
        }
    }

    @Test
    void worldToScreenRoundTripsScreenRaysBeforeAndAfterZoom() {
        FrozenCameraSnapshot snap = new FrozenCameraSnapshot(
                new Vec3(10.0, 70.0, 20.0),
                0.0f,
                0.0f,
                70.0f,
                new Vec3(0.0, 0.0, -1.0),
                new Vec3(0.0, 1.0, 0.0),
                new Vec3(1.0, 0.0, 0.0),
                16.0f / 9.0f);

        FrozenCameraSnapshot.NormalizedWindow win =
                new FrozenCameraSnapshot.NormalizedWindow(0.35, 0.25, 0.65, 0.75);

        for (double u : new double[]{0.2, 0.5, 0.78}) {
            for (double v : new double[]{0.15, 0.5, 0.88}) {
                Vec3 dirUnzoomed = snap.screenRay(u, v, null);
                FrozenCameraSnapshot.ScreenPoint spUnzoomed = snap.worldToScreen(snap.position().add(dirUnzoomed.scale(8.5)), null);
                assertNotNull(spUnzoomed);
                assertEquals(u, spUnzoomed.normX(), 1e-6);
                assertEquals(v, spUnzoomed.normY(), 1e-6);

                Vec3 dirZoomed = snap.screenRay(u, v, win);
                FrozenCameraSnapshot.ScreenPoint spZoomed = snap.worldToScreen(snap.position().add(dirZoomed.scale(12.0)), win);
                assertNotNull(spZoomed);
                assertEquals(u, spZoomed.normX(), 1e-6);
                assertEquals(v, spZoomed.normY(), 1e-6);
            }
        }

        // Точка за спиной камеры не проецируется.
        assertNull(snap.worldToScreen(snap.position().add(0.0, 0.0, 5.0), win));
    }
}
