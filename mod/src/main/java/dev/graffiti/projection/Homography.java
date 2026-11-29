package dev.graffiti.projection;

/**
 * Перспективное отображение единичного квадрата (u, v) ∈ [0,1]² на произвольный выпуклый четырёхугольник
 * и обратно. Углы: 0 — (0,0), 1 — (1,0), 2 — (1,1), 3 — (0,1).
 *
 * Шаблон накладывается обратным отображением: для каждого целевого текселя поверхности берётся точка
 * шаблона под ним, поэтому дыр между пикселями не бывает при любом растяжении и перекосе.
 */
public final class Homography {
    private final double[] m;
    private final double[] inv;

    private Homography(double[] m) {
        this.m = m;
        this.inv = invert(m);
    }

    /** null — вырожденный четырёхугольник (углы на одной прямой и т.п.). */
    public static Homography fromUnitSquare(double[] qx, double[] qy) {
        double x0 = qx[0], y0 = qy[0], x1 = qx[1], y1 = qy[1], x2 = qx[2], y2 = qy[2], x3 = qx[3], y3 = qy[3];
        double sx = x0 - x1 + x2 - x3;
        double sy = y0 - y1 + y2 - y3;
        double dx1 = x1 - x2;
        double dx2 = x3 - x2;
        double dy1 = y1 - y2;
        double dy2 = y3 - y2;
        double g;
        double h;
        if (Math.abs(sx) < 1e-12 && Math.abs(sy) < 1e-12) {
            g = 0.0;
            h = 0.0;
        } else {
            double den = dx1 * dy2 - dx2 * dy1;
            if (Math.abs(den) < 1e-12) {
                return null;
            }
            g = (sx * dy2 - dx2 * sy) / den;
            h = (dx1 * sy - sx * dy1) / den;
        }
        double[] m = {
                x1 - x0 + g * x1, x3 - x0 + h * x3, x0,
                y1 - y0 + g * y1, y3 - y0 + h * y3, y0,
                g, h, 1.0
        };
        double[] inv = invert(m);
        return inv == null ? null : new Homography(m);
    }

    /** (u, v) → точка четырёхугольника. */
    public double[] forward(double u, double v) {
        return apply(m, u, v);
    }

    /** Точка плоскости → (u, v); внутри четырёхугольника это [0,1]². */
    public double[] inverse(double x, double y) {
        return apply(inv, x, y);
    }

    private static double[] apply(double[] a, double x, double y) {
        double w = a[6] * x + a[7] * y + a[8];
        return new double[]{(a[0] * x + a[1] * y + a[2]) / w, (a[3] * x + a[4] * y + a[5]) / w};
    }

    private static double[] invert(double[] a) {
        double c00 = a[4] * a[8] - a[5] * a[7];
        double c01 = a[5] * a[6] - a[3] * a[8];
        double c02 = a[3] * a[7] - a[4] * a[6];
        double det = a[0] * c00 + a[1] * c01 + a[2] * c02;
        if (Math.abs(det) < 1e-15) {
            return null;
        }
        double k = 1.0 / det;
        return new double[]{
                c00 * k, (a[2] * a[7] - a[1] * a[8]) * k, (a[1] * a[5] - a[2] * a[4]) * k,
                c01 * k, (a[0] * a[8] - a[2] * a[6]) * k, (a[2] * a[3] - a[0] * a[5]) * k,
                c02 * k, (a[1] * a[6] - a[0] * a[7]) * k, (a[0] * a[4] - a[1] * a[3]) * k
        };
    }
}
