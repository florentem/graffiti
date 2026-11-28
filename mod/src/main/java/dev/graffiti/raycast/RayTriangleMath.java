package dev.graffiti.raycast;

import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Чистая математика 3D-DDA воксельного обхода и пересечения луча с треугольниками/квадами моделей
 * (алгоритм Мёллера — Трумбора с отсечением нелицевых граней по CCW-порядку OpenGL).
 */
public final class RayTriangleMath {
    private static final double EPS = 1e-7;

    public record TriangleHit(double distance, double uBary, double vBary) {
    }

    public record QuadHit(double distance, float uAtlas, float vAtlas, float quadU, float quadV) {
    }

    public record SurfaceDims(int width, int height) {
    }

    @FunctionalInterface
    public interface VoxelVisitor {
        /**
         * Обрабатывает блок (bx, by, bz), пересекаемый лучом на отрезке [tEnter, tExit].
         * Возвращает false, чтобы прервать обход раньше.
         */
        boolean visit(int bx, int by, int bz, double tEnter, double tExit);
    }

    private RayTriangleMath() {
    }

    /**
     * Пересечение луча (origin, dir) с треугольником (v0, v1, v2) в локальной системе координат.
     * Возвращает попадание только с лицевой стороны (CCW: (v1 - v0) x (v2 - v0) навстречу лучу).
     */
    public static TriangleHit intersectFrontTriangle(
            double ox, double oy, double oz,
            double dx, double dy, double dz,
            Vector3fc v0, Vector3fc v1, Vector3fc v2,
            double maxDist) {
        double e1x = v1.x() - v0.x();
        double e1y = v1.y() - v0.y();
        double e1z = v1.z() - v0.z();

        double e2x = v2.x() - v0.x();
        double e2y = v2.y() - v0.y();
        double e2z = v2.z() - v0.z();

        double px = dy * e2z - dz * e2y;
        double py = dz * e2x - dx * e2z;
        double pz = dx * e2y - dy * e2x;

        double det = e1x * px + e1y * py + e1z * pz;
        if (det <= EPS) {
            return null;
        }
        double invDet = 1.0 / det;

        double tx = ox - v0.x();
        double ty = oy - v0.y();
        double tz = oz - v0.z();

        double u = (tx * px + ty * py + tz * pz) * invDet;
        if (u < -1e-5 || u > 1.0 + 1e-5) {
            return null;
        }

        double qx = ty * e1z - tz * e1y;
        double qy = tz * e1x - tx * e1z;
        double qz = tx * e1y - ty * e1x;

        double v = (dx * qx + dy * qy + dz * qz) * invDet;
        if (v < -1e-5 || u + v > 1.0 + 1e-5) {
            return null;
        }

        double t = (e2x * qx + e2y * qy + e2z * qz) * invDet;
        if (t < 0.0 || t > maxDist) {
            return null;
        }

        double clampedU = Math.max(0.0, Math.min(1.0, u));
        double clampedV = Math.max(0.0, Math.min(1.0 - clampedU, v));
        return new TriangleHit(t, clampedU, clampedV);
    }

    /**
     * Пересекает луч в локальных координатах блока с квадом (p0, p1, p2, p3) и интерполирует UV атласа.
     */
    public static QuadHit intersectFrontQuad(
            double localOx, double localOy, double localOz,
            double dx, double dy, double dz,
            Vector3fc p0, Vector3fc p1, Vector3fc p2, Vector3fc p3,
            float u0, float v0, float u1, float v1, float u2, float v2, float u3, float v3,
            double maxDist) {
        TriangleHit hit1 = intersectFrontTriangle(localOx, localOy, localOz, dx, dy, dz, p0, p1, p2, maxDist);
        if (hit1 != null) {
            double w0 = 1.0 - hit1.uBary() - hit1.vBary();
            float u = (float) (w0 * u0 + hit1.uBary() * u1 + hit1.vBary() * u2);
            float v = (float) (w0 * v0 + hit1.uBary() * v1 + hit1.vBary() * v2);
            float qU = (float) Math.max(0.0, Math.min(1.0, hit1.vBary()));
            float qV = (float) Math.max(0.0, Math.min(1.0, hit1.uBary() + hit1.vBary()));
            return new QuadHit(hit1.distance(), u, v, qU, qV);
        }

        TriangleHit hit2 = intersectFrontTriangle(localOx, localOy, localOz, dx, dy, dz, p0, p2, p3, maxDist);
        if (hit2 != null) {
            double w0 = 1.0 - hit2.uBary() - hit2.vBary();
            float u = (float) (w0 * u0 + hit2.uBary() * u2 + hit2.vBary() * u3);
            float v = (float) (w0 * v0 + hit2.uBary() * v2 + hit2.vBary() * v3);
            float qU = (float) Math.max(0.0, Math.min(1.0, hit2.uBary() + hit2.vBary()));
            float qV = (float) Math.max(0.0, Math.min(1.0, hit2.uBary()));
            return new QuadHit(hit2.distance(), u, v, qU, qV);
        }
        return null;
    }

