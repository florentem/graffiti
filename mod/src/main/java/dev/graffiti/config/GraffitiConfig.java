package dev.graffiti.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.i18n.GraffitiText;
import dev.graffiti.net.GraffitiE2E;
import dev.graffiti.world.ServerAddressUtil;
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
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Конфигурация клиентского мода Graffiti (сохраняется в config/graffiti-client.json).
 */
public final class GraffitiConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("GraffitiConfig");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String CONFIG_FILE_NAME = "graffiti-client.json";
    public static final int SAVED_COLOR_SLOTS = 9;
    public static final int CURRENT_CONFIG_VERSION = 3;

    public static final String DEFAULT_RELAY_URL = "wss://grfft.mooo.com:8443";
    private static final String LEGACY_DEFAULT_SERVER_URL = "wss://grfft.mooo.com:8443/ws";

    public enum TargetKind {
        UNCONFIGURED,
        RELAY_ROOM,
        DIRECT
    }

    public record ConnectionTarget(
            TargetKind kind,
            URI uri,
            String roomCode,
            String expectedFingerprint,
            String pinKey,
            String displayTarget) {
    }

    private volatile int configVersion = 0;

    /** Базовый WebSocket-URL центрального релея Graffiti. */
    private volatile String relayUrl = DEFAULT_RELAY_URL;

    /** Привязка нормализованного адреса MC-сервера -> 6-символьный код узла. */
    private Map<String, String> serverCodes = new LinkedHashMap<>();

    /** Опциональные прямые URL standalone-серверов по адресу MC-сервера (без релея). */
    private Map<String, String> directUrls = new LinkedHashMap<>();

    /** Закреплённые публичные ключи Ed25519 узлов (TOFU pinning): pinKey -> Base64(pubkey). */
    private Map<String, String> pinnedNodeKeys = new LinkedHashMap<>();

    /** Прямой URL для standalone-сервера (опционально; для тестов и локальной разработки). */
    private volatile String serverUrl = "";

    /** Автоматически подключаться к Go-серверу при входе на сетевой сервер. */
    private volatile boolean autoConnect = true;

    /** Объявлять каналы xaerominimap:main и xaeroworldmap:main при отсутствии Xaero. */
    private volatile boolean announceXaeroChannels = true;

    /** Клавиша активации режима выделения и заморозки камеры. */
    private volatile String selectionKey = "key.keyboard.g";

    /** Фиксировать выделяемое окошко в пропорции 1:1 (квадрат) по умолчанию. */
    private volatile boolean selectionSquareByDefault = false;

    /** Минимальный размер экранного окошка в GUI-пикселях. */
    private volatile int minWindowSizePx = 32;

    /** Максимальная дальность рейкаста по моделям блоков, в блоках. */
    private volatile int maxRaycastDistance = 32;

    /** Базовое разрешение сетки текселей блока (для этапа 5). */
    private volatile int texelResolution = 16;

    /** Максимальный размер логического холста рисования по большей стороне, в пикселях. */
    private volatile int maxCanvasSize = 384;

    /** Радиус подписки на обновления граффити в чанках. */
    private volatile int subscribeRadiusChunks = 12;

    /** Максимум отпечатков чанков в одном сообщении (не выше серверного лимита). */
    private volatile int maxFingerprintsPerMessage = 64;

    /** Задержка накопления перед первой отправкой WorldContext после смены уровня, мс. */
    private volatile int contextDebounceMs = 200;

    /** Минимальный интервал между повторными отправками WorldContext на уровне клиента, мс. */
    private volatile int contextRateLimitMs = 500;

    /** Порог бинаризации альфы [0..255] при экспорте рисунков (для этапов 4-5). */
    private volatile int alphaThreshold = 128;

    /** Таймаут WebSocket-подключения, мс. */
    private volatile int connectTimeoutMs = 5000;

    /** Интервал keep-alive Ping, мс. */
    private volatile int pingIntervalMs = 30000;

    /** Нормализованная позиция панели инструментов по X ([0..1], -1 = авто). */
    private volatile double panelPosX = -1.0;

    /** Нормализованная позиция панели инструментов по Y ([0..1], -1 = авто). */
    private volatile double panelPosY = -1.0;

    /** Избранные цвета под палитрой: ARGB из мапарт-палитры (вместе с тоном), 0 — пустой слот. */
    private int[] savedColors = new int[SAVED_COLOR_SLOTS];

    private transient Path sourcePath;
    private transient Set<String> legacyRemovedCodeServers;
    private transient Set<String> legacyChatNoticedServers;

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
        cfg.configVersion = 0;
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                GraffitiConfig parsed = GSON.fromJson(reader, GraffitiConfig.class);
                if (parsed != null) {
                    cfg = parsed;
                } else if (Files.size(path) > 0) {
                    backupCorruptConfig(path, "empty or null JSON document");
                }
            } catch (Exception e) {
                backupCorruptConfig(path, e.getMessage());
            }
        }
        cfg.sourcePath = path;
        cfg.normalize();
        cfg.save(path);
        return cfg;
    }

    private static void backupCorruptConfig(Path path, String reason) {
        Path backup = path.resolveSibling(path.getFileName() + ".broken-" + System.currentTimeMillis() + ".bak");
        try {
            Files.copy(path, backup, StandardCopyOption.REPLACE_EXISTING);
            LOGGER.error("Failed to read {}, preserved broken file as {} before resetting defaults: {}",
                    path, backup.getFileName(), reason);
        } catch (IOException copyErr) {
            LOGGER.warn("Failed to read {} and failed to preserve backup ({}): {}",
                    path, copyErr.getMessage(), reason);
        }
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
        this.configVersion = loaded.configVersion;
        this.relayUrl = loaded.relayUrl;
        this.serverCodes = new LinkedHashMap<>(loaded.serverCodes);
        this.directUrls = new LinkedHashMap<>(loaded.directUrls);
        this.pinnedNodeKeys = new LinkedHashMap<>(loaded.pinnedNodeKeys);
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
        this.legacyRemovedCodeServers = loaded.legacyRemovedCodeServers != null
                ? new LinkedHashSet<>(loaded.legacyRemovedCodeServers)
                : new LinkedHashSet<>();
        this.legacyChatNoticedServers = new LinkedHashSet<>();
    }

    private Set<String> ensureLegacyRemovedSet() {
        if (legacyRemovedCodeServers == null) {
            legacyRemovedCodeServers = new LinkedHashSet<>();
        }
        return legacyRemovedCodeServers;
    }

    private Set<String> ensureLegacyNoticedSet() {
        if (legacyChatNoticedServers == null) {
            legacyChatNoticedServers = new LinkedHashSet<>();
        }
        return legacyChatNoticedServers;
    }

    /**
     * Приводит поля конфигурации к корректным диапазонам.
     */
    public synchronized void normalize() {
        if (relayUrl == null || relayUrl.isBlank()) {
            relayUrl = DEFAULT_RELAY_URL;
        } else {
            relayUrl = trimTrailingSlashes(relayUrl.trim());
        }
        if (serverUrl == null) {
            serverUrl = "";
        } else {
            serverUrl = serverUrl.trim();
        }
        // Автомиграция с v<=1 конфига: сбрасываем устаревший дефолт grfft.mooo.com:8443/ws.
        if (configVersion < CURRENT_CONFIG_VERSION && LEGACY_DEFAULT_SERVER_URL.equalsIgnoreCase(serverUrl)) {
            serverUrl = "";
        }
        configVersion = CURRENT_CONFIG_VERSION;

        Set<String> removedLegacy = ensureLegacyRemovedSet();
        Map<String, String> cleanCodes = new LinkedHashMap<>();
        if (serverCodes != null) {
            for (Map.Entry<String, String> e : serverCodes.entrySet()) {
                String normAddr = ServerAddressUtil.normalizeForDisplay(e.getKey());
                if (normAddr.isEmpty() || e.getValue() == null) {
                    continue;
                }
                try {
                    cleanCodes.put(normAddr, GraffitiE2E.parseInviteCode(e.getValue()).canonicalInvite());
                    removedLegacy.remove(normAddr);
                } catch (IllegalArgumentException ignored) {
                    if (GraffitiE2E.isValidRoomCode(e.getValue())) {
                        removedLegacy.add(normAddr);
                        LOGGER.warn("Removed legacy 6-character code for {} (no key fingerprint); ask node owner for CODE-FINGERPRINT invite", normAddr);
                    }
                }
            }
        }
        serverCodes = cleanCodes;

        Map<String, String> cleanDirect = new LinkedHashMap<>();
        if (directUrls != null) {
            for (Map.Entry<String, String> e : directUrls.entrySet()) {
                String normAddr = ServerAddressUtil.normalizeForDisplay(e.getKey());
                String val = e.getValue() == null ? "" : e.getValue().trim();
                if (!normAddr.isEmpty() && !val.isEmpty()) {
                    cleanDirect.put(normAddr, val);
                }
            }
        }
        directUrls = cleanDirect;

        Map<String, String> cleanPinned = new LinkedHashMap<>();
        if (pinnedNodeKeys != null) {
            for (Map.Entry<String, String> e : pinnedNodeKeys.entrySet()) {
                String k = e.getKey() == null ? "" : e.getKey().trim();
                String v = e.getValue() == null ? "" : e.getValue().trim();
                if (!k.isEmpty() && !v.isEmpty()) {
                    cleanPinned.put(k, v);
                }
            }
        }
        pinnedNodeKeys = cleanPinned;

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
    public synchronized void save(Path path) {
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

    public URI parsedRelayUri() {
        return parseWsUri(relayUrl);
    }

    public URI parsedServerUri() {
        validateConfiguredUris();
        if (!serverUrl.isEmpty()) {
            return parseWsUri(serverUrl);
        }
        return parsedRelayUri();
    }

    public synchronized void validateConfiguredUris() {
        parseWsUri(relayUrl);
        if (!serverUrl.isEmpty()) {
            parseWsUri(serverUrl);
        }
    }

    private static URI parseWsUri(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(GraffitiText.tr("graffiti.config.missing_host"));
        }
        URI uri = URI.create(raw.trim());
        String scheme = uri.getScheme();
        if (!"ws".equalsIgnoreCase(scheme) && !"wss".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException(GraffitiText.tr("graffiti.config.invalid_scheme"));
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(GraffitiText.tr("graffiti.config.missing_host"));
        }
        return uri;
    }

    private static String trimTrailingSlashes(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    public static String canonicalRelayAuthority(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port < 0 || ("wss".equals(scheme) && port == 443) || ("ws".equals(scheme) && port == 80)) {
            return host;
        }
        return host + ":" + port;
    }

    public static String canonicalWsUri(URI uri) {
        String scheme = uri.getScheme() == null ? "wss" : uri.getScheme().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath() == null ? "" : trimTrailingSlashes(uri.getRawPath());
        return scheme + "://" + canonicalRelayAuthority(uri) + path;
    }

    public static String roomPinKey(URI relayUri, String roomCode) {
        String code = roomCode == null ? "" : roomCode.trim().toUpperCase(Locale.ROOT);
        if (relayUri == null || code.isEmpty()) {
            return "";
        }
        return "room:" + canonicalRelayAuthority(relayUri) + ":" + code;
    }

    public synchronized String roomPinKey(String roomCode) {
        return roomPinKey(parsedRelayUri(), roomCode);
    }

    /** Разрешает целевой WebSocket-адрес для указанного нормализованного адреса MC-сервера. */
    public synchronized ConnectionTarget resolveTarget(String rawOrNormalizedMcAddr) {
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawOrNormalizedMcAddr);
        String direct = normAddr.isEmpty() ? null : directUrls.get(normAddr);
        if (direct != null && !direct.isEmpty()) {
            URI u = parseWsUri(direct);
            return new ConnectionTarget(TargetKind.DIRECT, u, "", "", "direct:" + canonicalWsUri(u), direct);
        }
        String invite = normAddr.isEmpty() ? null : serverCodes.get(normAddr);
        if (invite != null && !invite.isEmpty()) {
            GraffitiE2E.ParsedInvite parsed = GraffitiE2E.parseInviteCode(invite);
            URI base = parsedRelayUri();
            String roomUriStr = trimTrailingSlashes(base.toString()) + "/ws/room/" + parsed.roomCode();
            URI roomUri = URI.create(roomUriStr);
            return new ConnectionTarget(TargetKind.RELAY_ROOM, roomUri, parsed.roomCode(), parsed.fingerprint(),
                    roomPinKey(base, parsed.roomCode()), parsed.roomCode() + " (" + relayUrl + ")");
        }
        if (!serverUrl.isEmpty()) {
            URI u = parseWsUri(serverUrl);
            return new ConnectionTarget(TargetKind.DIRECT, u, "", "", "direct:" + canonicalWsUri(u), serverUrl);
        }
        return new ConnectionTarget(TargetKind.UNCONFIGURED, null, "", "", "", relayUrl);
    }

    public synchronized String getRoomCodeForServer(String rawOrNormalizedMcAddr) {
        String norm = ServerAddressUtil.normalizeForDisplay(rawOrNormalizedMcAddr);
        return norm.isEmpty() ? null : serverCodes.get(norm);
    }

    public synchronized String setRoomCodeForServer(String rawOrNormalizedMcAddr, String rawInvite) {
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawOrNormalizedMcAddr);
        if (normAddr.isEmpty()) {
            throw new IllegalArgumentException("Minecraft server address is unavailable");
        }
        GraffitiE2E.ParsedInvite parsed = GraffitiE2E.parseInviteCode(rawInvite);
        String invite = parsed.canonicalInvite();
        URI currentRelay = safeParsedRelayUri();
        String prevInvite = serverCodes.get(normAddr);
        if (prevInvite != null && !prevInvite.equals(invite) && currentRelay != null) {
            try {
                GraffitiE2E.ParsedInvite prevParsed = GraffitiE2E.parseInviteCode(prevInvite);
                if (!prevParsed.roomCode().equals(parsed.roomCode())
                        && !otherServerUsesRoomCode(normAddr, prevParsed.roomCode())) {
                    pinnedNodeKeys.remove(roomPinKey(currentRelay, prevParsed.roomCode()));
                }
            } catch (IllegalArgumentException ignored) {
                // Legacy malformed entry; skip cleanup.
            }
        }
        if (currentRelay != null) {
            clearMismatchedRoomPin(roomPinKey(currentRelay, parsed.roomCode()), parsed.fingerprint());
        }
        serverCodes.put(normAddr, invite);
        ensureLegacyRemovedSet().remove(normAddr);
        ensureLegacyNoticedSet().remove(normAddr);
        saveToSource();
        return invite;
    }

    private URI safeParsedRelayUri() {
        try {
            return parsedRelayUri();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean otherServerUsesRoomCode(String excludedNormAddr, String roomCode) {
        for (Map.Entry<String, String> entry : serverCodes.entrySet()) {
            if (excludedNormAddr.equals(entry.getKey())) {
                continue;
            }
            try {
                if (GraffitiE2E.parseInviteCode(entry.getValue()).roomCode().equals(roomCode)) {
                    return true;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return false;
    }

    private void clearMismatchedRoomPin(String pinKey, String expectedFingerprint) {
        if (pinKey == null || pinKey.isEmpty()) {
            return;
        }
        String existing = pinnedNodeKeys.get(pinKey);
        if (existing == null || existing.isEmpty()) {
            return;
        }
        try {
            byte[] pub = Base64.getDecoder().decode(existing);
            if (pub.length != 32 || !GraffitiE2E.keyFingerprint(pub).equals(expectedFingerprint)) {
                pinnedNodeKeys.remove(pinKey);
            }
        } catch (IllegalArgumentException e) {
            pinnedNodeKeys.remove(pinKey);
        }
    }

    public synchronized boolean hasClearedLegacyCodeForServer(String rawOrNormalizedMcAddr) {
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawOrNormalizedMcAddr);
        return !normAddr.isEmpty() && ensureLegacyRemovedSet().contains(normAddr);
    }

    public synchronized boolean consumeLegacyCodeChatNotice(String rawOrNormalizedMcAddr) {
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawOrNormalizedMcAddr);
        if (normAddr.isEmpty() || !ensureLegacyRemovedSet().contains(normAddr)) {
            return false;
        }
        return ensureLegacyNoticedSet().add(normAddr);
    }

    public synchronized boolean clearRoomCodeForServer(String rawOrNormalizedMcAddr) {
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawOrNormalizedMcAddr);
        if (normAddr.isEmpty()) {
            return false;
        }
        String removed = serverCodes.remove(normAddr);
        if (removed != null) {
            saveToSource();
            return true;
        }
        return false;
    }

    public synchronized Map<String, String> getServerCodes() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(serverCodes));
    }

    public synchronized String getPinnedNodeKey(String pinKey) {
        return pinKey == null ? null : pinnedNodeKeys.get(pinKey);
    }

    public synchronized void setPinnedNodeKey(String pinKey, String base64PubKey) {
        if (pinKey == null || pinKey.isBlank() || base64PubKey == null || base64PubKey.isBlank()) {
            return;
        }
        if (base64PubKey.equals(pinnedNodeKeys.get(pinKey))) {
            return;
        }
        pinnedNodeKeys.put(pinKey, base64PubKey);
        saveToSource();
    }

    public synchronized boolean clearPinnedNodeKey(String pinKey) {
        if (pinKey == null || !pinnedNodeKeys.containsKey(pinKey)) {
            return false;
        }
        pinnedNodeKeys.remove(pinKey);
        saveToSource();
        return true;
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

    public synchronized String getRelayUrl() {
        return relayUrl;
    }

    public synchronized String getServerUrl() {
        return !serverUrl.isEmpty() ? serverUrl : relayUrl;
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
