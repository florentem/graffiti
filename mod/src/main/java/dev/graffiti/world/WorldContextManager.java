package dev.graffiti.world;

import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.i18n.GraffitiText;
import dev.graffiti.mixin.BiomeManagerAccessor;
import dev.graffiti.net.GraffitiE2E;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.net.GraffitiWsClient;
import dev.graffiti.net.MojangAuthBridge;
import dev.graffiti.net.RawChannelPayload;
import dev.graffiti.net.WorldInfoQueryPayload;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.render.GraffitiWorldStore;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Координатор определения сети, бэкенда и измерения, а также жизненного цикла синхронизации.
 *
 * Реализует гибридную модель:
 * - адрес подключения -> сервер/зеркало на Go-сервере (в одиночной/Realms/LAN отключено);
 * - при наличии внешнего world_id (xaerominimap:main, xaeroworldmap:main, worldinfo:world_id) — приоритетная привязка;
 * - иначе предварительная привязка по (server_id, biomeZoomSeed) + инкрементальные отпечатки чанков (Bobby-style);
 * - измерение различается отдельно через dimension_id и viaLogin (разделяет per-dimension externalWorldId).
 */
public final class WorldContextManager implements GraffitiWsClient.Listener {
    private static final Logger LOGGER = LoggerFactory.getLogger("GraffitiWorldContext");
    private static final int MAX_TRACKED_CHUNK_KEYS = 16384;
    private static final long FINGERPRINT_BATCH_INTERVAL_MS = 1100L;
    private static final long RATE_LIMIT_COOLDOWN_MS = 5000L;
    private static final int SUBSCRIBE_MOVE_THRESHOLD_CHUNKS = 2;
    private static final long INITIAL_RECONNECT_DELAY_MS = 5_000L;
    private static final long MAX_RECONNECT_DELAY_MS = 60_000L;

    private static volatile WorldContextManager instance;

    public enum SyncDisabledKind {
        NONE,
        NOT_CONNECTED,
        DISCONNECTED,
        SINGLEPLAYER,
        NO_SERVER_DATA,
        REALMS,
        LAN,
        EMPTY_ADDRESS,
        NO_ROOM_CODE
    }

    /**
     * Снимок текущего контекста для команды /graffiti context, /whynograffiti и UI.
     */
    public record DiagnosticSnapshot(
            boolean syncEnabled,
            SyncDisabledKind syncDisabledKind,
            String disabledReason,
            String rawAddress,
            String normalizedAddress,
            String roomCode,
            String connectedNodeName,
            String connectedNodeId,
            GraffitiWsClient.ConnectionState wsState,
            GraffitiWsClient.FailureKind wsFailureKind,
            String wsStatusMessage,
            boolean isAdmin,
            GraffitiProtocol.ContextAck contextAck,
            String dimId,
            String dimTypeId,
            long biomeZoomSeed,
            String externalWorldId,
            String externalWorldSource,
            boolean viaLogin,
            int chunksScanned,
            int significantChunksFound,
            int fingerprintsSent,
            int fingerprintsPending,
            boolean worldContextPending,
            boolean worldContextSentForLevel,
            ChunkPos lastSubscribedCenter,
            String lastServerError,
            int lastServerErrorCode,
            String lastServerErrorRawMessage,
            String modVersion,
            String playerName,
            UUID playerUuid,
            boolean hasMinecraftSessionToken,
            boolean autoConnectEnabled,
            boolean autoReconnectEligible,
            int reconnectAttemptCount,
            long nextReconnectDelayMs) {
    }

    public record PendingExitSave(long editDrawingId, List<GraffitiLayerData> layers) {
    }

    private final GraffitiConfig config;
    private final String clientModVersion;
    private final GraffitiWsClient wsClient;
    private final GraffitiWorldStore worldStore;
    private final List<Runnable> renderResetHooks = new ArrayList<>();
    private volatile Supplier<List<GraffitiLayerData>> unexpectedExitLayersSupplier;
    private volatile Supplier<PendingExitSave> unexpectedExitSaveSupplier;

    private volatile boolean worldInfoPayloadRegisteredByUs = false;
    private volatile boolean connectionAttemptedForCurrentMcServer = false;
    private volatile ClientPacketListener activeConnection;
    private long nextReconnectAtMs = 0L;
    private int reconnectAttemptCount = 0;
    private boolean explicitReconnectPending = false;
    private boolean shownAuthErrorForCurrentMcServer = false;
    private int pendingDisconnectFlushReqId = 0;

    // Состояние Origin между ClientPacketListenerMixin и AFTER_CLIENT_LEVEL_CHANGE (поток клиента).
    private boolean hasPendingOrigin = false;
    private boolean pendingViaLogin = true;

    // Текущая оценка цели подключения (null = синхронизация активна).
    private boolean syncEnabled = false;
    private SyncDisabledKind syncDisabledKind = SyncDisabledKind.NOT_CONNECTED;
    private String disabledReason = GraffitiText.tr("graffiti.sync.not_connected");
    private String rawAddress = "";
    private volatile GraffitiConfig.ConnectionTarget resolvedTarget;

    // Состояние активного уровня.
    private ClientLevel activeLevel;
    private String currentDimId = "";
    private String currentDimTypeId = "";
    private long currentBiomeZoomSeed = 0L;
    private boolean currentViaLogin = true;
    private String currentExternalWorldId = "";
    private String currentExternalWorldSource = "";
    private int currentExternalSourcePriority = 0;

    private boolean worldContextPending = false;
    private boolean worldContextSentForLevel = false;
    private long worldContextReadyAtMs = 0L;
    private long lastWorldContextSentMs = 0L;
    private long lastFingerprintsSentMs = 0L;
    private long fingerprintCooldownUntilMs = 0L;
    private long subscribeCooldownUntilMs = 0L;

    private final Set<Long> seenChunkKeys = new HashSet<>();
    private final Deque<GraffitiProtocol.ChunkFingerprint> pendingFingerprints = new ArrayDeque<>();
    private final Deque<GraffitiProtocol.ChunkFingerprint> recentFingerprints = new ArrayDeque<>();
    private int chunksScanned = 0;
    private int significantChunksFound = 0;
    private int fingerprintsSent = 0;

    private volatile GraffitiProtocol.ContextAck latestContextAck;
    private volatile String lastServerError = "";
    private volatile int lastServerErrorCode = 0;
    private volatile String lastServerErrorRawMessage = "";
    private volatile boolean adminRole = false;
    private ChunkPos lastSubscribedCenter;
    private final Set<Integer> pendingAdminRequestIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> knownWhitelistNames = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Map<String, List<String>> knownMirrors = Collections.synchronizedMap(new LinkedHashMap<>());

    public WorldContextManager(GraffitiConfig config, String clientModVersion, GraffitiWorldStore worldStore) {
        this(config, clientModVersion, worldStore, new MojangAuthBridge());
    }

    WorldContextManager(
            GraffitiConfig config,
            String clientModVersion,
            GraffitiWorldStore worldStore,
            GraffitiWsClient.MojangAuthenticator authenticator) {
        this.config = Objects.requireNonNull(config, "config");
        this.clientModVersion = Objects.requireNonNull(clientModVersion, "clientModVersion");
        this.worldStore = Objects.requireNonNull(worldStore, "worldStore");
        this.wsClient = new GraffitiWsClient(config, clientModVersion, authenticator, this);
        instance = this;
    }

    GraffitiWsClient getWsClientForTest() {
        return wsClient;
    }

    void setSyncEnabledForTest(boolean enabled) {
        this.syncEnabled = enabled;
    }

    void triggerDisconnectFlushForTest(String reason) {
        int extraReqId = tryAutoSaveActiveDrawingOnServerExit("test_disconnect");
        int flushReqId = pendingDisconnectFlushReqId > 0 ? pendingDisconnectFlushReqId : extraReqId;
        pendingDisconnectFlushReqId = 0;
        if (flushReqId > 0) {
            wsClient.flushAndDisconnect(reason, flushReqId, 2500L);
        } else {
            wsClient.disconnect(reason);
        }
    }

    public void setUnexpectedExitLayersSupplier(Supplier<List<GraffitiLayerData>> supplier) {
        this.unexpectedExitLayersSupplier = supplier;
    }

    public void setUnexpectedExitSaveSupplier(Supplier<PendingExitSave> supplier) {
        this.unexpectedExitSaveSupplier = supplier;
    }

    public GraffitiWorldStore getWorldStore() {
        return worldStore;
    }

    public boolean isSyncEnabled() {
        return syncEnabled;
    }

