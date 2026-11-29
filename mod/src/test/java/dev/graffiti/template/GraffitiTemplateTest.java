package dev.graffiti.template;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiTemplateTest {
    private static final int C = 0xFF7F3FB2;

    @Test
    void cropRemovesEmptyBordersAndKeepsInnerTransparency() {
        int w = 6;
        int h = 5;
        int[] px = new int[w * h];
        px[1 * w + 2] = C;
        px[3 * w + 4] = C;
        GraffitiTemplate t = GraffitiTemplate.cropToContent("t", w, h, px);
        assertNotNull(t);
        assertEquals(3, t.width());
        assertEquals(3, t.height());
        assertEquals(C, t.pixel(0, 0));
        assertEquals(C, t.pixel(2, 2));
        assertEquals(0, t.pixel(1, 1), "прозрачность внутри рисунка сохраняется");
    }

    @Test
    void emptyCanvasGivesNoTemplate() {
        assertNull(GraffitiTemplate.cropToContent("t", 4, 4, new int[16]));
    }

    @Test
    void namesAreSafeFileNames() {
        assertEquals("Мой тег-1", TemplateStore.sanitizeName("  Мой тег-1 "));
        assertEquals("____etc_passwd", TemplateStore.sanitizeName("/../etc/passwd"));
        assertEquals("", TemplateStore.sanitizeName("   "));
        assertEquals("_con", TemplateStore.sanitizeName("con"));
        assertEquals(TemplateStore.MAX_NAME_LENGTH, TemplateStore.sanitizeName("a".repeat(100)).length());
    }
}
