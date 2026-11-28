package dev.graffiti.canvas;

/**
 * Утилиты работы с RGB/ARGB-цветами мапартов.
 */
public final class ColorUtils {
    private ColorUtils() {
    }

    public static int rgb(int r, int g, int b) {
        return 0xFF000000 | ((clampByte(r) & 0xFF) << 16) | ((clampByte(g) & 0xFF) << 8) | (clampByte(b) & 0xFF);
    }

    public static boolean colorsSimilar(int aArgb, int bArgb, int tolerance) {
        int aa = (aArgb >>> 24) & 0xFF;
        int ba = (bArgb >>> 24) & 0xFF;
        if (Math.abs(aa - ba) > tolerance * 2) {
            return false;
        }
        if (aa == 0 && ba == 0) {
            return true;
        }
        int dr = Math.abs(((aArgb >> 16) & 0xFF) - ((bArgb >> 16) & 0xFF));
        int dg = Math.abs(((aArgb >> 8) & 0xFF) - ((bArgb >> 8) & 0xFF));
        int db = Math.abs((aArgb & 0xFF) - (bArgb & 0xFF));
        return dr <= tolerance && dg <= tolerance && db <= tolerance;
    }

    public static String toHexRgb(int argb) {
        return String.format("#%06X", argb & 0x00FFFFFF);
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