    public boolean isAuthenticatedAdmin() {
        return syncEnabled && wsClient.isAuthenticated() && (adminRole || wsClient.isAdmin());
    }

    public boolean isOnlineAdmin() {
        return isAuthenticatedAdmin() && latestContextAck != null;
    }

    public boolean isOnlineSynced() {
        return syncEnabled && wsClient.isAuthenticated() && latestContextAck != null;
    }

    public UUID getAuthenticatedPlayerUuid() {
        return wsClient.getAuthenticatedUuid();
    }

    public String getAuthenticatedPlayerName() {
        return wsClient.getAuthenticatedUsername();
    }

    public boolean canManageLayers() {
        return !syncEnabled || isOnlineSynced() || worldStore.hasLocalDrawings();
    }

    public Optional<Component> checkAdminCommandAccess() {
        if (!syncEnabled) {
            return Optional.of(Component.translatable("graffiti.cmd.admin.sync_disabled", disabledReason));
        }
        if (!wsClient.isAuthenticated()) {
            return Optional.of(Component.translatable("graffiti.cmd.admin.not_connected"));
        }
        if (!isAuthenticatedAdmin()) {
            return Optional.of(Component.translatable("graffiti.chat.error.forbidden"));
        }
        return Optional.empty();
    }

    public boolean requestWhitelist(int action, String targetName) {
        if (!isAuthenticatedAdmin()) {
            return false;
        }
        int reqId = wsClient.sendWhitelist(action, targetName);
        if (reqId <= 0) {
            return false;
        }
        pendingAdminRequestIds.add(reqId);
        return true;
    }

    /**
     * Журнал удалений / восстановление в текущем мире. Игрокам сервер покажет и вернёт только их же
     * самоудалённые рисунки, админам — любые; ошибки придут в чат как у админ-команд.
     */
    public boolean requestRestore(int action, long drawingId) {
        if (!wsClient.isAuthenticated() || latestContextAck == null) {
            return false;
        }
        int reqId = wsClient.sendRestore(action, drawingId);
        if (reqId <= 0) {
            return false;
        }
        pendingAdminRequestIds.add(reqId);
        return true;
    }

    public boolean requestMirror(int action, boolean removeAll, String serverName, List<String> addresses) {
        if (!isAuthenticatedAdmin()) {
            return false;
        }
        int reqId = wsClient.sendMirror(action, removeAll, serverName, addresses);
        if (reqId <= 0) {
            return false;
        }
        pendingAdminRequestIds.add(reqId);
        return true;
    }

    public String getCurrentRawAddress() {
        return rawAddress == null ? "" : rawAddress;
    }

    public String getCurrentNormalizedAddress() {
        return ServerAddressUtil.normalizeForDisplay(rawAddress);
    }

    public List<String> getKnownWhitelistNames() {
        synchronized (knownWhitelistNames) {
            List<String> out = new ArrayList<>(knownWhitelistNames);
            out.sort(String.CASE_INSENSITIVE_ORDER);
            return out;
        }
    }

