package dev.graffiti.canvas;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

/**
 * Логический холст рисования граффити для Этапа 4.
 *
 * Особенности:
 * - принимает строго цвета из выживательской палитры мапартов (61 оттенок × 3 тона = 183 цвета);
 * - поддерживает круглую и квадратную форму кисти и ластика без полупрозрачного смешивания;
 * - лениво кэширует маску видимых поверхностей моделей (SurfaceMaskSampler), чтобы краска
 *   ложилась только на реальные непрозрачные пиксели блоков и не оставалась в пустом небе;
 * - поддерживает историю Undo/Redo.
 */
public final class GraffitiCanvas {
    public enum BrushShape {
        ROUND,
        SQUARE
    }

    public record Dimensions(int width, int height) {
    }

    @FunctionalInterface
    public interface SurfaceMaskSampler {
        boolean isPaintable(int cx, int cy);
    }

    private static final byte MASK_UNKNOWN = 0;
    private static final byte MASK_PAINTABLE = 1;
    private static final byte MASK_EMPTY = 2;
    private static final int MAX_UNDO_HISTORY = 24;

    private final int width;
    private final int height;
    private final SurfaceMaskSampler maskSampler;
    private final int[] pixels;
    private final byte[] surfaceMask;

    private final Deque<int[]> undoStack = new ArrayDeque<>();
    private final Deque<int[]> redoStack = new ArrayDeque<>();

    private int[] activeStrokeBase;
    private boolean activeStrokeIsEraser;
    private boolean dirtyForTexture = true;

