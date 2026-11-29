package dev.graffiti.canvas;

import dev.graffiti.i18n.GraffitiText;
import net.minecraft.world.level.material.MapColor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Официальная палитра цветов мапартов Minecraft в режиме выживания:
 * 61 базовый цвет MapColor (ID 1..61) и строго по 3 доступных в выживании тона яркости на оттенок:
 * HIGH (255/255), NORMAL (220/255), LOW (180/255).
 * Четвёртый тон LOWEST (135/255) в выживании недоступен и полностью исключён.
 */
public final class MapArtPalette {
    /** Ровно 3 доступных в выживании тона каждого оттенка карты. */
    public enum Tone {
        HIGH("graffiti.tone.high", "graffiti.tone.high.short", MapColor.Brightness.HIGH),
        NORMAL("graffiti.tone.normal", "graffiti.tone.normal.short", MapColor.Brightness.NORMAL),
        LOW("graffiti.tone.low", "graffiti.tone.low.short", MapColor.Brightness.LOW);

        private final String translationKey;
        private final String shortTranslationKey;
        private final MapColor.Brightness brightness;

        Tone(String translationKey, String shortTranslationKey, MapColor.Brightness brightness) {
            this.translationKey = translationKey;
            this.shortTranslationKey = shortTranslationKey;
            this.brightness = brightness;
        }

        public String label() {
            return GraffitiText.tr(translationKey);
        }

        public String shortLabel() {
            return GraffitiText.tr(shortTranslationKey);
        }

        public MapColor.Brightness brightness() {
            return brightness;
        }

        public int modifier() {
            return brightness.modifier;
        }

        public Tone lighter() {
            return switch (this) {
                case LOW -> NORMAL;
                case NORMAL, HIGH -> HIGH;
            };
        }

        public Tone darker() {
            return switch (this) {
                case HIGH -> NORMAL;
                case NORMAL, LOW -> LOW;
            };
        }
    }

    public record Entry(
            int index,
            int mapColorId,
            String name,
            int baseCol,
            int lowArgb,
            int normalArgb,
            int highArgb) {
        public int argb(Tone tone) {
            return switch (tone) {
                case LOW -> lowArgb;
                case NORMAL -> normalArgb;
                case HIGH -> highArgb;
            };
        }
    }

    public record ColorSelection(Entry entry, Tone tone) {
        public int argb() {
            return entry.argb(tone);
        }
    }

    private static final String[] MATERIAL_NAMES = {
            "Grass",
            "Sand",
            "Wool / Cobweb",
            "Fire / Redstone",
            "Ice",
            "Iron",
            "Foliage",
            "Snow / White",
            "Clay",
            "Dirt / Granite",
            "Stone",
            "Water",
            "Oak Wood",
            "Quartz",
            "Orange",
            "Magenta",
            "Light Blue",
            "Yellow",
            "Lime",
            "Pink",
            "Gray",
            "Light Gray",
            "Cyan",
            "Purple",
            "Blue",
            "Brown",
            "Green",
            "Red",
            "Black",
            "Gold",
            "Diamond / Prismarine",
            "Lapis",
            "Emerald",
            "Podzol / Spruce",
            "Nether",
            "White Terracotta",
            "Orange Terracotta",
            "Magenta Terracotta",
            "Light Blue Terracotta",
            "Yellow Terracotta",
            "Lime Terracotta",
            "Pink Terracotta",
            "Gray Terracotta",
            "Light Gray Terracotta",
            "Cyan Terracotta",
            "Purple Terracotta",
            "Blue Terracotta",
            "Brown Terracotta",
            "Green Terracotta",
            "Red Terracotta",
            "Black Terracotta",
            "Crimson Nylium",
            "Crimson Stem",
            "Crimson Hyphae",
            "Warped Nylium",
            "Warped Stem",
            "Warped Hyphae",
            "Warped Wart Block",
            "Deepslate",
            "Raw Iron",
            "Glow Lichen"
    };

    private static final List<Entry> ENTRIES;
    private static final Entry[] BY_MAP_ID;
    private static final Map<Integer, ColorSelection> BY_ARGB;

    static {
        List<Entry> unsorted = new ArrayList<>(61);
        for (int id = 1; id <= 61; id++) {
            MapColor mc = MapColor.byId(id);
            int base = mc.col & 0x00FFFFFF;
            int low = scaleColor(base, Tone.LOW.modifier());
            int norm = scaleColor(base, Tone.NORMAL.modifier());
            int high = scaleColor(base, Tone.HIGH.modifier());
            unsorted.add(new Entry(id - 1, id, MATERIAL_NAMES[id - 1], base, low, norm, high));
        }

        unsorted.sort(paletteSortComparator());

        Entry[] byMapId = new Entry[61];
        Entry[] ordered = new Entry[61];
        Map<Integer, ColorSelection> byArgb = new HashMap<>(61 * 4);
        for (int i = 0; i < unsorted.size(); i++) {
            Entry raw = unsorted.get(i);
            Entry e = new Entry(i, raw.mapColorId(), raw.name(), raw.baseCol(), raw.lowArgb(), raw.normalArgb(), raw.highArgb());
            ordered[i] = e;
            byMapId[e.mapColorId() - 1] = e;
            byArgb.putIfAbsent(e.normalArgb(), new ColorSelection(e, Tone.NORMAL));
            byArgb.putIfAbsent(e.highArgb(), new ColorSelection(e, Tone.HIGH));
            byArgb.putIfAbsent(e.lowArgb(), new ColorSelection(e, Tone.LOW));
        }
        ENTRIES = List.of(ordered);
        BY_MAP_ID = byMapId;
        BY_ARGB = Collections.unmodifiableMap(byArgb);
    }

