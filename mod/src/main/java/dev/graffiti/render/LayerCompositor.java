package dev.graffiti.render;

import dev.graffiti.projection.GraffitiLayerData;

import java.util.List;

/**
 * Склейка стопки слоёв одной поверхности в одну картинку.
 * Прозрачность бинарная, поэтому каждый пиксель берётся из самого верхнего слоя, где он непрозрачен.
 * Слои накладываются снизу вверх: O(N·K) на поверхность (N пикселей, K ≤ 8 слоёв); считается только при изменении стопки.
 */
final class LayerCompositor {
    private LayerCompositor() {
    }

    /** Размер склейки — наибольший среди слоёв; меньшие слои растягиваются методом ближайшего соседа. */
    static int compositeWidth(List<GraffitiLayerData> bottomToTop) {
        int w = 1;
        for (GraffitiLayerData d : bottomToTop) {
            w = Math.max(w, d.width());
        }
        return w;
    }

    static int compositeHeight(List<GraffitiLayerData> bottomToTop) {
        int h = 1;
        for (GraffitiLayerData d : bottomToTop) {
            h = Math.max(h, d.height());
        }
        return h;
    }

    static int[] composite(List<GraffitiLayerData> bottomToTop, int width, int height) {
        int[] out = new int[width * height];
        for (GraffitiLayerData d : bottomToTop) {
            int[] src = d.pixelsArgb();
            int sw = d.width();
            int sh = d.height();
            for (int y = 0; y < height; y++) {
                int srcRow = (y * sh / height) * sw;
                int dstRow = y * width;
                for (int x = 0; x < width; x++) {
                    int p = src[srcRow + x * sw / width];
                    if ((p >>> 24) == 255) {
                        out[dstRow + x] = p;
                    }
                }
            }
        }
        return out;
    }
}
