package dev.graffiti.camera;

import com.mojang.blaze3d.platform.Window;
import dev.graffiti.mixin.CameraAccessor;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * Управляет заморозкой камеры в текущей перспективе и оптическим зумом выбранного окошка на полный экран.
 */
public final class CameraFreezeController {
    private static volatile boolean frozen = false;
    private static volatile FrozenCameraSnapshot snapshot;
    private static volatile FrozenCameraSnapshot.NormalizedWindow activeZoom;
    private static volatile long zoomVersion = 1L;

    private CameraFreezeController() {
    }

    public static boolean isFrozen() {
        return frozen && snapshot != null;
    }

    /**
     * Скрывает моделей игроков в 3D-мире (включая от третьего лица),
     * пока активен режим выделения или рисования граффити.
     */
    public static boolean shouldHideWorldEntity(Entity entity) {
        return shouldHideWorldPlayer(isFrozen(), entity instanceof Player);
    }

    static boolean shouldHideWorldPlayer(boolean frozenState, boolean isPlayerEntity) {
        return frozenState && isPlayerEntity;
    }

    public static FrozenCameraSnapshot getSnapshot() {
        return snapshot;
    }

    public static boolean hasActiveZoom() {
        return isFrozen() && activeZoom != null;
    }

    public static FrozenCameraSnapshot.NormalizedWindow getActiveZoom() {
        return activeZoom;
    }

    public static long getZoomVersion() {
        return zoomVersion;
    }

    /**
     * Захватывает текущую точку, поворот, векторный базис и FOV основной камеры Minecraft и замораживает её.
     */
    public static FrozenCameraSnapshot freezeCurrentCamera(Minecraft client) {
        Camera cam = client.gameRenderer.mainCamera();
        Window win = client.getWindow();
        float aspect = win.getHeight() > 0 ? (float) win.getWidth() / (float) win.getHeight() : (16.0f / 9.0f);

        Vec3 forward = new Vec3(cam.forwardVector()).normalize();
        Vec3 up = new Vec3(cam.upVector()).normalize();
        Vec3 right = forward.cross(up).normalize();
        // Корректируем ортогональность up на всякий случай.
        Vec3 orthoUp = right.cross(forward).normalize();

        FrozenCameraSnapshot captured = new FrozenCameraSnapshot(
                cam.position(),
                cam.yRot(),
                cam.xRot(),
                cam.getFov(),
                forward,
                orthoUp,
                right,
                aspect);

        freezeSnapshot(captured);
        return captured;
    }

    static void freezeSnapshot(FrozenCameraSnapshot captured) {
        snapshot = captured;
        activeZoom = null;
        frozen = captured != null;
        zoomVersion++;
    }

    public static void setZoomWindow(FrozenCameraSnapshot.NormalizedWindow window) {
        activeZoom = window;
        zoomVersion++;
    }

    public static void clearZoom() {
        if (activeZoom != null) {
            activeZoom = null;
            zoomVersion++;
        }
    }

    public static void unfreeze() {
        boolean wasFrozen = frozen || activeZoom != null;
        frozen = false;
        snapshot = null;
        activeZoom = null;
        if (wasFrozen) {
            zoomVersion++;
        }
    }

    public static Projection getMainCameraProjection() {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.gameRenderer == null) {
            return null;
        }
        Camera cam = client.gameRenderer.mainCamera();
        if (cam == null) {
            return null;
        }
        return ((CameraAccessor) cam).graffiti_getProjection();
    }

    public static FrozenCameraSnapshot.FrustumBounds computeActiveZoomFrustum(float zNear, float width, float height) {
        FrozenCameraSnapshot snap = snapshot;
        FrozenCameraSnapshot.NormalizedWindow zoom = activeZoom;
        if (snap == null || zoom == null) {
            double halfH = zNear * Math.tan(Math.toRadians(70.0) * 0.5);
            double aspect = height > 0 ? width / height : (16.0 / 9.0);
            double halfW = halfH * aspect;
            return new FrozenCameraSnapshot.FrustumBounds((float) -halfW, (float) halfW, (float) -halfH, (float) halfH);
        }
        return snap.computeZoomFrustum(zoom, zNear, width, height);
    }
}