    public List<String> getKnownMirrorServerNames() {
        Set<String> names = new LinkedHashSet<>();
        synchronized (knownMirrors) {
            names.addAll(knownMirrors.keySet());
        }
        GraffitiProtocol.ContextAck ack = latestContextAck;
        if (ack != null && ack.serverName() != null && !ack.serverName().isBlank()) {
            names.add(ack.serverName());
        }
        List<String> out = new ArrayList<>(names);
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    public List<String> getKnownMirrorAddresses(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return List.of();
        }
        synchronized (knownMirrors) {
            List<String> exact = knownMirrors.get(serverName);
            if (exact != null) {
                return List.copyOf(exact);
            }
            for (Map.Entry<String, List<String>> entry : knownMirrors.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(serverName)) {
                    return List.copyOf(entry.getValue());
                }
            }
            return List.of();
        }
    }

    public String getLocalAuthorName(Minecraft client) {
        if (client != null && client.getUser() != null && client.getUser().getName() != null
                && !client.getUser().getName().isBlank()) {
            return client.getUser().getName();
        }
        return GraffitiText.tr("graffiti.author.local");
    }

    public boolean deleteDrawing(long drawingId) {
        return deleteDrawing(false, drawingId);
    }

    public boolean deleteDrawing(boolean local, long drawingId) {
        if (drawingId <= 0L) {
            return false;
        }
        if (local || !syncEnabled) {
            return worldStore.removeLocalStandaloneDrawing(drawingId);
        }
        if (!isOnlineSynced()) {
            return false;
        }
        if (!isOnlineAdmin()
                && !worldStore.isServerDrawingOwnedBy(drawingId, getAuthenticatedPlayerUuid(), getAuthenticatedPlayerName())) {
            return false;
        }
        int reqId = wsClient.sendDelete(drawingId);
        if (reqId > 0) {
            pendingDeleteRequestIds.put(reqId, drawingId);
        }
        return reqId > 0;
    }

    public enum SubmitResult {
        SENT,
        TOO_LARGE,
        UNAVAILABLE
    }

    private static final int MAX_CREATE_LAYERS = 512;
    private static final int MAX_CREATE_TEXELS = 65536;
    private static final int MAX_CREATE_FRAME_BYTES = 1048576;

    /**
     * Сжимает спроецированные 3D-слои и отправляет новый рисунок (MsgCreate) на Go-сервер.
     */
    public boolean submitDrawing(List<GraffitiLayerData> layers) {
        return submitDrawingWithResult(layers) == SubmitResult.SENT;
    }

    public SubmitResult submitDrawingWithResult(List<GraffitiLayerData> layers) {
        int reqId = submitDrawingReturningRequestId(layers);
        if (reqId > 0) {
            return SubmitResult.SENT;
        }
        return reqId == -1 ? SubmitResult.TOO_LARGE : SubmitResult.UNAVAILABLE;
    }

    /**
     * Returns >0 (requestId) when sent, -1 when too large, 0 when unavailable.
     */
    public int submitDrawingReturningRequestId(List<GraffitiLayerData> layers) {
        if (layers == null || layers.isEmpty() || !wsClient.isAuthenticated() || latestContextAck == null) {
            return 0;
        }
        if (layers.size() > MAX_CREATE_LAYERS) {
            return -1;
        }
        List<GraffitiProtocol.CreateLayer> wireLayers = toWireLayers(layers);
        if (wireLayers == null) {
            return -1;
        }
        int reqId = wsClient.allocateRequestId();
        byte[] frame = GraffitiProtocol.encodeCreate(reqId, wireLayers);
        if (frame.length > MAX_CREATE_FRAME_BYTES) {
            return -1;
        }
        if (!wsClient.sendPreparedCreateFrame(frame)) {
            return 0;
        }
        worldStore.addPendingUpload(reqId, layers);
        return reqId;
    }

    /**
     * Отправляет правку своего серверного рисунка: >0 — requestId, -1 — слишком большой, 0 — недоступно.
     * До ответа прежняя версия скрыта, а новая показана как ожидающая; при ошибке прежняя возвращается.
     */
    public int submitEditReturningRequestId(long drawingId, List<GraffitiLayerData> layers) {
        if (layers == null || layers.isEmpty() || drawingId <= 0L || !wsClient.isAuthenticated() || latestContextAck == null) {
            return 0;
        }
        List<GraffitiProtocol.CreateLayer> wireLayers = toWireLayers(layers);
        if (wireLayers == null) {
            return -1;
        }
        int reqId = wsClient.allocateRequestId();
        byte[] frame = GraffitiProtocol.encodeEdit(reqId, drawingId, wireLayers);
        if (frame.length > MAX_CREATE_FRAME_BYTES) {
            return -1;
        }
        if (!wsClient.sendPreparedCreateFrame(frame)) {
            return 0;
        }
        pendingEditRequestIds.put(reqId, drawingId);
        worldStore.addPendingUpload(reqId, layers);
        return reqId;
    }

    /** Слои для Create/Edit; null — превышен лимит слоёв или текселей. */
    private static List<GraffitiProtocol.CreateLayer> toWireLayers(List<GraffitiLayerData> layers) {
        if (layers.size() > MAX_CREATE_LAYERS) {
            return null;
        }
        int totalOpaque = 0;
        List<GraffitiProtocol.CreateLayer> wireLayers = new ArrayList<>(layers.size());
        for (GraffitiLayerData d : layers) {
            for (int px : d.pixelsArgb()) {
                if ((px >>> 24) >= 128) {
                    totalOpaque++;
                }
            }
            if (totalOpaque > MAX_CREATE_TEXELS) {
                return null;
            }
            byte[] compressed = GraffitiProtocol.compressArgbToZlibRgba8BinaryAlpha(
                    d.pixelsArgb(), d.width(), d.height());
            wireLayers.add(new GraffitiProtocol.CreateLayer(
                    d.blockPos().getX(),
                    d.blockPos().getY(),
                    d.blockPos().getZ(),
                    d.surfaceId(),
                    d.face(),
                    d.packQuadVerts48(),
                    d.width(),
                    d.height(),
                    d.blockHash(),
                    compressed));
        }
        return wireLayers;
    }

    /** requestId отправленных правок → id рисунка (чтобы при ошибке вернуть прежнюю версию). */
    private final java.util.Map<Integer, Long> pendingEditRequestIds = new java.util.concurrent.ConcurrentHashMap<>();
    /** requestId отправленных удалений → id рисунка (чтобы при ошибке снять скрытие). */
    private final java.util.Map<Integer, Long> pendingDeleteRequestIds = new java.util.concurrent.ConcurrentHashMap<>();

    public static WorldContextManager getInstance() {
        return instance;
    }

    /**
     * Регистрирует обработчик очистки локального рендер-кэша граффити (используется этапом 6).
     */
    public void addRenderResetHook(Runnable hook) {
        if (hook != null) {
            renderResetHooks.add(hook);
        }
    }

    /**
     * Подключает все клиентские события Fabric API.
     */
    public void registerEvents() {
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> registerWorldInfoQueryPayloadSafely());

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            int stopFlushReqId = tryAutoSaveActiveDrawingOnServerExit("client_stopping");
            if (stopFlushReqId > 0) {
                wsClient.flushAndDisconnect(GraffitiText.tr("graffiti.ws.disconnect.shutdown"), stopFlushReqId, 1500L);
            }
            wsClient.shutdown();
        });

        ClientPlayConnectionEvents.INIT.register((handler, client) -> {
            activeConnection = handler;
            connectionAttemptedForCurrentMcServer = false;
            reconnectAttemptCount = 0;
            nextReconnectAtMs = 0L;
            explicitReconnectPending = false;
            shownAuthErrorForCurrentMcServer = false;
            pendingDisconnectFlushReqId = 0;
            resetLevelState();
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            activeConnection = handler;
            pendingDisconnectFlushReqId = 0;
            evaluateTarget(client, handler);
            if (!syncEnabled) {
                if (wsClient.getState() != GraffitiWsClient.ConnectionState.DISCONNECTED) {
                    wsClient.disconnect(disabledReason);
                }
                return;
            }
            if (client.level != null && activeLevel != client.level) {
                activateLevel(client, client.level, handler, true);
            }
            if (!connectionAttemptedForCurrentMcServer && resolvedTarget != null) {
                connectionAttemptedForCurrentMcServer = true;
                wsClient.connect(client, resolvedTarget, false);
            }
            maybeQueryWorldInfo(client);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            int extraReqId = tryAutoSaveActiveDrawingOnServerExit("disconnect");
            int flushReqId = pendingDisconnectFlushReqId > 0 ? pendingDisconnectFlushReqId : extraReqId;
            pendingDisconnectFlushReqId = 0;
            activeConnection = null;
            connectionAttemptedForCurrentMcServer = false;
            reconnectAttemptCount = 0;
            nextReconnectAtMs = 0L;
            explicitReconnectPending = false;
            shownAuthErrorForCurrentMcServer = false;
            hasPendingOrigin = false;
            resetLevelState();
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.DISCONNECTED;
            adminRole = false;
            disabledReason = GraffitiText.tr("graffiti.sync.disconnected");
            rawAddress = "";
            resolvedTarget = null;
            String reason = GraffitiText.tr("graffiti.ws.disconnect.mc_left");
            if (flushReqId > 0) {
                wsClient.flushAndDisconnect(reason, flushReqId, 2500L);
            } else {
                wsClient.disconnect(reason);
            }
        });

        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> {
            activeConnection = handler;
            if (channels.contains(WorldInfoQueryPayload.CHANNEL_ID)) {
                maybeQueryWorldInfo(client);
            }
        });

        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register(this::onAfterLevelChange);

        ClientChunkEvents.CHUNK_LOAD.register(this::onChunkLoaded);

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    /**
     * Регистрирует исходящий запрос worldinfo:world_id и (если включено) каналы Xaero
     * в CLIENT_STARTED только в том случае, если они ещё не заняты другими модами.
     */
    private void registerWorldInfoQueryPayloadSafely() {
        try {
            PayloadTypeRegistry.serverboundPlay().register(WorldInfoQueryPayload.TYPE, WorldInfoQueryPayload.CODEC);
            worldInfoPayloadRegisteredByUs = true;
            LOGGER.debug("Registered worldinfo:world_id channel for active world_id queries");
        } catch (IllegalArgumentException alreadyRegistered) {
            worldInfoPayloadRegisteredByUs = false;
            LOGGER.debug("Channel worldinfo:world_id is already registered by another mod; using passive sniff");
        }

        if (config.isAnnounceXaeroChannels()) {
            registerOptionalXaeroReceiver(RawChannelPayload.XAERO_MINIMAP_TYPE);
            registerOptionalXaeroReceiver(RawChannelPayload.XAERO_WORLDMAP_TYPE);
        }
    }

    private void registerOptionalXaeroReceiver(net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<RawChannelPayload> type) {
        try {
            PayloadTypeRegistry.clientboundPlay().register(type, RawChannelPayload.codecFor(type));
            ClientPlayNetworking.registerGlobalReceiver(type, (payload, context) -> {
                // Полезная нагрузка уже перехвачена недеструктивно в CustomPacketPayloadSnifferMixin.
            });
            LOGGER.debug("Registered channel {} for minecraft:register announcement", type.id());
        } catch (IllegalArgumentException alreadyRegistered) {
            LOGGER.debug("Channel {} is already registered by another mod; using passive sniff", type.id());
        }
    }

    /**
     * Вызывается из ClientPacketListenerMixin (client thread) прямо перед созданием нового уровня при Login/Respawn.
     */
    public static void markNextLevelChangeOrigin(ClientPacketListener connection, boolean viaLogin) {
        WorldContextManager mgr = instance;
        if (mgr != null) {
            mgr.onMarkOrigin(connection, viaLogin);
        }
    }

    /**
     * Вызывается из ClientPacketListenerMixin при clearLevel().
     */
    public static void onLevelCleared() {
        WorldContextManager mgr = instance;
        if (mgr != null) {
            int flushReqId = mgr.tryAutoSaveActiveDrawingOnServerExit("level_cleared");
            if (flushReqId > 0) {
                mgr.pendingDisconnectFlushReqId = flushReqId;
            }
            mgr.resetLevelState();
        }
    }

    /**
     * Вызывается из CustomPacketPayloadSnifferMixin (Netty IO thread) при чтении xaerominimap:main / xaeroworldmap:main / worldinfo:world_id.
     */
    public static void onExternalPayloadRaw(String channel, byte[] payload) {
        WorldContextManager mgr = instance;
        if (mgr == null) {
            return;
        }
        Optional<ExternalWorldIdCodec.ParsedExternalId> parsed = ExternalWorldIdCodec.parse(channel, payload);
        if (parsed.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> mgr.onExternalWorldIdReceived(parsed.get()));
    }

    private void onMarkOrigin(ClientPacketListener connection, boolean viaLogin) {
        if (!viaLogin && activeLevel != null) {
            tryAutoSaveActiveDrawingOnServerExit("respawn_transition");
        }
        if (connection != null) {
            activeConnection = connection;
        }
        hasPendingOrigin = true;
        pendingViaLogin = viaLogin;
    }

    private int tryAutoSaveActiveDrawingOnServerExit(String trigger) {
        if (!isOnlineSynced()) {
            return 0;
        }
        Supplier<PendingExitSave> saveSupplier = unexpectedExitSaveSupplier;
        if (saveSupplier != null) {
            PendingExitSave save = saveSupplier.get();
            if (save == null || save.layers() == null || save.layers().isEmpty()) {
                return 0;
            }
            int reqId = save.editDrawingId() > 0L
                    ? submitEditReturningRequestId(save.editDrawingId(), save.layers())
                    : submitDrawingReturningRequestId(save.layers());
            if (reqId > 0) {
                LOGGER.info("Auto-saving unsaved graffiti {} ({} layers, reqId={}) on {}",
                        save.editDrawingId() > 0L ? "edit" : "drawing", save.layers().size(), reqId, trigger);
                return reqId;
            }
            LOGGER.warn("Failed to auto-save unsaved graffiti ({} layers, status={}) on {}",
                    save.layers().size(), reqId, trigger);
            return 0;
        }
        Supplier<List<GraffitiLayerData>> supplier = unexpectedExitLayersSupplier;
        if (supplier == null) {
            return 0;
        }
        List<GraffitiLayerData> layers = supplier.get();
        if (layers == null || layers.isEmpty()) {
            return 0;
        }
        int reqId = submitDrawingReturningRequestId(layers);
        if (reqId > 0) {
            LOGGER.info("Auto-saving unsaved graffiti drawing ({} layers, reqId={}) on {}", layers.size(), reqId, trigger);
            return reqId;
        }
        LOGGER.warn("Failed to auto-save unsaved graffiti drawing ({} layers, status={}) on {}",
                layers.size(), reqId, trigger);
        return 0;
    }

    private void onAfterLevelChange(Minecraft client, ClientLevel level) {
        if (level == null) {
            resetLevelState();
            return;
        }
        pendingDisconnectFlushReqId = 0;
        activateLevel(client, level, activeConnection, false);
    }

    private void activateLevel(
            Minecraft client,
            ClientLevel level,
            ClientPacketListener connectionHint,
            boolean scanExistingChunks) {
        resetLevelState();
        evaluateTarget(client, connectionHint);
        if (!syncEnabled) {
            hasPendingOrigin = false;
            if (wsClient.getState() != GraffitiWsClient.ConnectionState.DISCONNECTED) {
                wsClient.disconnect(disabledReason);
            }
            return;
        }

        activeLevel = level;
        currentDimId = level.dimension().identifier().toString();
        currentDimTypeId = level.dimensionTypeRegistration()
                .unwrapKey()
                .map(key -> key.identifier().toString())
                .orElse("minecraft:unknown");
        currentBiomeZoomSeed = ((BiomeManagerAccessor) level.getBiomeManager()).graffiti_getBiomeZoomSeed();
        currentViaLogin = !hasPendingOrigin || pendingViaLogin;
        hasPendingOrigin = false;

        worldContextPending = true;
        worldContextReadyAtMs = System.currentTimeMillis() + config.getContextDebounceMs();

        LOGGER.info("Level changed: addr='{}', dim='{}', type='{}', biomeZoomSeed={}, viaLogin={}",
                rawAddress, currentDimId, currentDimTypeId, currentBiomeZoomSeed, currentViaLogin);

        if (scanExistingChunks) {
            scanLoadedChunksAroundPlayer(client, level);
        }

        if (!connectionAttemptedForCurrentMcServer
                && resolvedTarget != null
                && wsClient.getState() == GraffitiWsClient.ConnectionState.DISCONNECTED) {
            connectionAttemptedForCurrentMcServer = true;
            wsClient.connect(client, resolvedTarget, false);
        }

        // При смене измерения/мира (включая Respawn между бэкендами) запрашиваем world_id повторно.
        maybeQueryWorldInfo(client);
    }

    private void scanLoadedChunksAroundPlayer(Minecraft client, ClientLevel level) {
        if (client.player == null || level == null) {
            return;
        }
        ChunkPos center = client.player.chunkPosition();
        int r = Math.min(8, config.getSubscribeRadiusChunks());
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                LevelChunk chunk = level.getChunkSource().getChunk(center.x() + dx, center.z() + dz, ChunkStatus.FULL, false);
                if (chunk != null) {
                    onChunkLoaded(level, chunk);
                }
            }
        }
    }

    private void onChunkLoaded(ClientLevel level, LevelChunk chunk) {
        if (!syncEnabled || level == null || level != activeLevel || chunk == null) {
            return;
        }
        long packed = chunk.getPos().pack();
        if (seenChunkKeys.contains(packed)) {
            return;
        }
        if (seenChunkKeys.size() < MAX_TRACKED_CHUNK_KEYS) {
            seenChunkKeys.add(packed);
        }

        chunksScanned++;
        long hash = ChunkFingerprinter.fingerprint(chunk);
        if (hash == 0L || hash == ChunkFingerprinter.INVALID_OR_LOW_ENTROPY) {
            return;
        }

        significantChunksFound++;
        GraffitiProtocol.ChunkFingerprint fp = new GraffitiProtocol.ChunkFingerprint(
                chunk.getPos().x(), chunk.getPos().z(), hash);
        // Сохраняем скользящее окно отпечатков уровня для повторной отправки WorldContext при апгрейде ID.
        if (recentFingerprints.size() >= config.getMaxFingerprintsPerMessage()) {
            recentFingerprints.pollFirst();
        }
        recentFingerprints.addLast(fp);

        // Ограничиваем буфер ожидания, если игрок долго летит до аутентификации.
        if (pendingFingerprints.size() >= 512) {
            pendingFingerprints.pollFirst();
        }
        pendingFingerprints.addLast(fp);
    }

    private void onExternalWorldIdReceived(ExternalWorldIdCodec.ParsedExternalId parsed) {
        if (!syncEnabled || activeLevel == null) {
            return;
        }
        int newPriority = sourcePriority(parsed.source());
        int currentPriority = currentExternalWorldId.isEmpty() ? 0 : currentExternalSourcePriority;

        // Никогда не понижаем приоритет и игнорируем дубликат; но позволяем апгрейд
        // на более приоритетный канал (например, worldinfo -> xaero), если пакет пришёл после debounce.
        if (!currentExternalWorldId.isEmpty()) {
            if (Objects.equals(currentExternalWorldId, parsed.canonicalId())) {
                return;
            }
            if (newPriority <= currentPriority) {
                return;
            }
        }

        currentExternalWorldId = parsed.canonicalId();
        currentExternalWorldSource = parsed.source().name();
        currentExternalSourcePriority = newPriority;
        LOGGER.debug("Received external world_id={} (source={})", currentExternalWorldId, currentExternalWorldSource);

        // Если контекст уже был отправлен без externalWorldId или с менее приоритетным ID — обновляем его.
        if (worldContextSentForLevel) {
            worldContextPending = true;
            worldContextReadyAtMs = System.currentTimeMillis();
        }
    }

    private static int sourcePriority(ExternalWorldIdCodec.Source source) {
        return switch (source) {
            case XAERO_MINIMAP -> 3;
            case XAERO_WORLDMAP -> 2;
            case WORLDINFO_WORLD_ID -> 1;
        };
    }

    private void onClientTick(Minecraft client) {
        if (client.level != null && activeLevel != client.level) {
            evaluateTarget(client, client.getConnection());
            if (syncEnabled) {
                activateLevel(client, client.level, activeConnection, true);
            }
        }
        if (!syncEnabled && syncDisabledKind == SyncDisabledKind.NO_ROOM_CODE
                && client.player != null && !rawAddress.isEmpty()
                && config.consumeLegacyCodeChatNotice(rawAddress)) {
            client.player.sendSystemMessage(Component.translatable(
                    "graffiti.chat.legacy_code_removed",
                    ServerAddressUtil.normalizeForDisplay(rawAddress))
                    .withStyle(ChatFormatting.YELLOW));
        }
        if (!syncEnabled || activeLevel == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!wsClient.isAuthenticated()) {
            maybeAutoReconnect(client, now);
            return;
        }
        if (worldContextPending
                && now >= worldContextReadyAtMs
                && now - lastWorldContextSentMs >= config.getContextRateLimitMs()) {
            List<GraffitiProtocol.ChunkFingerprint> batch = pollFingerprintBatch();
            int newlySent = batch.size();
            if (batch.isEmpty() && !recentFingerprints.isEmpty()) {
                batch = new ArrayList<>(recentFingerprints);
            }
            if (wsClient.sendWorldContext(
                    rawAddress,
                    currentDimId,
                    currentDimTypeId,
                    currentBiomeZoomSeed,
                    currentExternalWorldId,
                    currentViaLogin,
                    batch)) {
                worldContextPending = false;
                worldContextSentForLevel = true;
                lastWorldContextSentMs = now;
                lastFingerprintsSentMs = now;
                fingerprintsSent += newlySent;
            }
            return;
        }

        if (worldContextSentForLevel
                && latestContextAck != null
                && !pendingFingerprints.isEmpty()
                && now >= fingerprintCooldownUntilMs
                && now - lastFingerprintsSentMs >= FINGERPRINT_BATCH_INTERVAL_MS) {
            List<GraffitiProtocol.ChunkFingerprint> batch = pollFingerprintBatch();
            if (!batch.isEmpty() && wsClient.sendChunkFingerprints(currentDimId, batch)) {
                lastFingerprintsSentMs = now;
                fingerprintsSent += batch.size();
            }
        }

        if (latestContextAck != null && client.player != null && now >= subscribeCooldownUntilMs) {
            ChunkPos playerChunk = client.player.chunkPosition();
            if (shouldUpdateSubscription(playerChunk)) {
                int r = config.getSubscribeRadiusChunks();
                if (wsClient.sendSubscribe(
                        playerChunk.x() - r,
                        playerChunk.x() + r,
                        playerChunk.z() - r,
                        playerChunk.z() + r)) {
                    lastSubscribedCenter = playerChunk;
                }
            }
        }
    }

    /**
     * Принудительное переподключение к Go-серверу по команде игрока (/graffiti reconnect).
     */
    public String requestReconnect(Minecraft client) {
        evaluateTarget(client, client.getConnection());
        if (!syncEnabled || resolvedTarget == null) {
            return disabledReason;
        }
        if (client.level != null && activeLevel != client.level) {
            activateLevel(client, client.level, client.getConnection(), true);
        }
        explicitReconnectPending = true;
        shownAuthErrorForCurrentMcServer = false;
        wsClient.disconnect(GraffitiText.tr("graffiti.ws.disconnect.reconnect"));
        reconnectAttemptCount = 0;
        nextReconnectAtMs = 0L;
        connectionAttemptedForCurrentMcServer = true;
        wsClient.connect(client, resolvedTarget, true);
        if (activeLevel != null) {
            worldContextPending = true;
            worldContextReadyAtMs = System.currentTimeMillis();
        }
        return GraffitiText.tr("graffiti.chat.reconnect_started", resolvedTarget.displayTarget());
    }

    /** Привязывает приглашение вида CODE-FINGERPRINT к текущему сетевому MC-серверу и сразу подключается. */
    public String setRoomCodeForCurrentServer(Minecraft client, String rawCode) {
        evaluateTarget(client, client.getConnection());
        if (rawAddress == null || rawAddress.isBlank()
                || syncDisabledKind == SyncDisabledKind.SINGLEPLAYER
                || syncDisabledKind == SyncDisabledKind.REALMS
                || syncDisabledKind == SyncDisabledKind.LAN
                || syncDisabledKind == SyncDisabledKind.NO_SERVER_DATA
                || syncDisabledKind == SyncDisabledKind.NOT_CONNECTED
                || syncDisabledKind == SyncDisabledKind.DISCONNECTED) {
            throw new IllegalStateException(GraffitiText.tr("graffiti.cmd.code.multiplayer_required"));
        }
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawAddress);
        if (resolvedTarget != null && !resolvedTarget.pinKey().isEmpty()) {
            wsClient.clearCachedSession(resolvedTarget.pinKey());
        }
        String newPin = config.roomPinKey(GraffitiE2E.parseInviteCode(rawCode).roomCode());
        if (!newPin.isEmpty()) {
            wsClient.clearCachedSession(newPin);
        }
        String invite = config.setRoomCodeForServer(normAddr, rawCode);
        requestReconnect(client);
        return invite;
    }

    /** Отвязывает код узла от текущего сетевого MC-сервера и отключает синхронизацию. */
    public boolean clearRoomCodeForCurrentServer(Minecraft client) {
        evaluateTarget(client, client.getConnection());
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawAddress);
        if (normAddr.isEmpty()) {
            return false;
        }
        if (resolvedTarget != null && !resolvedTarget.pinKey().isEmpty()) {
            wsClient.clearCachedSession(resolvedTarget.pinKey());
        }
        boolean removed = config.clearRoomCodeForServer(normAddr);
        wsClient.disconnect(GraffitiText.tr("graffiti.ws.disconnect.reconnect"));
        connectionAttemptedForCurrentMcServer = false;
        resetLevelState();
        evaluateTarget(client, client.getConnection());
        return removed;
    }

    public boolean isRelayInviteTargetForCurrentServer(Minecraft client) {
        evaluateTarget(client, client.getConnection());
        return resolvedTarget != null && resolvedTarget.kind() == GraffitiConfig.TargetKind.RELAY_ROOM;
    }

    /** Сбрасывает закреплённый ключ Ed25519 для прямого сервера и переподключается. */
    public boolean trustHostKeyForCurrentServer(Minecraft client) {
        evaluateTarget(client, client.getConnection());
        if (resolvedTarget == null || resolvedTarget.pinKey().isEmpty()) {
            return false;
        }
        if (resolvedTarget.kind() == GraffitiConfig.TargetKind.RELAY_ROOM) {
            return false;
        }
        wsClient.clearCachedSession(resolvedTarget.pinKey());
        boolean cleared = config.clearPinnedNodeKey(resolvedTarget.pinKey());
        requestReconnect(client);
        return cleared;
    }

    /** Переподключается после /graffiti reload с актуальными настройками релея и кодов. */
    public void onConfigReloaded(Minecraft client) {
        evaluateTarget(client, client.getConnection());
        if (!syncEnabled || resolvedTarget == null) {
            if (wsClient.getState() != GraffitiWsClient.ConnectionState.DISCONNECTED) {
                wsClient.disconnect(disabledReason);
            }
            return;
        }
        requestReconnect(client);
    }

    private void maybeAutoReconnect(Minecraft client, long now) {
        if (!config.isAutoConnect()
                || !connectionAttemptedForCurrentMcServer
                || resolvedTarget == null
                || !wsClient.isAutoReconnectEligible()) {
            return;
        }
        GraffitiWsClient.ConnectionState wsState = wsClient.getState();
        if (wsState != GraffitiWsClient.ConnectionState.DISCONNECTED
                && wsState != GraffitiWsClient.ConnectionState.ERROR) {
            return;
        }
        if (nextReconnectAtMs <= 0L) {
            scheduleNextReconnect(now);
            return;
        }
        if (now < nextReconnectAtMs) {
            return;
        }
        reconnectAttemptCount++;
        nextReconnectAtMs = 0L;
        LOGGER.info("Attempting automatic reconnect to Graffiti target #{} ({})",
                reconnectAttemptCount, resolvedTarget.displayTarget());
        wsClient.connect(client, resolvedTarget, false);
    }

    private void scheduleNextReconnect(long now) {
        int exp = Math.min(4, reconnectAttemptCount);
        long delayMs = Math.min(MAX_RECONNECT_DELAY_MS, INITIAL_RECONNECT_DELAY_MS << exp);
        nextReconnectAtMs = now + delayMs;
    }

    /**
     * Возвращает причину отключения синхронизации (одиночная/Realms/LAN), если она отключена.
     */
    public Optional<String> getSyncDisabledReason() {
        return syncEnabled ? Optional.empty() : Optional.of(disabledReason);
    }

    /**
     * Проверяет, готов ли клиент к созданию нового граффити (активна сеть, WS авторизован, получен ContextAck).
     */
    public Optional<String> getDrawingUnavailableReason() {
        if (!syncEnabled) {
            return Optional.of(disabledReason);
        }
        if (!wsClient.isAuthenticated()) {
            return Optional.of(GraffitiText.tr("graffiti.sync.not_authenticated", wsClient.getLastStatusMessage()));
        }
        if (latestContextAck == null) {
            if (lastServerErrorCode == 4) {
                return Optional.of(GraffitiText.tr("graffiti.sync.server_not_configured"));
            }
            if (lastServerErrorCode == 3) {
                return Optional.of(GraffitiText.tr("graffiti.sync.not_whitelisted"));
            }
            return Optional.of(GraffitiText.tr("graffiti.sync.context_pending"));
        }
        return Optional.empty();
    }

    public int getLastServerErrorCode() {
        return lastServerErrorCode;
    }

    public String getLastServerErrorRawMessage() {
        return lastServerErrorRawMessage;
    }

    public DiagnosticSnapshot snapshot() {
        String playerName = wsClient.getAuthenticatedUsername();
        UUID playerUuid = wsClient.getAuthenticatedUuid();
        boolean hasMcToken = false;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getUser() != null) {
                if (playerName == null || playerName.isBlank()) {
                    playerName = mc.getUser().getName();
                }
                if (playerUuid == null) {
                    playerUuid = mc.getUser().getProfileId();
                }
                String accessToken = mc.getUser().getAccessToken();
                hasMcToken = accessToken != null && !accessToken.isBlank();
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        long reconnectDelayMs = nextReconnectAtMs > now ? (nextReconnectAtMs - now) : 0L;
        String normAddr = ServerAddressUtil.normalizeForDisplay(rawAddress);
        String roomCode = wsClient.getActiveRoomCode();
        if (roomCode == null || roomCode.isBlank()) {
            String configuredCode = config.getRoomCodeForServer(normAddr);
            if (configuredCode != null) {
                roomCode = configuredCode;
            }
        }

        String nodeId = wsClient.getConnectedNodeId();
        if (nodeId == null || nodeId.isBlank()) {
            nodeId = wsClient.getMismatchNodeId();
        }
        return new DiagnosticSnapshot(
                syncEnabled,
                syncDisabledKind,
                disabledReason,
                rawAddress,
                normAddr,
                roomCode == null ? "" : roomCode,
                wsClient.getConnectedNodeName(),
                nodeId == null ? "" : nodeId,
                wsClient.getState(),
                wsClient.getFailureKind(),
                wsClient.getLastStatusMessage(),
                isAuthenticatedAdmin(),
                latestContextAck,
                currentDimId,
                currentDimTypeId,
                currentBiomeZoomSeed,
                currentExternalWorldId,
                currentExternalWorldSource,
                currentViaLogin,
                chunksScanned,
                significantChunksFound,
                fingerprintsSent,
                pendingFingerprints.size(),
                worldContextPending,
                worldContextSentForLevel,
                lastSubscribedCenter,
                lastServerError,
                lastServerErrorCode,
                lastServerErrorRawMessage,
                clientModVersion,
                playerName == null ? "" : playerName,
                playerUuid,
                hasMcToken,
                config.isAutoConnect(),
                wsClient.isAutoReconnectEligible(),
                reconnectAttemptCount,
                reconnectDelayMs);
    }

    private void evaluateTarget(Minecraft client, ClientPacketListener connection) {
        if (client.isLocalServer() || client.hasSingleplayerServer() || client.getSingleplayerServer() != null) {
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.SINGLEPLAYER;
            disabledReason = GraffitiText.tr("graffiti.sync.singleplayer");
            rawAddress = "";
            return;
        }

        ClientPacketListener effectiveConnection = connection != null ? connection : activeConnection;
        ServerData data = effectiveConnection != null ? effectiveConnection.getServerData() : client.getCurrentServer();
        if (data == null) {
            data = client.getCurrentServer();
        }
        if (data == null) {
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.NO_SERVER_DATA;
            disabledReason = GraffitiText.tr("graffiti.sync.no_server_data");
            rawAddress = "";
            return;
        }
        if (data.isRealm()) {
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.REALMS;
            disabledReason = GraffitiText.tr("graffiti.sync.realms");
            rawAddress = data.ip != null ? data.ip : "";
            return;
        }
        if (data.isLan()) {
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.LAN;
            disabledReason = GraffitiText.tr("graffiti.sync.lan");
            rawAddress = data.ip != null ? data.ip : "";
            return;
        }
        if (data.ip == null || data.ip.isBlank()) {
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.EMPTY_ADDRESS;
            disabledReason = GraffitiText.tr("graffiti.sync.empty_address");
            rawAddress = "";
            resolvedTarget = null;
            return;
        }

        String raw = data.ip.trim();
        String norm = ServerAddressUtil.normalizeForDisplay(raw);
        try {
            GraffitiConfig.ConnectionTarget target = config.resolveTarget(norm);
            resolvedTarget = target;
            if (target.kind() == GraffitiConfig.TargetKind.UNCONFIGURED) {
                syncEnabled = false;
                syncDisabledKind = SyncDisabledKind.NO_ROOM_CODE;
                disabledReason = config.hasClearedLegacyCodeForServer(norm)
                        ? GraffitiText.tr("graffiti.sync.legacy_code_removed")
                        : GraffitiText.tr("graffiti.sync.no_room_code");
                rawAddress = raw;
                return;
            }
        } catch (IllegalArgumentException e) {
            syncEnabled = false;
            syncDisabledKind = SyncDisabledKind.NONE;
            disabledReason = e.getMessage();
            rawAddress = raw;
            resolvedTarget = null;
            return;
        }

        syncEnabled = true;
        syncDisabledKind = SyncDisabledKind.NONE;
        disabledReason = "";
        rawAddress = raw;
    }

    private void maybeQueryWorldInfo(Minecraft client) {
        if (!syncEnabled || !worldInfoPayloadRegisteredByUs || client.getConnection() == null) {
            return;
        }
        if (ClientPlayNetworking.canSend(WorldInfoQueryPayload.CHANNEL_ID)) {
            ClientPlayNetworking.send(new WorldInfoQueryPayload(ExternalWorldIdCodec.WORLDINFO_QUERY_PACKET));
        }
    }

    private List<GraffitiProtocol.ChunkFingerprint> pollFingerprintBatch() {
        int limit = config.getMaxFingerprintsPerMessage();
        List<GraffitiProtocol.ChunkFingerprint> batch = new ArrayList<>(Math.min(limit, pendingFingerprints.size()));
        while (batch.size() < limit && !pendingFingerprints.isEmpty()) {
            batch.add(pendingFingerprints.pollFirst());
        }
        return batch;
    }

    private boolean shouldUpdateSubscription(ChunkPos current) {
        if (lastSubscribedCenter == null) {
            return true;
        }
        int dx = Math.abs(current.x() - lastSubscribedCenter.x());
        int dz = Math.abs(current.z() - lastSubscribedCenter.z());
        return dx >= SUBSCRIBE_MOVE_THRESHOLD_CHUNKS || dz >= SUBSCRIBE_MOVE_THRESHOLD_CHUNKS;
    }

    private void resetLevelState() {
        activeLevel = null;
        currentDimId = "";
        currentDimTypeId = "";
        currentBiomeZoomSeed = 0L;
        currentExternalWorldId = "";
        currentExternalWorldSource = "";
        currentExternalSourcePriority = 0;
        worldContextPending = false;
        worldContextSentForLevel = false;
        worldContextReadyAtMs = 0L;
        fingerprintCooldownUntilMs = 0L;
        subscribeCooldownUntilMs = 0L;
        seenChunkKeys.clear();
        pendingFingerprints.clear();
        recentFingerprints.clear();
        chunksScanned = 0;
        significantChunksFound = 0;
        fingerprintsSent = 0;
        latestContextAck = null;
        lastServerError = "";
        lastServerErrorCode = 0;
        lastServerErrorRawMessage = "";
        lastSubscribedCenter = null;
        pendingAdminRequestIds.clear();
        pendingEditRequestIds.clear();
        pendingDeleteRequestIds.clear();
        knownWhitelistNames.clear();
        knownMirrors.clear();
        worldStore.clearAll();
        triggerRenderResetHooks();
    }

    private void triggerRenderResetHooks() {
        for (Runnable hook : renderResetHooks) {
            try {
                hook.run();
            } catch (Exception e) {
                LOGGER.warn("Error resetting render state: {}", e.getMessage());
            }
        }
    }

    private static void runOnClientThread(Runnable task) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.isSameThread()) {
            task.run();
        } else {
            mc.execute(task);
        }
    }

    // --- Колбэки GraffitiWsClient.Listener (вызываются из потока WebSocket) ---

    @Override
    public void onAuthenticated(UUID uuid, String username, long expiresAtUnixMs, long maxValidUntilUnixMs, boolean isAdmin) {
        runOnClientThread(() -> {
            lastServerError = "";
            lastServerErrorCode = 0;
            lastServerErrorRawMessage = "";
            adminRole = isAdmin;
            reconnectAttemptCount = 0;
            nextReconnectAtMs = 0L;
            if (syncEnabled && activeLevel != null) {
                worldContextPending = true;
                worldContextReadyAtMs = System.currentTimeMillis();
            }
        });
    }

    @Override
    public void onRoleUpdated(boolean isAdmin) {
        runOnClientThread(() -> {
            adminRole = isAdmin;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                Component msg = isAdmin
                        ? Component.translatable("graffiti.chat.admin_granted").withStyle(ChatFormatting.GREEN)
                        : Component.translatable("graffiti.chat.admin_revoked").withStyle(ChatFormatting.YELLOW);
                mc.player.sendSystemMessage(msg);
            }
        });
    }

    @Override
    public void onContextAck(GraffitiProtocol.ContextAck ack) {
        runOnClientThread(() -> {
            GraffitiProtocol.ContextAck prev = latestContextAck;
            latestContextAck = ack;
            lastServerError = "";
            lastServerErrorCode = 0;
            lastServerErrorRawMessage = "";
            explicitReconnectPending = false;
            // Каждый ContextAck — повод переподписаться: старый сервер сбрасывает подписку на любой WorldContext,
            // и без новой Subscribe рисунки других игроков (и подтверждение своих) не приходили до перезахода.
            lastSubscribedCenter = null;
            if (prev == null || prev.backendId() != ack.backendId() || !Objects.equals(prev.dimId(), ack.dimId())) {
                worldStore.clearServerAndPending();
                triggerRenderResetHooks();
                LOGGER.info("Context resolved: server='{}' (#{}), backend='{}' (#{}), dim='{}', method={}",
                        ack.serverName(), ack.serverId(), ack.backendName(), ack.backendId(), ack.dimId(), ack.method());
            }
        });
    }

    @Override
    public void onServerError(int requestId, int code, String message) {
        runOnClientThread(() -> {
            if (requestId > 0) {
                worldStore.removePendingUpload(requestId);
            }
            String safeMsg = message == null ? "" : message;
            Long failedDelete = requestId > 0 ? pendingDeleteRequestIds.remove(requestId) : null;
            if (failedDelete != null) {
                worldStore.setHiddenTarget(null);
            }
            Long failedEdit = requestId > 0 ? pendingEditRequestIds.remove(requestId) : null;
            if (failedEdit != null) {
                // Правка не принята — возвращаем прежнюю версию рисунка на место.
                worldStore.setHiddenTarget(null);
                String key = switch (code) {
                    case 1 -> "graffiti.chat.edit.unsupported";
                    case 10 -> "graffiti.chat.edit.forbidden";
                    case 11 -> "graffiti.chat.edit.not_found";
                    default -> null;
                };
                if (key != null) {
                    sendSystemChat(Component.translatable(key).withStyle(ChatFormatting.RED));
                    return;
                }
            }
            boolean isAdminRequest = requestId > 0 && pendingAdminRequestIds.remove(requestId);

            if (code == 4 && latestContextAck != null) {
                latestContextAck = null;
                lastSubscribedCenter = null;
                worldStore.clearAll();
                triggerRenderResetHooks();
            }

            if (isAdminRequest) {
                sendSystemChat(formatPlayerError(code, safeMsg).withStyle(ChatFormatting.RED));
                return;
            }

            lastServerError = "[" + code + "] " + safeMsg;
            lastServerErrorCode = code;
            lastServerErrorRawMessage = safeMsg;

            // Код 6 (ErrRateLimited) на фоновые отпечатки/контекст/подписку обрабатываем тихим cooldown без спама в чат.
            if (code == 6 && (safeMsg.contains("fingerprint") || safeMsg.contains("WorldContext") || safeMsg.contains("subscribe"))) {
                long until = System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS;
                if (safeMsg.contains("subscribe")) {
                    subscribeCooldownUntilMs = until;
                } else {
                    fingerprintCooldownUntilMs = until;
                }
                LOGGER.debug("Server rate-limited background sync [{}]: {}", code, safeMsg);
                return;
            }

            // На обычных серверах без Graffiti не спамим ошибкой при пассивном автовходе;
            // показываем её только при явном /graffiti reconnect (а в UI/статусе она всегда видна).
            if (code == 4 && !explicitReconnectPending) {
                LOGGER.info("Server '{}' is not configured for Graffiti sync: {}", rawAddress, safeMsg);
                return;
            }

            if ((code == 2 || code == 3 || code == 12 || code == 13 || code == 14) && !explicitReconnectPending) {
                if (shownAuthErrorForCurrentMcServer) {
                    return;
                }
                shownAuthErrorForCurrentMcServer = true;
            }
            explicitReconnectPending = false;

            sendSystemChat(formatPlayerError(code, safeMsg).withStyle(ChatFormatting.RED));
        });
    }

    public static net.minecraft.network.chat.MutableComponent formatPlayerError(int code, String rawMessage) {
        String msg = rawMessage == null ? "" : rawMessage;
        return switch (code) {
            case 1 -> Component.translatable("graffiti.chat.error.bad_protocol");
            case 2 -> Component.translatable("graffiti.chat.error.unauthorized");
            case 3 -> Component.translatable("graffiti.chat.error.not_whitelisted");
            case 4 -> Component.translatable("graffiti.chat.error.unknown_server");
            case 5 -> Component.translatable("graffiti.chat.error.no_world_context");
            case 6 -> Component.translatable("graffiti.chat.error.rate_limited");
            case 7 -> {
                if (msg.contains("per-surface")) {
                    yield Component.translatable("graffiti.chat.error.limit_surface");
                }
                if (msg.contains("drawing limit")) {
                    yield Component.translatable("graffiti.chat.error.limit_drawings");
                }
                if (msg.contains("texel")) {
                    yield Component.translatable("graffiti.chat.error.limit_texels");
                }
                yield Component.translatable("graffiti.chat.error.limit_exceeded");
            }
            case 8 -> {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("username")) {
                    yield Component.translatable("graffiti.chat.error.invalid_username");
                }
                if (lower.contains("already bound")) {
                    yield Component.translatable("graffiti.chat.error.mirror_conflict");
                }
                if (lower.contains("mirror") || lower.contains("address") || lower.contains("server")) {
                    yield Component.translatable("graffiti.chat.error.invalid_mirror");
                }
                yield Component.translatable("graffiti.chat.error.invalid_payload");
            }
            case 9 -> Component.translatable("graffiti.chat.error.internal");
            case 10 -> Component.translatable("graffiti.chat.error.forbidden");
            case 11 -> {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("mojang")) {
                    yield Component.translatable("graffiti.chat.error.player_not_found_mojang");
                }
                if (lower.contains("whitelist")) {
                    yield Component.translatable("graffiti.chat.error.player_not_in_whitelist");
                }
                if (lower.contains("logical server") || lower.contains("mirror")) {
                    yield Component.translatable("graffiti.chat.error.mirror_server_not_found");
                }
                yield Component.translatable("graffiti.chat.error.not_found");
            }
            case 12 -> Component.translatable("graffiti.chat.error.unknown_room_code");
            case 13 -> Component.translatable("graffiti.chat.error.host_offline");
            case 14 -> Component.translatable("graffiti.chat.error.node_busy");
            default -> Component.translatable("graffiti.chat.error.generic", GraffitiE2E.sanitizeDisplayText(msg));
        };
    }

    @Override
    public void onDisconnected(String reason) {
        runOnClientThread(() -> {
            latestContextAck = null;
            lastSubscribedCenter = null;
            adminRole = false;
            pendingAdminRequestIds.clear();
            pendingEditRequestIds.clear();
            pendingDeleteRequestIds.clear();
            knownWhitelistNames.clear();
            knownMirrors.clear();
            worldStore.clearServerAndPending();
            if (syncEnabled && activeLevel != null && wsClient.isAutoReconnectEligible()) {
                scheduleNextReconnect(System.currentTimeMillis());
            }
        });
    }

    @Override
    public void onCreateAck(int requestId, GraffitiProtocol.CreateAck ack) {
        runOnClientThread(() -> worldStore.markUploadAcked(requestId, ack.drawingId(), ack.seq()));
    }

    @Override
    public void onRestoreAck(int requestId, GraffitiProtocol.RestoreAck ack) {
        runOnClientThread(() -> {
            pendingAdminRequestIds.remove(requestId);
            if (ack.action() != GraffitiProtocol.RESTORE_ACTION_LIST) {
                sendSystemChat(Component.translatable("graffiti.chat.restore.done", ack.drawingId(), ack.layers())
                        .withStyle(ChatFormatting.GREEN));
                return;
            }
            if (ack.entries().isEmpty()) {
                sendSystemChat(Component.translatable("graffiti.chat.restore.empty").withStyle(ChatFormatting.YELLOW));
                return;
            }
            sendSystemChat(Component.translatable("graffiti.chat.restore.header", ack.entries().size())
                    .withStyle(ChatFormatting.GOLD));
            long now = System.currentTimeMillis();
            for (GraffitiProtocol.DeletedEntry e : ack.entries()) {
                if (e.drawingId() <= 0L) {
                    continue;
                }
                String safeAuthor = GraffitiE2E.sanitizeDisplayText(e.authorName());
                String safeDeletedBy = GraffitiE2E.sanitizeDisplayText(e.deletedByName());
                String command = "/graffiti restore " + e.drawingId();
                Component button = Component.translatable("graffiti.chat.restore.button")
                        .withStyle(style -> style
                                .withColor(ChatFormatting.GREEN)
                                .withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand(command))
                                .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(
                                        Component.translatable("graffiti.chat.restore.button_hover", e.drawingId()))));
                sendSystemChat(Component.translatable("graffiti.chat.restore.entry",
                                e.drawingId(), safeAuthor, safeDeletedBy, formatAgo(now - e.deletedAtMs()),
                                e.centerX(), e.centerY(), e.centerZ(), e.sizeX(), e.sizeY(), e.sizeZ())
                        .withStyle(ChatFormatting.GRAY)
                        .append(" ")
                        .append(button));
            }
        });
    }

    /** «5 мин», «2 ч», «3 д» — сколько прошло с удаления. */
    static Component formatAgo(long ms) {
        long minutes = Math.max(0L, ms / 60000L);
        if (minutes < 60) {
            return Component.translatable("graffiti.chat.restore.ago_min", Math.max(1L, minutes));
        }
        long hours = minutes / 60;
        if (hours < 48) {
            return Component.translatable("graffiti.chat.restore.ago_hour", hours);
        }
        return Component.translatable("graffiti.chat.restore.ago_day", hours / 24);
    }

    @Override
    public void onEditAck(int requestId, GraffitiProtocol.EditAck ack) {
        // drawingId не привязываем: следом придёт DeletePush старой версии, и он не должен снять новую (pending).
        // Pending снимется по seq, когда придёт UpdatePush с новыми слоями.
        runOnClientThread(() -> {
            pendingEditRequestIds.remove(requestId);
            worldStore.markUploadAcked(requestId, -1L, ack.seq());
        });
    }

    @Override
    public void onSnapshot(GraffitiProtocol.SnapshotBatch batch) {
        runOnClientThread(() -> worldStore.applySnapshotBatch(batch));
    }

    @Override
    public void onUpdatePush(List<GraffitiProtocol.WireLayer> layers) {
        runOnClientThread(() -> worldStore.applyUpdatePush(layers));
    }

    @Override
    public void onDeleteAck(int requestId, long drawingId) {
        runOnClientThread(() -> {
            if (requestId > 0) {
                pendingDeleteRequestIds.remove(requestId);
            }
            worldStore.removeServerDrawing(drawingId);
        });
    }

    @Override
    public void onDeletePush(long drawingId) {
        runOnClientThread(() -> worldStore.removeServerDrawing(drawingId));
    }

    @Override
    public void onWhitelistAck(int requestId, GraffitiProtocol.WhitelistAck ack) {
        runOnClientThread(() -> {
            pendingAdminRequestIds.remove(requestId);
            switch (ack.action()) {
                case GraffitiProtocol.ADMIN_ACTION_ADD -> {
                    String safeTarget = GraffitiE2E.sanitizeDisplayText(ack.targetName());
                    upsertKnownWhitelistName(safeTarget);
                    String key = ack.changed()
                            ? "graffiti.chat.whitelist.added"
                            : "graffiti.chat.whitelist.already_present";
                    ChatFormatting color = ack.changed() ? ChatFormatting.GREEN : ChatFormatting.YELLOW;
                    sendSystemChat(Component.translatable(key, safeTarget).withStyle(color));
                }
                case GraffitiProtocol.ADMIN_ACTION_REMOVE -> {
                    String safeTarget = GraffitiE2E.sanitizeDisplayText(ack.targetName());
                    removeKnownWhitelistName(safeTarget);
                    Component msg = ack.kickedClients() > 0
                            ? Component.translatable("graffiti.chat.whitelist.removed_kicked",
                            safeTarget, ack.kickedClients())
                            : Component.translatable("graffiti.chat.whitelist.removed", safeTarget);
                    sendSystemChat(msg.copy().withStyle(ChatFormatting.YELLOW));
                }
                case GraffitiProtocol.ADMIN_ACTION_LIST -> {
                    List<String> names = new ArrayList<>(ack.entries().size());
                    for (GraffitiProtocol.WhitelistEntry entry : ack.entries()) {
                        String safeEntry = GraffitiE2E.sanitizeDisplayText(entry.name());
                        if (!safeEntry.isBlank()) {
                            names.add(safeEntry);
                        }
                    }
                    names.sort(String.CASE_INSENSITIVE_ORDER);
                    synchronized (knownWhitelistNames) {
                        knownWhitelistNames.clear();
                        knownWhitelistNames.addAll(names);
                    }
                    sendSystemChat(Component.translatable("graffiti.chat.whitelist.list_header", names.size())
                            .withStyle(ChatFormatting.AQUA));
                    if (names.isEmpty()) {
                        sendSystemChat(Component.translatable("graffiti.chat.whitelist.list_empty")
                                .withStyle(ChatFormatting.GRAY));
                    } else {
                        sendSystemChat(Component.literal(String.join(", ", names)).withStyle(ChatFormatting.WHITE));
                    }
                }
                default -> {
                }
            }
        });
    }

    @Override
    public void onMirrorAck(int requestId, GraffitiProtocol.MirrorAck ack) {
        runOnClientThread(() -> {
            pendingAdminRequestIds.remove(requestId);
            synchronized (knownMirrors) {
                knownMirrors.clear();
                for (GraffitiProtocol.MirrorServer srv : ack.servers()) {
                    knownMirrors.put(GraffitiE2E.sanitizeDisplayText(srv.name()), sanitizeList(srv.addresses()));
                }
            }

            if (ack.action() == GraffitiProtocol.ADMIN_ACTION_ADD
                    && ack.changed()
                    && syncEnabled
                    && activeLevel != null
                    && wsClient.isAuthenticated()
                    && latestContextAck == null) {
                lastServerError = "";
                lastServerErrorCode = 0;
                lastServerErrorRawMessage = "";
                worldContextPending = true;
                worldContextReadyAtMs = System.currentTimeMillis();
            }

            String safeServer = GraffitiE2E.sanitizeDisplayText(ack.targetServer());
            List<String> safeAddrs = sanitizeList(ack.addresses());
            switch (ack.action()) {
                case GraffitiProtocol.ADMIN_ACTION_ADD -> {
                    if (ack.changed()) {
                        sendSystemChat(Component.translatable("graffiti.chat.mirror.added",
                                safeServer, String.join(", ", safeAddrs))
                                .withStyle(ChatFormatting.GREEN));
                    } else {
                        sendSystemChat(Component.translatable("graffiti.chat.mirror.already_present",
                                safeServer)
                                .withStyle(ChatFormatting.YELLOW));
                    }
                }
                case GraffitiProtocol.ADMIN_ACTION_REMOVE -> {
                    if (!ack.changed()) {
                        sendSystemChat(Component.translatable("graffiti.chat.mirror.none_removed",
                                safeServer)
                                .withStyle(ChatFormatting.YELLOW));
                    } else {
                        String joined = String.join(", ", safeAddrs);
                        Component msg = ack.affectedClients() > 0
                                ? Component.translatable("graffiti.chat.mirror.removed_invalidated",
                                safeServer, joined, ack.affectedClients())
                                : Component.translatable("graffiti.chat.mirror.removed",
                                safeServer, joined);
                        sendSystemChat(msg.copy().withStyle(ChatFormatting.YELLOW));
                    }
                }
                case GraffitiProtocol.ADMIN_ACTION_LIST -> {
                    sendSystemChat(Component.translatable("graffiti.chat.mirror.list_header", ack.servers().size())
                            .withStyle(ChatFormatting.AQUA));
                    if (ack.servers().isEmpty()) {
                        sendSystemChat(Component.translatable("graffiti.chat.mirror.list_empty")
                                .withStyle(ChatFormatting.GRAY));
                    } else {
                        for (GraffitiProtocol.MirrorServer srv : ack.servers()) {
                            sendSystemChat(Component.literal(" - " + GraffitiE2E.sanitizeDisplayText(srv.name()) + ": ")
                                    .withStyle(ChatFormatting.GREEN)
                                    .append(Component.literal(String.join(", ", sanitizeList(srv.addresses())))
                                            .withStyle(ChatFormatting.WHITE)));
                        }
                    }
                }
                default -> {
                }
            }
        });
    }

    private void upsertKnownWhitelistName(String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        synchronized (knownWhitelistNames) {
            knownWhitelistNames.removeIf(existing -> existing.equalsIgnoreCase(name));
            knownWhitelistNames.add(name);
        }
    }

    private void removeKnownWhitelistName(String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        synchronized (knownWhitelistNames) {
            knownWhitelistNames.removeIf(existing -> existing.equalsIgnoreCase(name));
        }
    }

    private static List<String> sanitizeList(List<String> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(items.size());
        for (String item : items) {
            out.add(GraffitiE2E.sanitizeDisplayText(item));
        }
        return out;
    }

    private static void sendSystemChat(Component component) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            mc.player.sendSystemMessage(component);
        }
    }
}
