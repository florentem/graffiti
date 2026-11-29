package dev.graffiti.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.i18n.GraffitiText;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Конфигурация клиентского мода Graffiti (сохраняется в config/graffiti-client.json).
 */
public final class GraffitiConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("GraffitiConfig");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String CONFIG_FILE_NAME = "graffiti-client.json";
    public static final int SAVED_COLOR_SLOTS = 9;

    public static final String DEFAULT_SERVER_URL = "wss://grfft.mooo.com:8443/ws";

    /** WebSocket-URL Go-сервера Graffiti. */
    private String serverUrl = DEFAULT_SERVER_URL;

    /** Автоматически подключаться к Go-серверу при входе на сетевой сервер. */
    private boolean autoConnect = true;

    /** Объявлять каналы xaerominimap:main и xaeroworldmap:main при отсутствии Xaero. */
    private boolean announceXaeroChannels = true;

    /** Клавиша активации режима выделения и заморозки камеры. */
    private String selectionKey = "key.keyboard.g";

    /** Фиксировать выделяемое окошко в пропорции 1:1 (квадрат) по умолчанию. */
    private boolean selectionSquareByDefault = false;

    /** Минимальный размер экранного окошка в GUI-пикселях. */
    private int minWindowSizePx = 32;

    /** Максимальная дальность рейкаста по моделям блоков, в блоках. */
    private int maxRaycastDistance = 32;

    /** Базовое разрешение сетки текселей блока (для этапа 5). */
    private int texelResolution = 16;

    /** Максимальный размер логического холста рисования по большей стороне, в пикселях. */
    private int maxCanvasSize = 384;

    /** Радиус подписки на обновления граффити в чанках. */
    private int subscribeRadiusChunks = 12;

    /** Максимум отпечатков чанков в одном сообщении (не выше серверного лимита). */
    private int maxFingerprintsPerMessage = 64;

    /** Задержка накопления перед первой отправкой WorldContext после смены уровня, мс. */
    private int contextDebounceMs = 200;

    /** Минимальный интервал между повторными отправками WorldContext на уровне клиента, мс. */
    private int contextRateLimitMs = 500;

    /** Порог бинаризации альфы [0..255] при экспорте рисунков (для этапов 4-5). */
    private int alphaThreshold = 128;

    /** Таймаут WebSocket-подключения, мс. */
    private int connectTimeoutMs = 5000;

    /** Интервал keep-alive Ping, мс. */
    private int pingIntervalMs = 30000;

    /** Нормализованная позиция панели инструментов по X ([0..1], -1 = авто). */
    private double panelPosX = -1.0;

    /** Нормализованная позиция панели инструментов по Y ([0..1], -1 = авто). */
    private double panelPosY = -1.0;

    /** Избранные цвета под палитрой: ARGB из мапарт-палитры (вместе с тоном), 0 — пустой слот. */
    private int[] savedColors = new int[SAVED_COLOR_SLOTS];

    private transient Path sourcePath;

    /**
     * Загружает конфигурацию из директории config Fabric или создаёт файл по умолчанию.
     */
    public static GraffitiConfig loadOrCreate() {
        return loadOrCreate(defaultPath());
    }

    /**
     * Загружает конфигурацию по указанному пути или записывает значения по умолчанию.
     */
    public static GraffitiConfig loadOrCreate(Path path) {
        GraffitiConfig cfg = new GraffitiConfig();
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                GraffitiConfig parsed = GSON.fromJson(reader, GraffitiConfig.class);
                if (parsed != null) {
                    cfg = parsed;
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to read {}, using defaults: {}", path, e.getMessage());
            }
        }
        cfg.sourcePath = path;
        cfg.normalize();
        cfg.save(path);
        return cfg;
    }

    public static Path defaultPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(CONFIG_FILE_NAME);
    }

    /**
     * Перезагружает настройки с диска в текущий экземпляр конфигурации.
     */
    public synchronized void reloadFromDisk() {
        reloadFromDisk(defaultPath());
    }

    /**
     * Перезагружает настройки по указанному пути в текущий экземпляр конфигурации.
     */
    public synchronized void reloadFromDisk(Path path) {
        GraffitiConfig loaded = loadOrCreate(path);
        this.serverUrl = loaded.serverUrl;
        this.autoConnect = loaded.autoConnect;
        this.announceXaeroChannels = loaded.announceXaeroChannels;
        this.selectionKey = loaded.selectionKey;
        this.selectionSquareByDefault = loaded.selectionSquareByDefault;
        this.minWindowSizePx = loaded.minWindowSizePx;
        this.maxRaycastDistance = loaded.maxRaycastDistance;
        this.texelResolution = loaded.texelResolution;
        this.maxCanvasSize = loaded.maxCanvasSize;
        this.subscribeRadiusChunks = loaded.subscribeRadiusChunks;
        this.maxFingerprintsPerMessage = loaded.maxFingerprintsPerMessage;
        this.contextDebounceMs = loaded.contextDebounceMs;
        this.contextRateLimitMs = loaded.contextRateLimitMs;
        this.alphaThreshold = loaded.alphaThreshold;
        this.connectTimeoutMs = loaded.connectTimeoutMs;
        this.pingIntervalMs = loaded.pingIntervalMs;
        this.panelPosX = loaded.panelPosX;
        this.panelPosY = loaded.panelPosY;
        this.savedColors = loaded.savedColors;
        this.sourcePath = path;
    }

    /**
     * Приводит поля конфигурации к корректным диапазонам.
     */
    public void normalize() {
        if (serverUrl == null || serverUrl.isBlank()) {
            serverUrl = DEFAULT_SERVER_URL;
        } else {
            serverUrl = serverUrl.trim();
        }
        if (selectionKey == null || selectionKey.isBlank()) {
            selectionKey = "key.keyboard.g";
        }
        minWindowSizePx = clamp(minWindowSizePx, 16, 256);
        maxRaycastDistance = clamp(maxRaycastDistance, 4, 64);
        texelResolution = clamp(texelResolution, 8, 64);
        maxCanvasSize = clamp(maxCanvasSize, 128, 768);
        subscribeRadiusChunks = clamp(subscribeRadiusChunks, 2, 32);
        maxFingerprintsPerMessage = clamp(maxFingerprintsPerMessage, 1, 64);
        contextDebounceMs = clamp(contextDebounceMs, 0, 2000);
        contextRateLimitMs = clamp(contextRateLimitMs, 100, 5000);
        alphaThreshold = clamp(alphaThreshold, 1, 255);
        connectTimeoutMs = clamp(connectTimeoutMs, 1000, 30000);
        pingIntervalMs = clamp(pingIntervalMs, 5000, 120000);
        panelPosX = normalizeRatio(panelPosX);
        panelPosY = normalizeRatio(panelPosY);
        if (panelPosX < 0.0 || panelPosY < 0.0) {
            panelPosX = -1.0;
            panelPosY = -1.0;
        }
        int[] slots = new int[SAVED_COLOR_SLOTS];
        if (savedColors != null) {
            for (int i = 0; i < Math.min(slots.length, savedColors.length); i++) {
                // Руками отредактированный конфиг не должен протащить цвет вне палитры выживания.
                slots[i] = MapArtPalette.isAllowedArgb(savedColors[i]) ? savedColors[i] : 0;
            }
        }
        savedColors = slots;
    }

    /**
     * Атомарно сохраняет текущую конфигурацию на диск.
     */
    public void save(Path path) {
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to save config {}: {}", path, e.getMessage());
        }
    }

    public URI parsedServerUri() {
        URI uri = URI.create(serverUrl);
        String scheme = uri.getScheme();
        if (!"ws".equalsIgnoreCase(scheme) && !"wss".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException(GraffitiText.tr("graffiti.config.invalid_scheme"));
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(GraffitiText.tr("graffiti.config.missing_host"));
        }
        return uri;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double normalizeRatio(double value) {
        if (!Double.isFinite(value) || value < 0.0) {
            return -1.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    private void saveToSource() {
        save(sourcePath != null ? sourcePath : defaultPath());
    }

    public boolean hasCustomPanelPosition() {
        return panelPosX >= 0.0 && panelPosY >= 0.0;
    }

    public double getPanelPosX() {
        return panelPosX;
    }

    public double getPanelPosY() {
        return panelPosY;
    }

    public synchronized void updatePanelPosition(double xRatio, double yRatio) {
        double nx = normalizeRatio(xRatio);
        double ny = normalizeRatio(yRatio);
        if (nx < 0.0 || ny < 0.0) {
            this.panelPosX = -1.0;
            this.panelPosY = -1.0;
        } else {
            this.panelPosX = nx;
            this.panelPosY = ny;
        }
        saveToSource();
    }

    public synchronized void clearPanelPosition() {
        if (this.panelPosX < 0.0 && this.panelPosY < 0.0) {
            return;
        }
        this.panelPosX = -1.0;
        this.panelPosY = -1.0;
        saveToSource();
    }

    /** Цвет слота избранного (ARGB) или 0, если слот пуст. */
    public synchronized int getSavedColor(int slot) {
        return slot >= 0 && slot < savedColors.length ? savedColors[slot] : 0;
    }

    /** Записывает (или очищает при argb = 0) слот избранного и сохраняет конфиг. */
    public synchronized void setSavedColor(int slot, int argb) {
        if (slot < 0 || slot >= savedColors.length) {
            return;
        }
        int value = MapArtPalette.isAllowedArgb(argb) ? argb : 0;
        if (savedColors[slot] == value) {
            return;
        }
        savedColors[slot] = value;
        saveToSource();
    }

    public String getServerUrl() {
        return serverUrl;
    }

    public boolean isAutoConnect() {
        return autoConnect;
    }

    public boolean isAnnounceXaeroChannels() {
        return announceXaeroChannels;
    }

    public String getSelectionKey() {
        return selectionKey;
    }

    public boolean isSelectionSquareByDefault() {
        return selectionSquareByDefault;
    }

    public int getMinWindowSizePx() {
        return minWindowSizePx;
    }

    public int getMaxRaycastDistance() {
        return maxRaycastDistance;
    }

    public int getTexelResolution() {
        return texelResolution;
    }

    public int getMaxCanvasSize() {
        return maxCanvasSize;
    }

    public int getSubscribeRadiusChunks() {
        return subscribeRadiusChunks;
    }

    public int getMaxFingerprintsPerMessage() {
        return maxFingerprintsPerMessage;
    }

    public int getContextDebounceMs() {
        return contextDebounceMs;
    }

    public int getContextRateLimitMs() {
        return contextRateLimitMs;
    }

    public int getAlphaThreshold() {
        return alphaThreshold;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int getPingIntervalMs() {
        return pingIntervalMs;
    }
}
