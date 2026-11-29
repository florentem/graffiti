package dev.graffiti.ui;

/** Прямоугольник GUI-разметки панелей граффити. */
record Rect(int x, int y, int w, int h) {
    static final Rect EMPTY = new Rect(0, 0, 0, 0);

    boolean contains(double px, double py) {
        return px >= x && px < x + w && py >= y && py < y + h;
    }

    int right() {
        return x + w;
    }

    int bottom() {
        return y + h;
    }
}
