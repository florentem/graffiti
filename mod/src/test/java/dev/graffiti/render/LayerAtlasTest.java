package dev.graffiti.render;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LayerAtlasTest {
    @Test
    void cellSizeRoundsUpToPowerOfTwoAndRejectsOversized() {
        assertEquals(8, LayerAtlas.cellSizeFor(1, 1));
        assertEquals(16, LayerAtlas.cellSizeFor(16, 8));
        assertEquals(32, LayerAtlas.cellSizeFor(17, 4));
        assertEquals(64, LayerAtlas.cellSizeFor(64, 64));
        assertEquals(-1, LayerAtlas.cellSizeFor(65, 1));
        assertEquals(-1, LayerAtlas.cellSizeFor(0, 0));
    }

    @Test
    void fillsPageWithoutOverlapThenOpensNewPage() {
        LayerAtlas atlas = new LayerAtlas();
        int perPage = (LayerAtlas.PAGE_SIZE / 64) * (LayerAtlas.PAGE_SIZE / 64);
        Set<Long> origins = new HashSet<>();
        LayerAtlas.Slot first = null;
        for (int i = 0; i < perPage; i++) {
            LayerAtlas.Slot s = atlas.allocate(64, 48);
            if (first == null) {
                first = s;
            }
            assertSame(first.page(), s.page());
            assertTrue(s.x() + 64 <= LayerAtlas.PAGE_SIZE && s.y() + 64 <= LayerAtlas.PAGE_SIZE);
            assertTrue(origins.add(((long) s.x() << 32) | s.y()), "cells must not overlap");
        }
        LayerAtlas.Slot overflow = atlas.allocate(64, 64);
        assertNotSame(first.page(), overflow.page());
        assertEquals(2, atlas.pages().size());
    }

    @Test
    void freeReusesCellAndDropsEmptyPage() {
        LayerAtlas atlas = new LayerAtlas();
        LayerAtlas.Slot a = atlas.allocate(16, 16);
        LayerAtlas.Slot b = atlas.allocate(16, 16);
        assertNull(atlas.free(a));
        LayerAtlas.Slot c = atlas.allocate(10, 16);
        assertEquals(a.x(), c.x());
        assertEquals(a.y(), c.y());
        atlas.free(b);
        assertSame(c.page(), atlas.free(c));
        assertTrue(atlas.pages().isEmpty());
    }

    @Test
    void differentSizesUseSeparatePages() {
        LayerAtlas atlas = new LayerAtlas();
        assertNotSame(atlas.allocate(16, 16).page(), atlas.allocate(64, 64).page());
        assertNull(atlas.allocate(128, 16));
    }
}
