package dev.graffiti.canvas;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ColorUtilsTest {
    @Test
    void formatsAndComparesColorsCleanly() {
        int red = ColorUtils.rgb(255, 0, 0);
        assertEquals(0xFFFF0000, red);
        assertEquals("#FF0000", ColorUtils.toHexRgb(red));

        assertTrue(ColorUtils.colorsSimilar(0xFF808080, 0xFF847E82, 5));
        assertFalse(ColorUtils.colorsSimilar(0xFF808080, 0xFFA08080, 5));
    }
}
