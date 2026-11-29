package dev.graffiti.render;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java 2D shelf bin-packer for Graffiti dynamic texture atlases.
 * Every allocated tile reserves a 1-texel extruded border around its content
 * so NEAREST-filtered atlas quads never bleed across neighboring layers.
 */
public final class GraffitiAtlasPacker {
    public static final int DEFAULT_ATLAS_SIZE = 1024;
    public static final int BORDER_PX = 1;
    public static final float UV_INSET_PX = 0.002f;

    @FunctionalInterface
    public interface PixelSink {
        void setPixel(int x, int y, int argb);
    }

    public record Slot(
            int pageIndex,
            int allocX,
            int allocY,
            int allocW,
            int allocH,
            int contentW,
            int contentH,
            float u0,
            float v0,
            float u1,
            float v1) {
        public int contentX() {
            return allocX + BORDER_PX;
        }

        public int contentY() {
            return allocY + BORDER_PX;
        }
    }

    private static final class Shelf {
        final int y;
        final int height;
        int nextX;

        Shelf(int y, int height, int initialNextX) {
            this.y = y;
            this.height = height;
            this.nextX = initialNextX;
        }
    }

    private static final class Page {
        final int index;
        final List<Shelf> shelves = new ArrayList<>();
        int nextY = 0;

        Page(int index) {
            this.index = index;
        }
    }

    private final int atlasSize;
    private final List<Page> pages = new ArrayList<>();

    public GraffitiAtlasPacker() {
        this(DEFAULT_ATLAS_SIZE);
    }

    public GraffitiAtlasPacker(int atlasSize) {
        if (atlasSize < 32) {
            throw new IllegalArgumentException("atlasSize must be >= 32, got " + atlasSize);
        }
        this.atlasSize = atlasSize;
    }

    public int atlasSize() {
        return atlasSize;
    }

    public int pageCount() {
        return pages.size();
    }

    public void reset() {
        pages.clear();
    }

    public Slot allocate(int contentW, int contentH) {
        if (contentW <= 0 || contentH <= 0) {
            throw new IllegalArgumentException("Invalid tile size: " + contentW + "x" + contentH);
        }
        int allocW = contentW + BORDER_PX * 2;
        int allocH = contentH + BORDER_PX * 2;
        if (allocW > atlasSize || allocH > atlasSize) {
            throw new IllegalArgumentException(
                    "Tile " + contentW + "x" + contentH + " exceeds atlasSize " + atlasSize);
        }

        for (Page page : pages) {
            Slot tight = tryFitExistingShelf(page, allocW, allocH, contentW, contentH, true);
            if (tight != null) {
                return tight;
            }
        }
        for (Page page : pages) {
            if (page.nextY + allocH <= atlasSize) {
                Shelf shelf = new Shelf(page.nextY, allocH, allocW);
                page.shelves.add(shelf);
                page.nextY += allocH;
                return buildSlot(page.index, 0, shelf.y, allocW, allocH, contentW, contentH);
            }
        }
        for (Page page : pages) {
            Slot loose = tryFitExistingShelf(page, allocW, allocH, contentW, contentH, false);
            if (loose != null) {
                return loose;
            }
        }

        Page newPage = new Page(pages.size());
        pages.add(newPage);
        Shelf shelf = new Shelf(0, allocH, allocW);
        newPage.shelves.add(shelf);
        newPage.nextY = allocH;
        return buildSlot(newPage.index, 0, 0, allocW, allocH, contentW, contentH);
    }

    private Slot tryFitExistingShelf(
            Page page,
            int allocW,
            int allocH,
            int contentW,
            int contentH,
            boolean tightFitOnly) {
        Shelf best = null;
        int bestSlack = Integer.MAX_VALUE;
        for (Shelf shelf : page.shelves) {
            if (allocH <= shelf.height && shelf.nextX + allocW <= atlasSize) {
                int slack = shelf.height - allocH;
                if (tightFitOnly && slack > 8) {
                    continue;
                }
                if (slack < bestSlack) {
                    bestSlack = slack;
                    best = shelf;
                    if (slack == 0) {
                        break;
                    }
                }
            }
        }
        if (best == null) {
            return null;
        }
        int x = best.nextX;
        best.nextX += allocW;
        return buildSlot(page.index, x, best.y, allocW, allocH, contentW, contentH);
    }

    private Slot buildSlot(
            int pageIndex,
            int allocX,
            int allocY,
            int allocW,
            int allocH,
            int contentW,
            int contentH) {
        float inv = 1.0f / atlasSize;
        float cx = allocX + BORDER_PX;
        float cy = allocY + BORDER_PX;
        float u0 = (cx + UV_INSET_PX) * inv;
        float v0 = (cy + UV_INSET_PX) * inv;
        float u1 = (cx + contentW - UV_INSET_PX) * inv;
        float v1 = (cy + contentH - UV_INSET_PX) * inv;
        return new Slot(pageIndex, allocX, allocY, allocW, allocH, contentW, contentH, u0, v0, u1, v1);
    }

    /**
     * Copies content pixels with a 1-pixel clamp-to-edge extruded border into a (w+2)x(h+2) tile sink.
     */
    public static void fillPaddedTile(int[] pixelsArgb, int w, int h, PixelSink sink) {
        if (pixelsArgb == null || w <= 0 || h <= 0 || pixelsArgb.length < w * h) {
            throw new IllegalArgumentException("Invalid pixel buffer for " + w + "x" + h);
        }
        for (int dy = -BORDER_PX; dy < h + BORDER_PX; dy++) {
            int srcY = Math.max(0, Math.min(h - 1, dy));
            int rowOff = srcY * w;
            int dstY = dy + BORDER_PX;
            for (int dx = -BORDER_PX; dx < w + BORDER_PX; dx++) {
                int srcX = Math.max(0, Math.min(w - 1, dx));
                sink.setPixel(dx + BORDER_PX, dstY, pixelsArgb[rowOff + srcX]);
            }
        }
    }
}
