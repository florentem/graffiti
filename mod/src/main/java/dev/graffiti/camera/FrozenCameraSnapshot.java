package dev.graffiti.camera;

import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/**
 * Неизменяемый снимок замороженной перспективы камеры и опционального оптического зума.
 * Позволяет переводить любые экранные координаты (как в обычном замороженном виде,
 * так и в зазумленном на весь экран) в точные 3D-лучи единой перспективной модели.
 */
public record FrozenCameraSnapshot(
        Vec3 position,
        float yRot,
        float xRot,
        float fovDegrees,
        Vec3 forward,
        Vec3 up,
        Vec3 right,
        float aspectRatio) {

    /**
     * Нормализованное выделенное окошко на исходном замороженном экране ([0..1]).
     */
    public record NormalizedWindow(double left, double top, double right, double bottom) {
        public NormalizedWindow {
            if (right <= left || bottom <= top) {
                throw new IllegalArgumentException("Invalid window bounds: " + left + "," + top + ".." + right + "," + bottom);
            }
        }

        public double width() {
            return right - left;
        }

        public double height() {
            return bottom - top;
        }

        public double centerX() {
            return 0.5 * (left + right);
        }

        public double centerY() {
            return 0.5 * (top + bottom);
        }

        /**
         * Масштаб сужения фрустума при полном зуме окна на экран без искажения пропорций.
         */
        public double zoomNormScale() {
            return Math.max(width(), height());
        }

        /**
         * Координаты границ этого окошка на зазумленном экране ([0..1]).
         */
        public NormalizedWindow boundsOnZoomedScreen() {
            double s = zoomNormScale();
            double zw = width() / s;
            double zh = height() / s;
            return new NormalizedWindow(
                    0.5 - 0.5 * zw,
                    0.5 - 0.5 * zh,
                    0.5 + 0.5 * zw,
                    0.5 + 0.5 * zh);
        }
    }

    /**
     * Проекция мировой 3D-точки на экран [0..1] × [0..1].
     */
    public record ScreenPoint(double normX, double normY, double depth) {
    }

    /**
     * Параметры асимметричного фрустума на ближней плоскости zNear для Matrix4f.setFrustum.
     */
    public record FrustumBounds(float left, float right, float bottom, float top) {
    }

    /**
     * Преобразует уже вычисленную ванильную перспективную матрицу (включая reversed-Z глубину)
     * в матрицу асимметричного оптического зума выбранного окошка win на весь экран.
     */
    public static void applyZoomToPerspectiveMatrix(Matrix4f perspectiveMatrix, NormalizedWindow win) {
        double scale = win.zoomNormScale();
        double cx = 2.0 * win.centerX() - 1.0;
        double cy = 1.0 - 2.0 * win.centerY();
        perspectiveMatrix.m00((float) (perspectiveMatrix.m00() / scale));
        perspectiveMatrix.m11((float) (perspectiveMatrix.m11() / scale));
        perspectiveMatrix.m20((float) (cx / scale));
        perspectiveMatrix.m21((float) (cy / scale));
    }

    /**
     * Вычисляет границы асимметричного фрустума, разворачивающего окно win на полный экран
     * без сдвига точки камеры и без искажения соотношения сторон 3D-сцены.
     */
    public FrustumBounds computeZoomFrustum(NormalizedWindow win, float zNear, float renderWidth, float renderHeight) {
        double activeAspect = renderHeight > 0.0f ? (renderWidth / renderHeight) : aspectRatio;
        double halfH = zNear * Math.tan(Math.toRadians(fovDegrees) * 0.5);
        double halfW = halfH * activeAspect;

        double centerX = (2.0 * win.centerX() - 1.0) * halfW;
        double centerY = (1.0 - 2.0 * win.centerY()) * halfH;

        double scale = win.zoomNormScale();
        double newHalfH = scale * halfH;
        double newHalfW = scale * halfW;

        return new FrustumBounds(
                (float) (centerX - newHalfW),
                (float) (centerX + newHalfW),
                (float) (centerY - newHalfH),
                (float) (centerY + newHalfH));
    }

    /**
     * Строит 3D-луч мировых координат для точки экрана (normX, normY) ∈ [0..1]
     * с учётом активного оптического зума (если zoom != null).
     */
    public Vec3 screenRay(double normX, double normY, NormalizedWindow zoom) {
        FrustumBounds f = zoom != null
                ? computeZoomFrustum(zoom, 1.0f, aspectRatio, 1.0f)
                : unzoomedUnitFrustum();

        double dirX = f.left() + normX * (f.right() - f.left());
        double dirY = f.top() - normY * (f.top() - f.bottom());
        return forward
                .add(right.scale(dirX))
                .add(up.scale(dirY))
                .normalize();
    }

    /**
     * Проецирует 3D-точку мира в нормализованные экранные координаты [0..1]
     * с учётом активного оптического зума (или null для исходного замороженного вида).
     * Возвращает null, если точка находится позади плоскости камеры.
     */
    public ScreenPoint worldToScreen(Vec3 worldPos, NormalizedWindow zoom) {
        Vec3 delta = worldPos.subtract(position);
        double depth = delta.dot(forward);
        if (depth <= 1e-4) {
            return null;
        }
        double vx = delta.dot(right) / depth;
        double vy = delta.dot(up) / depth;

        FrustumBounds f = zoom != null
                ? computeZoomFrustum(zoom, 1.0f, aspectRatio, 1.0f)
                : unzoomedUnitFrustum();
        double normX = (vx - f.left()) / (f.right() - f.left());
        double normY = (f.top() - vy) / (f.top() - f.bottom());
        return new ScreenPoint(normX, normY, depth);
    }

    /**
     * Переводит точку на зазумленном экране (zoomNormX, zoomNormY) ∈ [0..1]
     * обратно в исходные нормализованные координаты замороженного экрана.
     */
    public static double zoomedToOriginalX(double zoomNormX, NormalizedWindow win) {
        double s = win.zoomNormScale();
        return win.centerX() + (zoomNormX - 0.5) * s;
    }

    public static double zoomedToOriginalY(double zoomNormY, NormalizedWindow win) {
        double s = win.zoomNormScale();
        return win.centerY() + (zoomNormY - 0.5) * s;
    }

    private FrustumBounds unzoomedUnitFrustum() {
        double halfH = Math.tan(Math.toRadians(fovDegrees) * 0.5);
        double halfW = halfH * aspectRatio;
        return new FrustumBounds((float) -halfW, (float) halfW, (float) -halfH, (float) halfH);
    }
}
