package dev.graffiti.template;

import java.util.Arrays;

/**
 * Локальный шаблон граффити: картинка из цветов мапарт-палитры, прозрачная там, где не рисовали.
 * pixels — ARGB по строкам (alpha 0 или 255).
 */
public record GraffitiTemplate(String name, int width, int height, int[] pixels) {
    public GraffitiTemplate {
        if (width <= 0 || height <= 0 || pixels.length != width * height) {
            throw new IllegalArgumentException("Invalid template size " + width + "x" + height);
        }
        pixels = Arrays.copyOf(pixels, pixels.length);
    }

    public int pixel(int x, int y) {
        return pixels[y * width + x];
    }

    /**
     * Обрезает пустые прозрачные поля по краям, чтобы рамка вставки облегала сам рисунок.
     * Возвращает null, если на холсте ничего нет.
     */
    public static GraffitiTemplate cropToContent(String name, int width, int height, int[] pixels) {
        int minX = width;
        int minY = height;
        int maxX = -1;
        int maxY = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if ((pixels[y * width + x] >>> 24) != 0) {
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        if (maxX < 0) {
            return null;
        }
        int w = maxX - minX + 1;
        int h = maxY - minY + 1;
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            System.arraycopy(pixels, (minY + y) * width + minX, out, y * w, w);
        }
        return new GraffitiTemplate(name, w, h, out);
    }
}
