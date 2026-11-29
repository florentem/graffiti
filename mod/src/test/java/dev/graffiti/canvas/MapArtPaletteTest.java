package dev.graffiti.canvas;

import net.minecraft.world.level.material.MapColor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MapArtPaletteTest {
    @Test
    void exposesExactly61BaseColorsWithOnly3SurvivalTonesExcludingLowest() {
        assertEquals(61, MapArtPalette.baseColorCount());
        assertEquals(3, MapArtPalette.Tone.values().length);
        assertEquals(183, MapArtPalette.survivalColorSlotCount());

        for (int id = 1; id <= 61; id++) {
            MapColor vanilla = MapColor.byId(id);
            MapArtPalette.Entry entry = MapArtPalette.getEntryByMapId(id);
            assertEquals(vanilla.col & 0x00FFFFFF, entry.baseCol());

            int low = MapArtPalette.scaleColor(entry.baseCol(), MapColor.Brightness.LOW.modifier);
            int norm = MapArtPalette.scaleColor(entry.baseCol(), MapColor.Brightness.NORMAL.modifier);
            int high = MapArtPalette.scaleColor(entry.baseCol(), MapColor.Brightness.HIGH.modifier);

            assertEquals(low, entry.argb(MapArtPalette.Tone.LOW));
            assertEquals(norm, entry.argb(MapArtPalette.Tone.NORMAL));
            assertEquals(high, entry.argb(MapArtPalette.Tone.HIGH));

            assertTrue(MapArtPalette.isAllowedArgb(low));
            assertTrue(MapArtPalette.isAllowedArgb(norm));
            assertTrue(MapArtPalette.isAllowedArgb(high));

            // 4-й тон LOWEST (135/255) недоступен в выживании и не должен приниматьтся как легальный цвет
            // (если только случайно не совпал с другим базовым цветом, что проверяем отдельно для GRASS).
        }

        // GRASS LOWEST = 135/255 недоступен в выживании.
        int grassLowest = MapArtPalette.scaleColor(MapColor.GRASS.col, MapColor.Brightness.LOWEST.modifier);
        assertFalse(MapArtPalette.isAllowedArgb(grassLowest),
                "4-й тон LOWEST (135/255) не должен входить в палитру выживания");
        assertFalse(MapArtPalette.isAllowedArgb(0xFF123456));
        assertFalse(MapArtPalette.isAllowedArgb(0x7F7FB238));
    }

    @Test
    void nearestMapsArbitraryBlockTextureColorsToLegalSurvivalMapColor() {
        MapArtPalette.ColorSelection picked = MapArtPalette.nearest(0xFFFE0203);
        assertEquals(4, picked.entry().mapColorId()); // FIRE
        assertEquals(MapArtPalette.Tone.HIGH, picked.tone());
        assertTrue(MapArtPalette.isAllowedArgb(picked.argb()));
    }

    @Test
    void entriesAreSortedLogicallyByNeutralsAndHueBandsWithBrightToDarkOrder() {
        var entries = MapArtPalette.entries();
        assertEquals(61, entries.size());

        // White (Snow, id=8) must be first, Black (id=29) must be last among neutrals.
        assertEquals(8, entries.get(0).mapColorId());
        int prevGroup = 0;
        double prevLum = Double.POSITIVE_INFINITY;
        java.util.Set<Integer> seenIds = new java.util.HashSet<>();

        for (int i = 0; i < entries.size(); i++) {
            MapArtPalette.Entry e = entries.get(i);
            assertEquals(i, e.index());
            assertTrue(seenIds.add(e.mapColorId()));
            assertSame(e, MapArtPalette.getEntryByMapId(e.mapColorId()));

            int group = MapArtPalette.paletteGroup(e.baseCol());
            double lum = MapArtPalette.relativeLuminance(e.baseCol());
            assertTrue(group >= prevGroup, "Palette group must be monotonic non-decreasing");
            if (group == prevGroup) {
                assertTrue(lum <= prevLum + 1e-9, "Colors within the same band must be sorted light-to-dark");
            }
            prevGroup = group;
            prevLum = lum;
        }
        assertEquals(61, seenIds.size());
    }
}
