package dev.graffiti.render;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiAtlasPackerTest {
    @Test
    void packs400MixedSizeLayersIntoSingle1024PageWithoutOverlapsAndWith1PxBorder() {
        GraffitiAtlasPacker packer = new GraffitiAtlasPacker(1024);
        List<GraffitiAtlasPacker.Slot> slots = new ArrayList<>();

        for (int i = 0; i < 400; i++) {
            int w = switch (i % 4) {
                case 0 -> 16;
                case 1 -> 16;
                case 2 -> 4;
                default -> 8;
            };
            int h = switch (i % 4) {
                case 0 -> 16;
                case 1 -> 8;
                case 2 -> 16;
                default -> 12;
            };
            GraffitiAtlasPacker.Slot s = packer.allocate(w, h);
            assertEquals(0, s.pageIndex(), "400 typical layers must fit into a single 1024x1024 atlas page");
            assertEquals(w + 2, s.allocW());
            assertEquals(h + 2, s.allocH());
            assertTrue(s.allocX() >= 0 && s.allocX() + s.allocW() <= 1024);
            assertTrue(s.allocY() >= 0 && s.allocY() + s.allocH() <= 1024);
            assertTrue(s.u0() > 0.0f && s.u0() < s.u1() && s.u1() < 1.0f);
            assertTrue(s.v0() > 0.0f && s.v0() < s.v1() && s.v1() < 1.0f);
            slots.add(s);
        }

        // Verify zero pairwise overlap across all 400 allocated padded slots.
        for (int i = 0; i < slots.size(); i++) {
            GraffitiAtlasPacker.Slot a = slots.get(i);
            for (int j = i + 1; j < slots.size(); j++) {
                GraffitiAtlasPacker.Slot b = slots.get(j);
                boolean overlap = a.pageIndex() == b.pageIndex()
                        && a.allocX() < b.allocX() + b.allocW()
                        && a.allocX() + a.allocW() > b.allocX()
                        && a.allocY() < b.allocY() + b.allocH()
                        && a.allocY() + a.allocH() > b.allocY();
                assertFalse(overlap, "Atlas slots " + i + " and " + j + " overlap!");
            }
        }
    }

    @Test
    void overflowsCleanlyToSecondPageAndExtrudesEdgePixels() {
        GraffitiAtlasPacker small = new GraffitiAtlasPacker(64);
        List<GraffitiAtlasPacker.Slot> allocated = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            allocated.add(small.allocate(16, 16));
        }
        assertTrue(small.pageCount() >= 2);
        assertEquals(0, allocated.get(0).pageIndex());
        assertEquals(2, allocated.get(allocated.size() - 1).pageIndex());

        // Check 1px clamp-to-edge extrusion on a 2x2 tile -> 4x4 padded tile.
        int[] src = {
                0xFF110000, 0xFF220000,
                0xFF330000, 0xFF440000
        };
        int[][] out = new int[4][4];
        GraffitiAtlasPacker.fillPaddedTile(src, 2, 2, (x, y, argb) -> out[y][x] = argb);

        // Corners must replicate nearest corner texel.
        assertEquals(0xFF110000, out[0][0]);
        assertEquals(0xFF220000, out[0][3]);
        assertEquals(0xFF330000, out[3][0]);
        assertEquals(0xFF440000, out[3][3]);
        // Center 2x2 must match original pixels.
        assertEquals(0xFF110000, out[1][1]);
        assertEquals(0xFF220000, out[1][2]);
        assertEquals(0xFF330000, out[2][1]);
        assertEquals(0xFF440000, out[2][2]);
    }
}
