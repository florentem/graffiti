package dev.graffiti.canvas;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiCanvasTest {
    @Test
    void computesAspectPreservingDimensions() {
        GraffitiCanvas.Dimensions sq = GraffitiCanvas.computeDimensions(300, 300, 384);
        assertEquals(384, sq.width());
        assertEquals(384, sq.height());

        GraffitiCanvas.Dimensions wide = GraffitiCanvas.computeDimensions(800, 400, 384);
        assertEquals(384, wide.width());
        assertEquals(192, wide.height());

        GraffitiCanvas.Dimensions tall = GraffitiCanvas.computeDimensions(200, 600, 384);
        assertEquals(128, tall.width());
        assertEquals(384, tall.height());
    }

    @Test
    void masksRoundAndSquareBrushesToVisibleModelPixelsAndMapArtColorsOnly() {
        AtomicInteger samplerCalls = new AtomicInteger();
        int fireHigh = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);   // 255, 0, 0
        int lapisNorm = MapArtPalette.argb(32, MapArtPalette.Tone.NORMAL);

        GraffitiCanvas canvas = new GraffitiCanvas(64, 64, (x, y) -> {
            samplerCalls.incrementAndGet();
            boolean lowerSlab = y >= 34 && x >= 8 && x < 56;
            boolean upperBeam = y >= 10 && y < 28 && x >= 28 && x < 36;
            return lowerSlab || upperBeam;
        });

        canvas.beginStroke(false);
        canvas.strokeSegment(4, 20, 60, 20, 4.0f, GraffitiCanvas.BrushShape.ROUND, fireHigh);
        canvas.endStroke();

        assertEquals(0, canvas.getPixel(12, 20));
        assertEquals(0, canvas.getPixel(48, 20));
        assertEquals(fireHigh, canvas.getPixel(32, 20));

        // Квадратная кисть рисует точный квадрат строго цветом палитры.
        canvas.beginStroke(false);
        canvas.strokeSegment(20.5, 44.5, 20.5, 44.5, 3.0f, GraffitiCanvas.BrushShape.SQUARE, lapisNorm);
        canvas.endStroke();
        assertEquals(lapisNorm, canvas.getPixel(18, 42));
        assertEquals(lapisNorm, canvas.getPixel(23, 47));
        assertEquals(0, canvas.getPixel(24, 48));

        // Произвольный RGB-цвет вне выживательской палитры мапартов отклоняется.
        assertThrows(IllegalArgumentException.class, () -> {
            canvas.beginStroke(false);
            canvas.strokeSegment(20.5, 44.5, 20.5, 44.5, 2.0f, GraffitiCanvas.BrushShape.ROUND, 0xFF123456);
        });
        canvas.cancelActiveStroke();

        assertTrue(canvas.isPaintable(32, 20));
        assertFalse(canvas.isPaintable(12, 20));
        assertTrue(samplerCalls.get() <= 64 * 64);
    }

    @Test
    void supportsEraserUndoRedoAndDraftExport() {
        GraffitiCanvas canvas = new GraffitiCanvas(64, 64, (x, y) -> true);
        int grassNorm = MapArtPalette.argb(1, MapArtPalette.Tone.NORMAL);
        int goldHigh = MapArtPalette.argb(30, MapArtPalette.Tone.HIGH);

        canvas.beginStroke(false);
        canvas.strokeSegment(10, 32, 40, 32, 4.0f, GraffitiCanvas.BrushShape.ROUND, grassNorm);
        canvas.endStroke();
        assertEquals(grassNorm, canvas.getPixel(25, 32));

        canvas.beginStroke(false);
        canvas.strokeSegment(20, 32, 30, 32, 3.0f, GraffitiCanvas.BrushShape.SQUARE, goldHigh);
        canvas.endStroke();
        assertEquals(goldHigh, canvas.getPixel(25, 32));

        assertTrue(canvas.undo());
        assertEquals(grassNorm, canvas.getPixel(25, 32));
        assertTrue(canvas.redo());
        assertEquals(goldHigh, canvas.getPixel(25, 32));

        canvas.beginStroke(true);
        canvas.strokeSegment(25.5, 32.5, 25.5, 32.5, 2.0f, GraffitiCanvas.BrushShape.SQUARE, grassNorm);
        canvas.endStroke();
        assertEquals(0, canvas.getPixel(25, 32));
        assertTrue(canvas.undo());
        assertEquals(goldHigh, canvas.getPixel(25, 32));
        assertTrue(canvas.countPaintedPixels() > 50);

        canvas.clear();
        assertFalse(canvas.hasPaintedPixels());
        assertTrue(canvas.undo());
        assertTrue(canvas.hasPaintedPixels());
    }
}
