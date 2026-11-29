package dev.graffiti.canvas;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiCanvasFillTest {
    @Test
    void fillStaysInsideClosedOutlineAndIsOneUndoStep() {
        int border = MapArtPalette.argb(29, MapArtPalette.Tone.NORMAL);
        int fill = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        GraffitiCanvas canvas = new GraffitiCanvas(10, 10, null);
        canvas.beginStroke(false);
        for (int i = 2; i <= 6; i++) {
            canvas.strokeSegment(i + 0.5, 2.5, i + 0.5, 2.5, 0.5f, GraffitiCanvas.BrushShape.ROUND, border);
            canvas.strokeSegment(i + 0.5, 6.5, i + 0.5, 6.5, 0.5f, GraffitiCanvas.BrushShape.ROUND, border);
            canvas.strokeSegment(2.5, i + 0.5, 2.5, i + 0.5, 0.5f, GraffitiCanvas.BrushShape.ROUND, border);
            canvas.strokeSegment(6.5, i + 0.5, 6.5, i + 0.5, 0.5f, GraffitiCanvas.BrushShape.ROUND, border);
        }
        canvas.endStroke();

        assertEquals(9, canvas.floodFill(4, 4, fill), "внутренность квадрата 3×3");
        assertEquals(fill, canvas.getPixel(3, 3));
        assertEquals(0, canvas.getPixel(0, 0), "снаружи контура не залито");
        assertEquals(border, canvas.getPixel(2, 2));

        assertEquals(0, canvas.floodFill(4, 4, fill), "уже залито");
        assertTrue(canvas.undo());
        assertEquals(0, canvas.getPixel(4, 4));
        assertEquals(border, canvas.getPixel(2, 2), "undo откатил только заливку");
    }
}
