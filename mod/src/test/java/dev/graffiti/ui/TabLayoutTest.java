package dev.graffiti.ui;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class TabLayoutTest {
    @Test
    void tabsAlwaysFillExactlyTheAvailableWidth() {
        // Подписи шире панели: ужимаются, но в сумме не вылезают за доступную ширину.
        int[] tight = GraffitiDrawingScreen.fitTabWidths(new int[]{36, 48, 52}, 126);
        assertEquals(126, Arrays.stream(tight).sum());
        assertTrue(tight[1] < 48 && tight[2] < 52);

        // Места хватает: остаток делится между вкладками.
        int[] roomy = GraffitiDrawingScreen.fitTabWidths(new int[]{36, 40}, 100);
        assertEquals(100, Arrays.stream(roomy).sum());
        assertTrue(roomy[0] >= 36 && roomy[1] >= 40);
    }
}
