package dev.graffiti.projection;

import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.raycast.ModelRaycaster;
import dev.graffiti.raycast.RayTriangleMath;
import dev.graffiti.render.GraffitiWorldStore;
import dev.graffiti.selection.ScreenSelection;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Определяет сохранённые рисунки (серверные или локальные), видимые в выделенной зоне,
 * с сохранением реального порядка наложения (seq).
 */
public final class ZoneDrawingMatcher {
    @FunctionalInterface
    public interface SurfaceVisibilityCheck {
        boolean isVisibleAlongRay(GraffitiLayerData layer, Vec3 rayDir, double layerDistance);
    }

    public record ZoneDrawingInfo(
            boolean local,
            long drawingId,
            long seq,
            int orderIndex,
            int totalCount,
            String authorName,
            int surfaceCount) {
        public GraffitiWorldStore.PreviewTarget previewTarget() {
            return new GraffitiWorldStore.PreviewTarget(local, drawingId);
        }
    }

    private static final double NEAR_CLIP_DEPTH = 0.02;

    private ZoneDrawingMatcher() {
    }

    public static List<ZoneDrawingInfo> findIntersectingDrawings(
            Minecraft client,
            ClientLevel level,
            ScreenSelection selection,
            double maxDistance,
            List<GraffitiWorldStore.DrawingSummary> candidates) {
        if (selection == null) {
            return List.of();
        }
        FrozenCameraSnapshot snapshot = selection.cameraSnapshot();
        SurfaceVisibilityCheck vis = (client != null && level != null)
                ? (layer, rayDir, layerDist) -> {
            ModelRaycaster.TexelHit hit = ModelRaycaster.raycastVisibleTexel(
                    client, level, snapshot.position(), rayDir, layerDist + 0.25);
            return hit == null || hit.pos().equals(layer.blockPos()) || hit.distance() >= layerDist - 0.12;
        }
                : null;
        return findIntersectingDrawings(snapshot, selection.window(), maxDistance, candidates, vis);
    }

    public static List<ZoneDrawingInfo> findIntersectingDrawings(
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow window,
            double maxDistance,
            List<GraffitiWorldStore.DrawingSummary> candidates,
            SurfaceVisibilityCheck visibilityCheck) {
        if (snapshot == null || window == null || candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        List<GraffitiWorldStore.DrawingSummary> matched = new ArrayList<>();
        for (GraffitiWorldStore.DrawingSummary drawing : candidates) {
            if (doesDrawingIntersectZone(snapshot, window, maxDistance, drawing, visibilityCheck)) {
                matched.add(drawing);
            }
        }
        matched.sort(Comparator.comparingLong(GraffitiWorldStore.DrawingSummary::seq));

        int total = matched.size();
        List<ZoneDrawingInfo> result = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            GraffitiWorldStore.DrawingSummary d = matched.get(i);
            result.add(new ZoneDrawingInfo(
                    d.local(),
                    d.drawingId(),
                    d.seq(),
                    i + 1,
                    total,
                    d.authorName(),
                    d.layers().size()));
        }
        return result;
    }

    private static boolean doesDrawingIntersectZone(
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow window,
            double maxDistance,
            GraffitiWorldStore.DrawingSummary drawing,
            SurfaceVisibilityCheck visibilityCheck) {
        for (GraffitiLayerData layer : drawing.layers()) {
            if (doesLayerIntersectZone(snapshot, window, maxDistance, layer, visibilityCheck)) {
                return true;
            }
        }
        return false;
    }