    private static Comparator<Entry> paletteSortComparator() {
        return Comparator
                .comparingInt((Entry e) -> paletteGroup(e.baseCol()))
                .thenComparingDouble((Entry e) -> -relativeLuminance(e.baseCol()))
                .thenComparingDouble((Entry e) -> -hsvSaturation(e.baseCol()))
                .thenComparingInt(Entry::mapColorId);
    }

    /**
     * Groups colors for logical 9-column UI display:
     * 0 = neutral grays (light to dark), 1..8 = rainbow hue bands (red -> orange/brown -> yellow -> green -> cyan -> blue -> purple -> pink).
     */
    static int paletteGroup(int baseRgb) {
        double r = ((baseRgb >> 16) & 0xFF) / 255.0;
        double g = ((baseRgb >> 8) & 0xFF) / 255.0;
        double b = (baseRgb & 0xFF) / 255.0;
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        double delta = max - min;
        double sat = max <= 0.0 ? 0.0 : (delta / max);
        if (sat <= 0.115 || delta < 1e-6) {
            return 0;
        }
        double hue6;
        if (max == r) {
            hue6 = ((g - b) / delta) % 6.0;
        } else if (max == g) {
            hue6 = ((b - r) / delta) + 2.0;
        } else {
            hue6 = ((r - g) / delta) + 4.0;
        }
        double deg = hue6 * 60.0;
        if (deg < 0.0) {
            deg += 360.0;
        }
        if (deg >= 350.0 || deg < 12.0) {
            return 1;
        }
        if (deg < 36.0) {
            return 2;
        }
        if (deg < 65.0) {
            return 3;
        }
        if (deg < 150.0) {
            return 4;
        }
        if (deg < 205.0) {
            return 5;
        }
        if (deg < 255.0) {
            return 6;
        }
        if (deg < 320.0) {
            return 7;
        }
        return 8;
    }

    static double relativeLuminance(int baseRgb) {
        double r = ((baseRgb >> 16) & 0xFF) / 255.0;
        double g = ((baseRgb >> 8) & 0xFF) / 255.0;
        double b = (baseRgb & 0xFF) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double hsvSaturation(int baseRgb) {
        double r = ((baseRgb >> 16) & 0xFF) / 255.0;
        double g = ((baseRgb >> 8) & 0xFF) / 255.0;
        double b = (baseRgb & 0xFF) / 255.0;
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        return max <= 0.0 ? 0.0 : ((max - min) / max);
    }

    private MapArtPalette() {
    }

    public static List<Entry> entries() {
        return ENTRIES;
    }

    public static int baseColorCount() {
        return ENTRIES.size();
    }

    public static int survivalColorSlotCount() {
        return ENTRIES.size() * Tone.values().length;
    }

    public static Entry getEntryByMapId(int mapColorId) {
        if (mapColorId < 1 || mapColorId > BY_MAP_ID.length) {
            throw new IllegalArgumentException("Invalid mapColorId: " + mapColorId);
        }
        return BY_MAP_ID[mapColorId - 1];
    }

    public static int argb(int mapColorId, Tone tone) {
        return getEntryByMapId(mapColorId).argb(tone);
    }

    public static boolean isAllowedArgb(int argb) {
        return (argb >>> 24) == 255 && BY_ARGB.containsKey(argb);
    }

    public static Optional<ColorSelection> findByArgb(int argb) {
        return Optional.ofNullable(BY_ARGB.get(0xFF000000 | (argb & 0x00FFFFFF)));
    }

    /**
     * Подбирает ближайший допустимый цвет из выживательской мапарт-палитры (61 × 3)
     * — используется пипеткой при чтении цвета с 3D-текстуры блока мира.
     */
    public static ColorSelection nearest(int argb) {
        Optional<ColorSelection> exact = findByArgb(argb);
        if (exact.isPresent()) {
            return exact.get();
        }
        int tr = (argb >> 16) & 0xFF;
        int tg = (argb >> 8) & 0xFF;
        int tb = argb & 0xFF;

        ColorSelection best = null;
        long bestDistSq = Long.MAX_VALUE;
        for (Entry e : ENTRIES) {
            for (Tone tone : Tone.values()) {
                int candidate = e.argb(tone);
                long dr = ((candidate >> 16) & 0xFF) - tr;
                long dg = ((candidate >> 8) & 0xFF) - tg;
                long db = (candidate & 0xFF) - tb;
                long distSq = dr * dr + dg * dg + db * db;
                if (distSq < bestDistSq) {
                    bestDistSq = distSq;
                    best = new ColorSelection(e, tone);
                }
            }
        }
        return best;
    }

    /**
     * Точное целочисленное масштабирование RGB как в ванильном ARGB.scaleRGB / MapColor.calculateARGBColor.
     */
    public static int scaleColor(int baseRgb, int modifier) {
        int r = Math.clamp((((baseRgb >> 16) & 0xFF) * (long) modifier) / 255L, 0, 255);
        int g = Math.clamp((((baseRgb >> 8) & 0xFF) * (long) modifier) / 255L, 0, 255);
        int b = Math.clamp(((baseRgb & 0xFF) * (long) modifier) / 255L, 0, 255);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
