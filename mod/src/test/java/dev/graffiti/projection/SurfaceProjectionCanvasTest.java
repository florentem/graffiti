package dev.graffiti.projection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SurfaceProjectionCanvasTest {
    @Test
    void allocatesStrictlyIncreasingRevisionsAndHandlesEmptyPreviewResetSafely() {
        long r1 = SurfaceProjectionCanvas.allocateRevision();
        long r2 = SurfaceProjectionCanvas.allocateRevision();
        long r3 = SurfaceProjectionCanvas.allocateRevision();
        assertTrue(r2 > r1);
        assertTrue(r3 > r2);

        SurfaceProjectionCanvas canvas = new SurfaceProjectionCanvas(16, 32.0);
        canvas.beginStroke(false);
        canvas.resetActiveStrokePreview();
        canvas.endStroke();
        assertFalse(canvas.hasPaintedPixels());
        assertFalse(canvas.canUndo());
    }
}
