package dev.graffiti.template;

import dev.graffiti.canvas.MapArtPalette;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.NativeImage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Локальная папка шаблонов: config/graffiti/templates/<имя>.png (RGBA, прозрачный фон).
 * Подходят и PNG, положенные руками: прозрачность бинаризуется, цвета приводятся к палитре выживания.
 */
public final class TemplateStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("Graffiti");
    public static final int MAX_NAME_LENGTH = 32;
    /** Больше этого шаблон не грузится: защита от случайно положенной огромной картинки. */
    public static final int MAX_TEMPLATE_SIDE = 512;
    public static final long MAX_TEMPLATE_FILE_BYTES = 8L * 1024L * 1024L;
    private static final String EXT = ".png";

    private final Path dir;

    public TemplateStore(Path dir) {
        this.dir = dir;
    }

    public static TemplateStore createDefault() {
        return new TemplateStore(FabricLoader.getInstance().getConfigDir().resolve("graffiti").resolve("templates"));
    }

    /**
     * Имя файла из ввода игрока: буквы (в т.ч. кириллица), цифры, пробел, '-', '_'; остальное — '_'.
     * Пустая строка — имя недопустимо.
     */
    public static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < MAX_NAME_LENGTH; i++) {
            char c = raw.charAt(i);
            sb.append(Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_' ? c : '_');
        }
        String out = sb.toString().trim();
        // Точки и разделители путей уже заменены; отсекаем имена, которые Windows не создаст.
        if (out.toUpperCase(Locale.ROOT).matches("CON|PRN|AUX|NUL|COM\\d|LPT\\d")) {
            out = "_" + out;
        }
        return out;
    }

    /** Имена шаблонов, новые сверху. */
    public List<String> list() {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> pngs = new ArrayList<>(files
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(EXT))
                    .toList());
            pngs.sort(Comparator.comparingLong(TemplateStore::lastModified).reversed());
            List<String> names = new ArrayList<>(pngs.size());
            for (Path p : pngs) {
                String file = p.getFileName().toString();
                names.add(file.substring(0, file.length() - EXT.length()));
            }
            return names;
        } catch (IOException e) {
            LOGGER.warn("Failed to list templates in {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    public GraffitiTemplate load(String name) throws IOException {
        Path file = resolveExistingFileFor(name);
        long size = Files.size(file);
        if (size > MAX_TEMPLATE_FILE_BYTES) {
            throw new IOException("Template file exceeds " + MAX_TEMPLATE_FILE_BYTES + " bytes: " + name);
        }
        // NativeImage (stb), а не ImageIO: AWT внутри LWJGL-процесса на macOS может зависнуть.
        try (InputStream in = Files.newInputStream(file); NativeImage img = NativeImage.read(in)) {
            int w = img.getWidth();
            int h = img.getHeight();
            if (w > MAX_TEMPLATE_SIDE || h > MAX_TEMPLATE_SIDE) {
                throw new IOException("Template is larger than " + MAX_TEMPLATE_SIDE + " px: " + name);
            }
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int argb = img.getPixel(x, y);
                    px[y * w + x] = (argb >>> 24) >= 128 ? MapArtPalette.nearest(argb).argb() : 0;
                }
            }
            GraffitiTemplate cropped = GraffitiTemplate.cropToContent(name, w, h, px);
            if (cropped == null) {
                throw new IOException("Template is empty: " + name);
            }
            return cropped;
        }
    }

    public void save(GraffitiTemplate template) throws IOException {
        Files.createDirectories(dir);
        Path target = fileFor(template.name());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            try (NativeImage img = new NativeImage(template.width(), template.height(), true)) {
                for (int y = 0; y < template.height(); y++) {
                    for (int x = 0; x < template.width(); x++) {
                        img.setPixel(x, y, template.pixel(x, y));
                    }
                }
                img.writeToFile(tmp);
            }
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public boolean exists(String name) {
        return Files.exists(resolveExistingFileFor(name));
    }

    public boolean delete(String name) {
        try {
            return Files.deleteIfExists(resolveExistingFileFor(name));
        } catch (IOException e) {
            LOGGER.warn("Failed to delete template {}: {}", name, e.getMessage());
            return false;
        }
    }

    private Path resolveExistingFileFor(String name) {
        if (name != null && !name.isBlank()
                && !name.contains("/") && !name.contains("\\")
                && !name.equals(".") && !name.equals("..")) {
            Path normDir = dir.toAbsolutePath().normalize();
            Path direct = normDir.resolve(name + EXT).normalize();
            if (direct.getParent() != null && direct.getParent().equals(normDir) && Files.isRegularFile(direct)) {
                return direct;
            }
        }
        return fileFor(name);
    }

    private Path fileFor(String name) {
        String safe = sanitizeName(name);
        if (safe.isEmpty()) {
            throw new IllegalArgumentException("Empty template name");
        }
        return dir.resolve(safe + EXT);
    }

    private static long lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