    public GraffitiCanvas(int width, int height, SurfaceMaskSampler maskSampler) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid canvas size: " + width + "x" + height);
        }
        this.width = width;
        this.height = height;
        this.maskSampler = maskSampler != null ? maskSampler : (x, y) -> true;
        this.pixels = new int[width * height];
        this.surfaceMask = new byte[width * height];
    }

    /**
     * Вычисляет разрешение логического холста по размеру окна в GUI и лимиту maxCanvasSize,
     * сохраняя точное соотношение сторон квадратных пикселей экрана.
     */
    public static Dimensions computeDimensions(int windowPxWidth, int windowPxHeight, int maxCanvasSize) {
        int safeMax = Math.max(64, maxCanvasSize);
        int w = Math.max(1, windowPxWidth);
        int h = Math.max(1, windowPxHeight);
        if (w >= h) {
            int cw = safeMax;
            int ch = Math.max(16, (int) Math.round(safeMax * ((double) h / w)));
            return new Dimensions(cw, ch);
        }
        int ch = safeMax;
        int cw = Math.max(16, (int) Math.round(safeMax * ((double) w / h)));
        return new Dimensions(cw, ch);
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public int getPixel(int x, int y) {
        if (x < 0 || x >= width || y < 0 || y >= height) {
            return 0;
        }
        return pixels[y * width + x];
    }

    public boolean consumeDirtyFlag() {
        boolean was = dirtyForTexture;
        dirtyForTexture = false;
        return was;
    }

    public boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public boolean canRedo() {
        return !redoStack.isEmpty();
    }

    /**
     * Лениво определяет и кэширует, попадает ли пиксель холста (cx, cy) на непрозрачный тексель модели.
     */
    public boolean isPaintable(int cx, int cy) {
        if (cx < 0 || cx >= width || cy < 0 || cy >= height) {
            return false;
        }
        int idx = cy * width + cx;
        byte cached = surfaceMask[idx];
        if (cached != MASK_UNKNOWN) {
            return cached == MASK_PAINTABLE;
        }
        boolean hit = maskSampler.isPaintable(cx, cy);
        surfaceMask[idx] = hit ? MASK_PAINTABLE : MASK_EMPTY;
        return hit;
    }

    public void beginStroke(boolean isEraser) {
        activeStrokeBase = pixels.clone();
        activeStrokeIsEraser = isEraser;
    }

    public void endStroke() {
        if (activeStrokeBase == null) {
            return;
        }
        if (!Arrays.equals(activeStrokeBase, pixels)) {
            pushUndoSnapshot(activeStrokeBase);
        }
        activeStrokeBase = null;
    }

    public void cancelActiveStroke() {
        if (activeStrokeBase != null) {
            System.arraycopy(activeStrokeBase, 0, pixels, 0, pixels.length);
            activeStrokeBase = null;
            dirtyForTexture = true;
        }
    }

    /**
     * Проводит жёсткий мазок круглой или квадратной кистью/ластиком строго выбранным мапарт-цветом.
     */
    public void strokeSegment(
            double x0,
            double y0,
            double x1,
            double y1,
            float radiusPx,
            BrushShape shape,
            int mapArtArgb) {
        if (activeStrokeBase == null) {
            beginStroke(false);
        }
        if (!activeStrokeIsEraser && !MapArtPalette.isAllowedArgb(mapArtArgb)) {
            throw new IllegalArgumentException(
                    "Color is outside the allowed survival map-art palette: " + ColorUtils.toHexRgb(mapArtArgb));
        }

        float effRadius = Math.max(0.5f, radiusPx);
        int minX = Math.max(0, (int) Math.floor(Math.min(x0, x1) - effRadius - 1.0));
        int maxX = Math.min(width - 1, (int) Math.ceil(Math.max(x0, x1) + effRadius + 1.0));
        int minY = Math.max(0, (int) Math.floor(Math.min(y0, y1) - effRadius - 1.0));
        int maxY = Math.min(height - 1, (int) Math.ceil(Math.max(y0, y1) + effRadius + 1.0));

        double segDx = x1 - x0;
        double segDy = y1 - y0;
        double segLenSq = segDx * segDx + segDy * segDy;
        int writeValue = activeStrokeIsEraser ? 0 : mapArtArgb;

        for (int py = minY; py <= maxY; py++) {
            double cy = py + 0.5;
            for (int px = minX; px <= maxX; px++) {
                double cx = px + 0.5;
                boolean inside = hitsShapeSegment(cx, cy, x0, y0, x1, y1, effRadius, shape);
                if (!inside) {
                    continue;
                }
                if (!activeStrokeIsEraser && !isPaintable(px, py)) {
                    continue;
                }
                int idx = py * width + px;
                if (pixels[idx] != writeValue) {
                    pixels[idx] = writeValue;
                    dirtyForTexture = true;
                }
            }
        }
    }

    /** Откатывает текущий незавершённый мазок к началу, оставляя его активным (превью Shift-линии). */
    public void resetActiveStrokePreview() {
        if (activeStrokeBase != null) {
            System.arraycopy(activeStrokeBase, 0, pixels, 0, pixels.length);
            dirtyForTexture = true;
        }
    }

    /**
     * Заливка связной (по 4 соседям) области того же значения, что в (x, y), цветом mapArtArgb.
     * Один шаг Undo; возвращает число закрашенных пикселей (0 — нечего заливать).
     */
    public int floodFill(int x, int y, int mapArtArgb) {
        if (!MapArtPalette.isAllowedArgb(mapArtArgb)) {
            throw new IllegalArgumentException(
                    "Color is outside the allowed survival map-art palette: " + ColorUtils.toHexRgb(mapArtArgb));
        }
        if (x < 0 || x >= width || y < 0 || y >= height) {
            return 0;
        }
        int target = pixels[y * width + x];
        if (target == mapArtArgb) {
            return 0;
        }
        int[] before = pixels.clone();
        int filled = 0;
        int[] stack = new int[width * height];
        int top = 0;
        stack[top++] = y * width + x;
        pixels[y * width + x] = mapArtArgb;
        while (top > 0) {
            int idx = stack[--top];
            filled++;
            int px = idx % width;
            int py = idx / width;
            if (px > 0 && pixels[idx - 1] == target && isPaintable(px - 1, py)) {
                pixels[idx - 1] = mapArtArgb;
                stack[top++] = idx - 1;
            }
            if (px < width - 1 && pixels[idx + 1] == target && isPaintable(px + 1, py)) {
                pixels[idx + 1] = mapArtArgb;
                stack[top++] = idx + 1;
            }
            if (py > 0 && pixels[idx - width] == target && isPaintable(px, py - 1)) {
                pixels[idx - width] = mapArtArgb;
                stack[top++] = idx - width;
            }
            if (py < height - 1 && pixels[idx + width] == target && isPaintable(px, py + 1)) {
                pixels[idx + width] = mapArtArgb;
                stack[top++] = idx + width;
            }
        }
        pushUndoSnapshot(before);
        dirtyForTexture = true;
        return filled;
    }

    public void clear() {
        if (!hasPaintedPixels()) {
            return;
        }
        pushUndoSnapshot(pixels.clone());
        Arrays.fill(pixels, 0);
        dirtyForTexture = true;
    }

    public boolean undo() {
        if (undoStack.isEmpty()) {
            return false;
        }
        redoStack.push(pixels.clone());
        int[] prev = undoStack.pop();
        System.arraycopy(prev, 0, pixels, 0, pixels.length);
        dirtyForTexture = true;
        return true;
    }

    public boolean redo() {
        if (redoStack.isEmpty()) {
            return false;
        }
        undoStack.push(pixels.clone());
        int[] next = redoStack.pop();
        System.arraycopy(next, 0, pixels, 0, pixels.length);
        dirtyForTexture = true;
        return true;
    }

    public boolean hasPaintedPixels() {
        for (int p : pixels) {
            if ((p >>> 24) > 0) {
                return true;
            }
        }
        return false;
    }

    public int countPaintedPixels() {
        int count = 0;
        for (int p : pixels) {
            if ((p >>> 24) > 0) {
                count++;
            }
        }
        return count;
    }

    public int[] exportPixelsCopy() {
        return pixels.clone();
    }

    private void pushUndoSnapshot(int[] snapshot) {
        if (undoStack.size() >= MAX_UNDO_HISTORY) {
            undoStack.removeLast();
        }
        undoStack.push(snapshot);
        redoStack.clear();
    }

    public static boolean hitsShapeSegment(
            double px,
            double py,
            double x0,
            double y0,
            double x1,
            double y1,
            float radius,
            BrushShape shape) {
        double segDx = x1 - x0;
        double segDy = y1 - y0;
        if (shape == BrushShape.SQUARE) {
            return hitsSquareSegment(px, py, x0, y0, segDx, segDy, radius);
        }
        double segLenSq = segDx * segDx + segDy * segDy;
        return hitsRoundSegment(px, py, x0, y0, segDx, segDy, segLenSq, radius);
    }

    private static boolean hitsRoundSegment(
            double cx,
            double cy,
            double x0,
            double y0,
            double segDx,
            double segDy,
            double segLenSq,
            float radius) {
        double proj = segLenSq > 1e-6
                ? Math.max(0.0, Math.min(1.0, ((cx - x0) * segDx + (cy - y0) * segDy) / segLenSq))
                : 0.0;
        double dist = Math.hypot(cx - (x0 + proj * segDx), cy - (y0 + proj * segDy));
        return dist <= radius;
    }

    private static boolean hitsSquareSegment(
            double cx,
            double cy,
            double x0,
            double y0,
            double segDx,
            double segDy,
            float radius) {
        double minX = cx - radius;
        double maxX = cx + radius;
        double minY = cy - radius;
        double maxY = cy + radius;

        double tMin = 0.0;
        double tMax = 1.0;

        if (Math.abs(segDx) < 1e-9) {
            if (x0 < minX || x0 > maxX) {
                return false;
            }
        } else {
            double invDx = 1.0 / segDx;
            double tx1 = (minX - x0) * invDx;
            double tx2 = (maxX - x0) * invDx;
            tMin = Math.max(tMin, Math.min(tx1, tx2));
            tMax = Math.min(tMax, Math.max(tx1, tx2));
        }

        if (Math.abs(segDy) < 1e-9) {
            if (y0 < minY || y0 > maxY) {
                return false;
            }
        } else {
            double invDy = 1.0 / segDy;
            double ty1 = (minY - y0) * invDy;
            double ty2 = (maxY - y0) * invDy;
            tMin = Math.max(tMin, Math.min(ty1, ty2));
            tMax = Math.min(tMax, Math.max(ty1, ty2));
        }

        return tMin <= tMax;
    }
}
