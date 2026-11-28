package dev.graffiti.render;

import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Атлас текстур слоёв граффити: страницы PAGE_SIZE², каждая нарезана на квадратные ячейки одного размера
 * (степень двойки от MIN_CELL до MAX_CELL). Все слои страницы рисуются одним RenderType, то есть одним вызовом.
 * Сам класс только распределяет ячейки; GPU-текстуру страницы создаёт и освобождает рендерер.
 */
final class LayerAtlas {
    static final int PAGE_SIZE = 1024;
    static final int MIN_CELL = 8;
    static final int MAX_CELL = 64;

    static final class Page {
        final int id;
        final int cell;
        final ArrayDeque<Integer> freeCells = new ArrayDeque<>();
        int used;
        // Заполняются рендерером; в тестах остаются null.
        Identifier texId;
        DynamicTexture texture;
        boolean dirty;

        Page(int id, int cell) {
            this.id = id;
            this.cell = cell;
            int perRow = PAGE_SIZE / cell;
            for (int i = 0; i < perRow * perRow; i++) {
                freeCells.add(i);
            }
        }
    }

    record Slot(Page page, int cellIndex, int x, int y) {
    }

    private final List<Page> pages = new ArrayList<>();
    private int nextPageId = 1;

    /** Размер ячейки для слоя w×h, либо -1, если слой больше MAX_CELL. */
    static int cellSizeFor(int width, int height) {
        int max = Math.max(width, height);
        if (max <= 0 || max > MAX_CELL) {
            return -1;
        }
        int cell = MIN_CELL;
        while (cell < max) {
            cell <<= 1;
        }
        return cell;
    }

    /** Выделяет ячейку под слой w×h; null, если слой не помещается в ячейку. */
    Slot allocate(int width, int height) {
        int cell = cellSizeFor(width, height);
        if (cell < 0) {
            return null;
        }
        Page page = null;
        for (Page p : pages) {
            if (p.cell == cell && !p.freeCells.isEmpty()) {
                page = p;
                break;
            }
        }
        if (page == null) {
            page = new Page(nextPageId++, cell);
            pages.add(page);
        }
        int index = page.freeCells.pollFirst();
        page.used++;
        int perRow = PAGE_SIZE / cell;
        return new Slot(page, index, (index % perRow) * cell, (index / perRow) * cell);
    }

    /** Освобождает ячейку; возвращает страницу, если она опустела и удалена из атласа (её текстуру нужно освободить). */
    Page free(Slot slot) {
        Page page = slot.page();
        page.freeCells.addFirst(slot.cellIndex());
        page.used--;
        if (page.used == 0) {
            pages.remove(page);
            return page;
        }
        return null;
    }

    List<Page> pages() {
        return pages;
    }

    /** Забывает все страницы и возвращает их, чтобы рендерер освободил текстуры. */
    List<Page> clear() {
        List<Page> all = new ArrayList<>(pages);
        pages.clear();
        return all;
    }
}