    /**
     * Билинейная точка на кваде p0(0,0), p1(0,1), p2(1,1), p3(1,0) в локальных координатах блока.
     */
    public static Vec3 bilinearQuadPoint(
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3,
            double qU,
            double qV) {
        double w0 = (1.0 - qU) * (1.0 - qV);
        double w1 = (1.0 - qU) * qV;
        double w2 = qU * qV;
        double w3 = qU * (1.0 - qV);
        return new Vec3(
                w0 * p0.x() + w1 * p1.x() + w2 * p2.x() + w3 * p3.x(),
                w0 * p0.y() + w1 * p1.y() + w2 * p2.y() + w3 * p3.y(),
                w0 * p0.z() + w1 * p1.z() + w2 * p2.z() + w3 * p3.z());
    }

    public static float bilinearScalar(float c0, float c1, float c2, float c3, double qU, double qV) {
        double w0 = (1.0 - qU) * (1.0 - qV);
        double w1 = (1.0 - qU) * qV;
        double w2 = qU * qV;
        double w3 = qU * (1.0 - qV);
        return (float) (w0 * c0 + w1 * c1 + w2 * c2 + w3 * c3);
    }

    /**
     * Вычисляет физическое разрешение сетки текселей квада пропорционально длине его сторон
     * (целый куб 16×16, полублок 16×8, столбик забора 4×16 и т.д.).
     */
    public static SurfaceDims computeSurfaceResolution(
            Vector3fc p0,
            Vector3fc p1,
            Vector3fc p2,
            Vector3fc p3,
            int texelsPerBlock,
            int minRes,
            int maxRes) {
        double uLen = 0.5 * (dist(p0, p3) + dist(p1, p2));
        double vLen = 0.5 * (dist(p0, p1) + dist(p3, p2));
        int w = Math.max(minRes, Math.min(maxRes, (int) Math.round(uLen * texelsPerBlock)));
        int h = Math.max(minRes, Math.min(maxRes, (int) Math.round(vLen * texelsPerBlock)));
        return new SurfaceDims(w, h);
    }

    /**
     * Кодирует 4 вершины квада (p0, p1, p2, p3) в 48-байтовый big-endian массив float32 (формат Go-сервера).
     */
    public static byte[] packQuadVerts(Vector3fc p0, Vector3fc p1, Vector3fc p2, Vector3fc p3) {
        ByteBuffer buf = ByteBuffer.allocate(48).order(ByteOrder.BIG_ENDIAN);
        Vector3fc[] pts = {p0, p1, p2, p3};
        for (Vector3fc p : pts) {
            buf.putFloat(p.x());
            buf.putFloat(p.y());
            buf.putFloat(p.z());
        }
        return buf.array();
    }

    public static float[] unpackQuadVerts(byte[] bytes48) {
        if (bytes48 == null || bytes48.length != 48) {
            throw new IllegalArgumentException("quadVerts must be 48 bytes long");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes48).order(ByteOrder.BIG_ENDIAN);
        float[] out = new float[12];
        for (int i = 0; i < 12; i++) {
            out[i] = buf.getFloat();
        }
        return out;
    }

    public static Vec3 computeNormal(Vector3fc p0, Vector3fc p1, Vector3fc p2) {
        double e1x = p1.x() - p0.x();
        double e1y = p1.y() - p0.y();
        double e1z = p1.z() - p0.z();
        double e2x = p2.x() - p0.x();
        double e2y = p2.y() - p0.y();
        double e2z = p2.z() - p0.z();
        double nx = e1y * e2z - e1z * e2y;
        double ny = e1z * e2x - e1x * e2z;
        double nz = e1x * e2y - e1y * e2x;
        double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-7) {
            return new Vec3(0.0, 1.0, 0.0);
        }
        return new Vec3(nx / len, ny / len, nz / len);
    }

    private static double dist(Vector3fc a, Vector3fc b) {
        double dx = a.x() - b.x();
        double dy = a.y() - b.y();
        double dz = a.z() - b.z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * Быстрый 3D-DDA (Amanatides–Woo) обход вокселей вдоль луча от origin в направлении dir до maxDist.
     */
    public static void traverseVoxels(Vec3 origin, Vec3 dir, double maxDist, VoxelVisitor visitor) {
        double len = dir.length();
        if (len < 1e-9 || maxDist <= 0.0) {
            return;
        }
        double dx = dir.x / len;
        double dy = dir.y / len;
        double dz = dir.z / len;

        int bx = (int) Math.floor(origin.x);
        int by = (int) Math.floor(origin.y);
        int bz = (int) Math.floor(origin.z);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? (bx + 1.0 - origin.x) * tDeltaX : (stepX < 0 ? (origin.x - bx) * tDeltaX : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (by + 1.0 - origin.y) * tDeltaY : (stepY < 0 ? (origin.y - by) * tDeltaY : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (bz + 1.0 - origin.z) * tDeltaZ : (stepZ < 0 ? (origin.z - bz) * tDeltaZ : Double.POSITIVE_INFINITY);

        double t = 0.0;
        while (t <= maxDist) {
            double tNext = Math.min(tMaxX, Math.min(tMaxY, tMaxZ));
            double tExit = Math.min(tNext, maxDist);
            if (!visitor.visit(bx, by, bz, t, tExit)) {
                return;
            }
            if (tNext > maxDist) {
                return;
            }
            t = tNext;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                tMaxX += tDeltaX;
                bx += stepX;
            } else if (tMaxY <= tMaxZ) {
                tMaxY += tDeltaY;
                by += stepY;
            } else {
                tMaxZ += tDeltaZ;
                bz += stepZ;
            }
        }
    }
}