    static boolean doesLayerIntersectZone(
            FrozenCameraSnapshot snapshot,
            FrozenCameraSnapshot.NormalizedWindow window,
            double maxDistance,
            GraffitiLayerData layer,
            SurfaceVisibilityCheck visibilityCheck) {
        Vec3 camPos = snapshot.position();
        double bx = layer.blockPos().getX();
        double by = layer.blockPos().getY();
        double bz = layer.blockPos().getZ();

        // Проверка ориентации грани к камере (идентично GraffitiWorldRenderer.isQuadFrontFacing).
        Vector3fc p0 = layer.p0();
        double fdx = camPos.x - (bx + p0.x());
        double fdy = camPos.y - (by + p0.y());
        double fdz = camPos.z - (bz + p0.z());
        if (layer.normal().x * fdx + layer.normal().y * fdy + layer.normal().z * fdz <= -1e-4) {
            return false;
        }

        int w = layer.width();
        int h = layer.height();
        int[] pixels = layer.pixelsArgb();
        int minTx = w;
        int minTy = h;
        int maxTx = -1;
        int maxTy = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if ((pixels[row + x] >>> 24) >= 128) {
                    if (x < minTx) minTx = x;
                    if (x > maxTx) maxTx = x;
                    if (y < minTy) minTy = y;
                    if (y > maxTy) maxTy = y;
                }
            }
        }
        if (maxTx < minTx || maxTy < minTy) {
            return false;
        }

        double uMin = minTx / (double) w;
        double uMax = (maxTx + 1.0) / w;
        double vMin = minTy / (double) h;
        double vMax = (maxTy + 1.0) / h;

        Vec3 wp0 = worldPointOnQuad(layer, uMin, vMin);
        Vec3 wp1 = worldPointOnQuad(layer, uMin, vMax);
        Vec3 wp2 = worldPointOnQuad(layer, uMax, vMax);
        Vec3 wp3 = worldPointOnQuad(layer, uMax, vMin);
        Vec3 wCenter = worldPointOnQuad(layer, 0.5 * (uMin + uMax), 0.5 * (vMin + vMax));

        double minDist = Math.min(
                camPos.distanceTo(wCenter),
                Math.min(
                        Math.min(camPos.distanceTo(wp0), camPos.distanceTo(wp1)),
                        Math.min(camPos.distanceTo(wp2), camPos.distanceTo(wp3))));
        if (minDist > maxDistance + 2.0) {
            return false;
        }

        List<Vec3> clipped = clipPolygonToNearPlane(List.of(wp0, wp1, wp2, wp3), camPos, snapshot.forward());
        if (clipped.isEmpty()) {
            return false;
        }

        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        List<double[]> projectedPoints = new ArrayList<>(clipped.size() + 1);
        for (Vec3 pt : clipped) {
            FrozenCameraSnapshot.ScreenPoint sp = snapshot.worldToScreen(pt, null);
            if (sp != null) {
                minX = Math.min(minX, sp.normX());
                minY = Math.min(minY, sp.normY());
                maxX = Math.max(maxX, sp.normX());
                maxY = Math.max(maxY, sp.normY());
                projectedPoints.add(new double[]{sp.normX(), sp.normY()});
            }
        }
        FrozenCameraSnapshot.ScreenPoint centerSp = snapshot.worldToScreen(wCenter, null);
        if (centerSp != null) {
            projectedPoints.add(new double[]{centerSp.normX(), centerSp.normY()});
        }
        if (projectedPoints.isEmpty()) {
            return false;
        }

        if (maxX < window.left() || minX > window.right() || maxY < window.top() || minY > window.bottom()) {
            return false;
        }

        if (visibilityCheck == null) {
            return true;
        }

        double ovLeft = Math.max(window.left(), minX);
        double ovRight = Math.min(window.right(), maxX);
        double ovTop = Math.max(window.top(), minY);
        double ovBottom = Math.min(window.bottom(), maxY);

        List<double[]> sampleCoords = new ArrayList<>(24);
        if (centerSp != null && isInsideWindow(centerSp.normX(), centerSp.normY(), window)) {
            sampleCoords.add(new double[]{centerSp.normX(), centerSp.normY()});
        }
        for (double[] pt : projectedPoints) {
            if (centerSp != null) {
                // Чуть сдвигаем углы к центру окрашенной зоны, чтобы луч уверенно попал внутрь квада.
                double ix = pt[0] * 0.92 + centerSp.normX() * 0.08;
                double iy = pt[1] * 0.92 + centerSp.normY() * 0.08;
                if (isInsideWindow(ix, iy, window)) {
                    sampleCoords.add(new double[]{ix, iy});
                }
            }
        }
        for (int gy = 0; gy < 4; gy++) {
            double sy = ovTop + ((gy + 0.5) / 4.0) * (ovBottom - ovTop);
            for (int gx = 0; gx < 4; gx++) {
                double sx = ovLeft + ((gx + 0.5) / 4.0) * (ovRight - ovLeft);
                sampleCoords.add(new double[]{sx, sy});
            }
        }

        double localOx = camPos.x - bx;
        double localOy = camPos.y - by;
        double localOz = camPos.z - bz;
        double uMargin = 1.0 / w;
        double vMargin = 1.0 / h;

        for (double[] uv : sampleCoords) {
            Vec3 rayDir = snapshot.screenRay(uv[0], uv[1], null);
            RayTriangleMath.QuadHit qHit = RayTriangleMath.intersectFrontQuad(
                    localOx, localOy, localOz,
                    rayDir.x, rayDir.y, rayDir.z,
                    layer.p0(), layer.p1(), layer.p2(), layer.p3(),
                    0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.0f,
                    maxDistance + 1.0);
            if (qHit == null) {
                continue;
            }
            if (qHit.quadU() < uMin - uMargin || qHit.quadU() > uMax + uMargin
                    || qHit.quadV() < vMin - vMargin || qHit.quadV() > vMax + vMargin) {
                continue;
            }
            if (visibilityCheck.isVisibleAlongRay(layer, rayDir, qHit.distance())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInsideWindow(double x, double y, FrozenCameraSnapshot.NormalizedWindow win) {
        return x >= win.left() && x <= win.right() && y >= win.top() && y <= win.bottom();
    }

    private static Vec3 worldPointOnQuad(GraffitiLayerData l, double u, double v) {
        double w00 = (1.0 - u) * (1.0 - v);
        double w01 = (1.0 - u) * v;
        double w11 = u * v;
        double w10 = u * (1.0 - v);
        double lx = w00 * l.p0().x() + w01 * l.p1().x() + w11 * l.p2().x() + w10 * l.p3().x();
        double ly = w00 * l.p0().y() + w01 * l.p1().y() + w11 * l.p2().y() + w10 * l.p3().y();
        double lz = w00 * l.p0().z() + w01 * l.p1().z() + w11 * l.p2().z() + w10 * l.p3().z();
        return new Vec3(l.blockPos().getX() + lx, l.blockPos().getY() + ly, l.blockPos().getZ() + lz);
    }

    private static List<Vec3> clipPolygonToNearPlane(List<Vec3> poly, Vec3 camPos, Vec3 forward) {
        List<Vec3> out = new ArrayList<>(poly.size() + 2);
        int n = poly.size();
        for (int i = 0; i < n; i++) {
            Vec3 cur = poly.get(i);
            Vec3 next = poly.get((i + 1) % n);
            double dCur = cur.subtract(camPos).dot(forward) - NEAR_CLIP_DEPTH;
            double dNext = next.subtract(camPos).dot(forward) - NEAR_CLIP_DEPTH;
            boolean inCur = dCur >= 0.0;
            boolean inNext = dNext >= 0.0;
            if (inCur) {
                out.add(cur);
            }
            if (inCur != inNext) {
                double t = dCur / (dCur - dNext);
                out.add(cur.lerp(next, t));
            }
        }
        return out;
    }
}
