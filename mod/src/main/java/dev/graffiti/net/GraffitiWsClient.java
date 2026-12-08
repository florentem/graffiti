package dev.graffiti.net;

import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.i18n.GraffitiText;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket-клиент подключения к Go-серверу Graffiti.
 * Управляет рукопожатием, Mojang-аутентификацией и переиспользованием in-memory токена сессии.
 */
public final class GraffitiWsClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("GraffitiWs");
    private static final long TOKEN_SAFETY_MARGIN_MS = 30_000L;
    private static final int MAX_OUTBOUND_QUEUE = 512;
    private static final int MAX_INBOUND_FRAME_BYTES = 2 * 1024 * 1024;

    /**
     * Абстракция Mojang-аутентификации (выделена для тестируемости).
     */
    public interface MojangAuthenticator {
        record SessionCredentials(UUID uuid, String username, String accessToken) {
        }

        SessionCredentials currentPlayer(Minecraft minecraft);

        void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) throws Exception;
    }

    /**
     * Обработчик событий от Go-сервера Graffiti.
     */
    public interface Listener {
        void onAuthenticated(UUID uuid, String username, long expiresAtUnixMs, long maxValidUntilUnixMs, boolean isAdmin);

        void onContextAck(GraffitiProtocol.ContextAck ack);

        void onServerError(int requestId, int code, String message);

        void onDisconnected(String reason);

        default void onCreateAck(int requestId, GraffitiProtocol.CreateAck ack) {
        }

        default void onEditAck(int requestId, GraffitiProtocol.EditAck ack) {
        }

        default void onRestoreAck(int requestId, GraffitiProtocol.RestoreAck ack) {
        }

        default void onSnapshot(GraffitiProtocol.SnapshotBatch batch) {
        }

        default void onUpdatePush(List<GraffitiProtocol.WireLayer> layers) {
        }

        default void onRoleUpdated(boolean isAdmin) {
        }

        default void onDeleteAck(int requestId, long drawingId) {
        }

        default void onDeletePush(long drawingId) {
        }

        default void onWhitelistAck(int requestId, GraffitiProtocol.WhitelistAck ack) {
        }

        default void onMirrorAck(int requestId, GraffitiProtocol.MirrorAck ack) {
        }
    }

    public enum ConnectionState {
        DISCONNECTED,
        CONNECTING,
        AUTHENTICATING,
        AUTHENTICATED,
        ERROR
    }

    public enum FailureKind {
        NONE,
        NO_ROOM_CODE,
        CONFIG_INVALID,
        AUTO_CONNECT_DISABLED,
        PROFILE_UNAVAILABLE,
        MISSING_MINECRAFT_TOKEN,
        MOJANG_AUTH_FAILED,
        CONNECT_FAILED,
        HOST_OFFLINE,
        UNKNOWN_ROOM_CODE,
        NODE_BUSY,
        HOST_KEY_MISMATCH,
        SERVER_ERROR,
        FRAME_ERROR,
        WEBSOCKET_ERROR,
        CLOSED_BY_SERVER
    }

    private record CachedSession(
            String targetPinKey,
            String nodePubKeyBase64,
            UUID uuid,
            String username,
            String token,
            long expiresAtUnixMs,
            long maxValidUntilUnixMs) {
        boolean isReusableFor(String pinKey, String nodePubKey, UUID targetUuid, long nowUnixMs) {
            return Objects.equals(pinKey, targetPinKey)
                    && nodePubKey != null
                    && !nodePubKey.isEmpty()
                    && Objects.equals(nodePubKey, nodePubKeyBase64)
                    && uuid.equals(targetUuid)
                    && token != null
                    && !token.isEmpty()
                    && nowUnixMs + TOKEN_SAFETY_MARGIN_MS < expiresAtUnixMs
                    && nowUnixMs + TOKEN_SAFETY_MARGIN_MS < maxValidUntilUnixMs;
        }
    }

    private final GraffitiConfig config;
    private final String clientModVersion;
    private final MojangAuthenticator authenticator;
    private final Listener listener;
    private final HttpClient httpClient;
    private final ScheduledExecutorService executor;
    private final ExecutorService mojangExecutor;
    private final AtomicInteger requestIdGen = new AtomicInteger(1);

    private final Object lock = new Object();
    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    private volatile FailureKind failureKind = FailureKind.NONE;
    private volatile boolean isAdmin = false;
    private volatile UUID authenticatedUuid;
    private volatile String authenticatedUsername = "";
    private volatile String connectedNodeName = "";
    private volatile String connectedNodeId = "";
    private volatile String activeRoomCode = "";
    private volatile String mismatchNodeId = "";
    private volatile String lastStatusMessage = GraffitiText.tr("graffiti.ws.status.disconnected");
    private volatile boolean autoReconnectEligible = true;
    private WebSocket activeSocket;
    private int connectionGeneration;
    private GraffitiConfig.ConnectionTarget currentTarget;
    private GraffitiE2E.ClientInitiator e2eInitiator;
    private GraffitiE2E.Session e2eSession;
    private int negotiatedProtocolVersion = GraffitiProtocol.PROTOCOL_VERSION;
    private boolean usedTokenAuthInAttempt;
    private boolean retriedAfterStaleToken;
    private final Map<String, CachedSession> cachedSessions = new HashMap<>();
    private MojangAuthenticator.SessionCredentials currentCredentials;
    private ScheduledFuture<?> pingTask;

    private volatile boolean pendingGracefulClose = false;
    private int pendingGracefulReqId = 0;
    private String pendingGracefulReason = "";
    private ScheduledFuture<?> gracefulCloseTimeoutTask;
    private CountDownLatch gracefulFlushLatch;
    private Runnable pendingConnectAfterGracefulClose;
    private int lastAckedCreateReqId = -1;

    private final Deque<byte[]> outboundQueue = new ArrayDeque<>();
    private boolean sendInFlight = false;

    /** Буфер фрагментированных входящих binary-сообщений WebSocket. */
    private final List<byte[]> partialBinaryChunks = new ArrayList<>();
    private int partialBinaryLength = 0;

    public GraffitiWsClient(
            GraffitiConfig config,
            String clientModVersion,
            MojangAuthenticator authenticator,
            Listener listener) {
        this.config = Objects.requireNonNull(config, "config");
        this.clientModVersion = Objects.requireNonNull(clientModVersion, "clientModVersion");
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "graffiti-ws");
            t.setDaemon(true);
            return t;
        });
        this.mojangExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "graffiti-mojang-auth");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.getConnectTimeoutMs()))
                .executor(this.executor)
                .build();
    }

    public void connect(Minecraft minecraft) {
        connect(minecraft, false);
    }

    /**
     * Запускает подключение к серверу (разрешая цель по умолчанию без адреса MC-сервера).
     */
    public void connect(Minecraft minecraft, boolean force) {
        GraffitiConfig.ConnectionTarget target;
        try {
            target = config.resolveTarget("");
        } catch (IllegalArgumentException e) {
            synchronized (lock) {
                failureKind = FailureKind.CONFIG_INVALID;
                state = ConnectionState.ERROR;
                lastStatusMessage = e.getMessage();
            }
            return;
        }
        connect(minecraft, target, force);
    }

    /**
     * Запускает подключение к конкретной цели (релей+код или прямой standalone URL).
     * При force=true игнорирует autoConnect=false (используется в /graffiti reconnect).
     */
    public void connect(Minecraft minecraft, GraffitiConfig.ConnectionTarget target, boolean force) {
        if (target == null || target.kind() == GraffitiConfig.TargetKind.UNCONFIGURED) {
            synchronized (lock) {
                if (pendingGracefulClose) {
                    return;
                }
                failureKind = FailureKind.NO_ROOM_CODE;
                state = ConnectionState.DISCONNECTED;
                activeRoomCode = "";
                connectedNodeName = "";
                connectedNodeId = "";
                lastStatusMessage = GraffitiText.tr("graffiti.ws.status.no_room_code");
            }
            return;
        }
        if (!force && !config.isAutoConnect()) {
            synchronized (lock) {
                if (pendingGracefulClose) {
                    return;
                }
                failureKind = FailureKind.AUTO_CONNECT_DISABLED;
                state = ConnectionState.DISCONNECTED;
                lastStatusMessage = GraffitiText.tr("graffiti.ws.status.autoconnect_disabled");
            }
            return;
        }

        MojangAuthenticator.SessionCredentials creds;
        try {
            creds = authenticator.currentPlayer(minecraft);
        } catch (Exception e) {
            synchronized (lock) {
                failureKind = FailureKind.PROFILE_UNAVAILABLE;
                state = ConnectionState.ERROR;
                lastStatusMessage = GraffitiText.tr("graffiti.ws.status.profile_failed", e.getMessage());
            }
            return;
        }

        synchronized (lock) {
            if (pendingGracefulClose) {
                pendingConnectAfterGracefulClose = () -> connect(minecraft, target, force);
                return;
            }
            if (state == ConnectionState.CONNECTING
                    || state == ConnectionState.AUTHENTICATING
                    || state == ConnectionState.AUTHENTICATED) {
                return;
            }
            retriedAfterStaleToken = false;
            startConnectLocked(minecraft, creds, target);
        }
    }

    private void startConnectLocked(
            Minecraft minecraft,
            MojangAuthenticator.SessionCredentials creds,
            GraffitiConfig.ConnectionTarget target) {
        URI uri = target.uri();
        if (uri == null) {
            failureKind = FailureKind.CONFIG_INVALID;
            state = ConnectionState.ERROR;
            lastStatusMessage = GraffitiText.tr("graffiti.config.missing_host");
            return;
        }
        GraffitiE2E.ClientInitiator initiator;
        try {
            initiator = GraffitiE2E.newInitiator(target.roomCode());
        } catch (Exception e) {
            failureKind = FailureKind.FRAME_ERROR;
            state = ConnectionState.ERROR;
            lastStatusMessage = "E2E init failed: " + e.getMessage();
            return;
        }

        cancelPingLocked();
        cancelGracefulTimeoutLocked();
        pendingGracefulClose = false;
        pendingGracefulReqId = 0;
        pendingGracefulReason = "";
        pendingConnectAfterGracefulClose = null;
        outboundQueue.clear();
        sendInFlight = false;
        if (activeSocket != null) {
            try {
                activeSocket.abort();
            } catch (Exception ignored) {
            }
            activeSocket = null;
        }
        partialBinaryChunks.clear();
        partialBinaryLength = 0;

        currentTarget = target;
        e2eInitiator = initiator;
        e2eSession = null;
        currentCredentials = creds;
        usedTokenAuthInAttempt = false;
        autoReconnectEligible = true;
        isAdmin = false;
        authenticatedUuid = null;
        authenticatedUsername = "";
        connectedNodeName = "";
        connectedNodeId = "";
        activeRoomCode = target.roomCode();
        mismatchNodeId = "";
        failureKind = FailureKind.NONE;
        state = ConnectionState.CONNECTING;
        lastStatusMessage = GraffitiText.tr("graffiti.ws.status.connecting", target.displayTarget());
        final int gen = ++connectionGeneration;

        LOGGER.info("Connecting to Graffiti target {} ({})", target.displayTarget(), uri);
        httpClient.newWebSocketBuilder()
                .subprotocols("graffiti.v1")
                .connectTimeout(Duration.ofMillis(config.getConnectTimeoutMs()))
                .buildAsync(uri, new WsSocketListener(minecraft, gen))
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        handleConnectFailure(gen, FailureKind.CONNECT_FAILED,
                                GraffitiText.tr("graffiti.ws.status.connect_failed", target.displayTarget(), unwrapMessage(err)));
                    } else {
                        synchronized (lock) {
                            if (gen != connectionGeneration) {
                                ws.abort();
                                return;
                            }
                            activeSocket = ws;
                            state = ConnectionState.AUTHENTICATING;
                            lastStatusMessage = GraffitiText.tr("graffiti.ws.status.authenticating");
                        }
                        byte[] initFrame = GraffitiProtocol.encodeE2EInit(
                                nextReqId(),
                                initiator.clientEcdhPub(),
                                initiator.clientRandom(),
                                initiator.roomCode(),
                                initiator.clientMinVersion(),
                                initiator.clientMaxVersion());
                        sendBytesRaw(gen, initFrame);
                    }
                });
    }

    /**
     * Закрывает текущее WebSocket-подключение (in-memory токен сохраняется до истечения TTL).
     */
    public void disconnect(String reason) {
        WebSocket toClose;
        CountDownLatch latchToRelease;
        synchronized (lock) {
            connectionGeneration++;
            cancelPingLocked();
            cancelGracefulTimeoutLocked();
            pendingGracefulClose = false;
            pendingGracefulReqId = 0;
            pendingGracefulReason = "";
            pendingConnectAfterGracefulClose = null;
            latchToRelease = gracefulFlushLatch;
            gracefulFlushLatch = null;
            outboundQueue.clear();
            sendInFlight = false;
            toClose = activeSocket;
            activeSocket = null;
            e2eInitiator = null;
            e2eSession = null;
            negotiatedProtocolVersion = GraffitiProtocol.PROTOCOL_VERSION;
            partialBinaryChunks.clear();
            partialBinaryLength = 0;
            autoReconnectEligible = false;
            isAdmin = false;
            authenticatedUuid = null;
            authenticatedUsername = "";
            connectedNodeName = "";
            connectedNodeId = "";
            mismatchNodeId = "";
            failureKind = FailureKind.NONE;
            state = ConnectionState.DISCONNECTED;
            lastStatusMessage = reason == null ? GraffitiText.tr("graffiti.ws.status.disconnected_default") : reason;
        }
        if (latchToRelease != null) {
            latchToRelease.countDown();
        }
        if (toClose != null) {
            try {
                toClose.sendClose(WebSocket.NORMAL_CLOSURE, "disconnect");
            } catch (Exception e) {
                toClose.abort();
            }
        }
        listener.onDisconnected(reason);
    }

    /**
     * Waits briefly for an already-queued Create frame (identified by trackedReqId) to be acknowledged
     * before closing the WebSocket, preserving unsaved drawings when leaving/kicked from a Minecraft server.
     */
    public void flushAndDisconnect(String reason, int trackedReqId, long maxWaitMs) {
        if (trackedReqId <= 0) {
            disconnect(reason);
            return;
        }
        boolean immediateDisconnect = false;
        synchronized (lock) {
            if (activeSocket == null || state != ConnectionState.AUTHENTICATED) {
                immediateDisconnect = true;
            } else {
                pendingGracefulClose = true;
                pendingGracefulReqId = trackedReqId;
                pendingGracefulReason = reason == null ? GraffitiText.tr("graffiti.ws.status.disconnected_default") : reason;
                autoReconnectEligible = false;
                cancelPingLocked();
                cancelGracefulTimeoutLocked();
                if (gracefulFlushLatch == null || gracefulFlushLatch.getCount() == 0) {
                    gracefulFlushLatch = new CountDownLatch(1);
                }
                final int flushGen = connectionGeneration;
                if (lastAckedCreateReqId == trackedReqId) {
                    executor.execute(() -> completeGracefulClose(flushGen, pendingGracefulReason));
                } else {
                    gracefulCloseTimeoutTask = executor.schedule(
                            () -> completeGracefulClose(flushGen, pendingGracefulReason),
                            Math.max(100L, maxWaitMs),
                            TimeUnit.MILLISECONDS);
                }
            }
        }
        if (immediateDisconnect) {
            disconnect(reason);
        }
    }

    private void completeGracefulClose(int expectedGen, String reason) {
        WebSocket toClose;
        CountDownLatch latchToRelease;
        Runnable nextConnect;
        synchronized (lock) {
            if (expectedGen != connectionGeneration || !pendingGracefulClose) {
                return;
            }
            connectionGeneration++;
            cancelPingLocked();
            cancelGracefulTimeoutLocked();
            pendingGracefulClose = false;
            pendingGracefulReqId = 0;
            pendingGracefulReason = "";
            latchToRelease = gracefulFlushLatch;
            gracefulFlushLatch = null;
            nextConnect = pendingConnectAfterGracefulClose;
            pendingConnectAfterGracefulClose = null;
            outboundQueue.clear();
            sendInFlight = false;
            toClose = activeSocket;
            activeSocket = null;
            e2eInitiator = null;
            e2eSession = null;
            negotiatedProtocolVersion = GraffitiProtocol.PROTOCOL_VERSION;
            partialBinaryChunks.clear();
            partialBinaryLength = 0;
            autoReconnectEligible = false;
            isAdmin = false;
            authenticatedUuid = null;
            authenticatedUsername = "";
            connectedNodeName = "";
            connectedNodeId = "";
            mismatchNodeId = "";
            failureKind = FailureKind.NONE;
            state = ConnectionState.DISCONNECTED;
            lastStatusMessage = reason == null ? GraffitiText.tr("graffiti.ws.status.disconnected_default") : reason;
        }
        if (latchToRelease != null) {
            latchToRelease.countDown();
        }
        if (toClose != null) {
            try {
                toClose.sendClose(WebSocket.NORMAL_CLOSURE, "disconnect");
            } catch (Exception e) {
                toClose.abort();
            }
        }
        listener.onDisconnected(reason);
        if (nextConnect != null) {
            nextConnect.run();
        }
    }

    /**
     * Полностью останавливает клиент при закрытии игры.
     */
    public void shutdown() {
        CountDownLatch latch;
        synchronized (lock) {
            latch = pendingGracefulClose ? gracefulFlushLatch : null;
        }
        if (latch != null) {
            try {
                latch.await(1500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            cachedSessions.clear();
        }
        disconnect(GraffitiText.tr("graffiti.ws.disconnect.shutdown"));
        executor.shutdownNow();
        mojangExecutor.shutdownNow();
    }

    public boolean isAuthenticated() {
        return state == ConnectionState.AUTHENTICATED && !pendingGracefulClose;
    }

    public boolean isAdmin() {
        return state == ConnectionState.AUTHENTICATED && !pendingGracefulClose && isAdmin;
    }

    public UUID getAuthenticatedUuid() {
        return authenticatedUuid;
    }

    public String getAuthenticatedUsername() {
        return authenticatedUsername;
    }

    public String getConnectedNodeName() {
        return connectedNodeName;
    }

    public String getConnectedNodeId() {
        return connectedNodeId;
    }

    public String getActiveRoomCode() {
        return activeRoomCode;
    }

    public String getMismatchNodeId() {
        return mismatchNodeId;
    }

    public FailureKind getFailureKind() {
        return failureKind;
    }

    public boolean isAutoReconnectEligible() {
        return autoReconnectEligible;
    }

    public ConnectionState getState() {
        return state;
    }

    public String getLastStatusMessage() {
        return lastStatusMessage;
    }

    public void clearCachedSession() {
        synchronized (lock) {
            cachedSessions.clear();
        }
    }

    public void clearCachedSession(String pinKey) {
        if (pinKey == null || pinKey.isEmpty()) {
            return;
        }
        synchronized (lock) {
            cachedSessions.remove(pinKey);
        }
    }

    public boolean sendWorldContext(
            String rawAddress,
            String dimId,
            String dimTypeId,
            long biomeZoomSeed,
            String externalWorldId,
            boolean viaLogin,
            List<GraffitiProtocol.ChunkFingerprint> fingerprints) {
        if (!isAuthenticated()) {
            return false;
        }
        byte[] frame = GraffitiProtocol.encodeWorldContext(
                nextReqId(), rawAddress, dimId, dimTypeId, biomeZoomSeed, externalWorldId, viaLogin, fingerprints);
        return sendBytesIfActive(frame);
    }

    public boolean sendChunkFingerprints(String dimId, List<GraffitiProtocol.ChunkFingerprint> fingerprints) {
        if (!isAuthenticated() || fingerprints.isEmpty()) {
            return false;
        }
        byte[] frame = GraffitiProtocol.encodeChunkFingerprints(nextReqId(), dimId, fingerprints);
        return sendBytesIfActive(frame);
    }

    public boolean sendSubscribe(int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ) {
        if (!isAuthenticated()) {
            return false;
        }
        byte[] frame = GraffitiProtocol.encodeSubscribe(nextReqId(), minChunkX, maxChunkX, minChunkZ, maxChunkZ);
        return sendBytesIfActive(frame);
    }

    /**
     * Отправляет новый рисунок на сервер и возвращает requestId (или -1 при ошибке/отсутствии сессии).
     */
    public int sendCreate(List<GraffitiProtocol.CreateLayer> layers) {
        if (!isAuthenticated() || layers == null || layers.isEmpty()) {
            return -1;
        }
        int reqId = nextReqId();
        byte[] frame = GraffitiProtocol.encodeCreate(reqId, layers);
        if (frame.length > 1048576) {
            return -1;
        }
        return sendBytesIfActive(frame) ? reqId : -1;
    }

    public int allocateRequestId() {
        return nextReqId();
    }

    public boolean sendPreparedCreateFrame(byte[] frame) {
        if (!isAuthenticated() || frame == null || frame.length > 1048576) {
            return false;
        }
        return sendBytesIfActive(frame);
    }

    /**
     * Запрашивает у Go-сервера удаление рисунка целиком по drawingId (доступно администратору).
     */
    public int sendDelete(long drawingId) {
        if (!isAuthenticated() || drawingId <= 0L) {
            return -1;
        }
        int reqId = nextReqId();
        byte[] frame = GraffitiProtocol.encodeDelete(reqId, drawingId);
        return sendBytesIfActive(frame) ? reqId : -1;
    }

    public int sendRestore(int action, long drawingId) {
        if (!isAuthenticated()) {
            return -1;
        }
        int reqId = nextReqId();
        return sendBytesIfActive(GraffitiProtocol.encodeRestore(reqId, action, drawingId)) ? reqId : -1;
    }

    public int sendWhitelist(int action, String targetName) {
        if (!isAuthenticated()) {
            return -1;
        }
        int reqId = nextReqId();
        byte[] frame = GraffitiProtocol.encodeWhitelist(reqId, action, targetName);
        return sendBytesIfActive(frame) ? reqId : -1;
    }

    public int sendMirror(int action, boolean removeAll, String serverName, List<String> addresses) {
        if (!isAuthenticated()) {
            return -1;
        }
        int reqId = nextReqId();
        byte[] frame = GraffitiProtocol.encodeMirror(reqId, action, removeAll, serverName, addresses);
        return sendBytesIfActive(frame) ? reqId : -1;
    }

    private boolean sendBytesIfActive(byte[] data) {
        int gen;
        synchronized (lock) {
            if (activeSocket == null || state != ConnectionState.AUTHENTICATED || pendingGracefulClose) {
                return false;
            }
            gen = connectionGeneration;
        }
        return sendBytes(gen, data);
    }

    private boolean sendBytesRaw(int expectedGen, byte[] rawWireBytes) {
        return enqueueBytes(expectedGen, rawWireBytes, false);
    }

    private boolean sendBytes(int expectedGen, byte[] plainInnerFrame) {
        return enqueueBytes(expectedGen, plainInnerFrame, true);
    }

    private boolean enqueueBytes(int expectedGen, byte[] data, boolean encryptIfE2EReady) {
        WebSocket wsToSend = null;
        byte[] payloadToSend = null;
        synchronized (lock) {
            if (expectedGen != connectionGeneration || activeSocket == null) {
                return false;
            }
            if (outboundQueue.size() >= MAX_OUTBOUND_QUEUE) {
                LOGGER.warn("Outbound WS queue full ({}), dropping connection", MAX_OUTBOUND_QUEUE);
                executor.execute(() -> handleConnectFailure(
                        expectedGen, FailureKind.WEBSOCKET_ERROR,
                        GraffitiText.tr("graffiti.ws.status.send_failed", "queue overflow")));
                return false;
            }
            byte[] wire = data;
            if (encryptIfE2EReady && e2eSession != null) {
                try {
                    int protoVer = negotiatedProtocolVersion;
                    byte[] stampedInner = GraffitiProtocol.withFrameVersion(protoVer, data);
                    GraffitiE2E.SealedPacket sealed = e2eSession.sealWithHeader(
                            protoVer, GraffitiProtocol.MSG_ENCRYPTED, 0, 0, stampedInner);
                    wire = GraffitiProtocol.encodeEncryptedWithVersion(protoVer, 0, sealed.seq(), sealed.ciphertext());
                } catch (Exception e) {
                    LOGGER.warn("Failed to encrypt outbound frame: {}", e.getMessage());
                    executor.execute(() -> handleConnectFailure(
                            expectedGen, FailureKind.FRAME_ERROR,
                            GraffitiText.tr("graffiti.ws.status.send_failed", e.getMessage())));
                    return false;
                }
            }
            outboundQueue.addLast(wire);
            if (!sendInFlight) {
                sendInFlight = true;
                wsToSend = activeSocket;
                payloadToSend = outboundQueue.pollFirst();
            }
        }
        if (wsToSend != null && payloadToSend != null) {
            dispatchBinarySend(expectedGen, wsToSend, payloadToSend);
        }
        return true;
    }

    private void dispatchBinarySend(int expectedGen, WebSocket ws, byte[] payload) {
        ws.sendBinary(ByteBuffer.wrap(payload), true).whenComplete((ignored, err) -> {
            if (err != null) {
                handleConnectFailure(expectedGen, FailureKind.WEBSOCKET_ERROR,
                        GraffitiText.tr("graffiti.ws.status.send_failed", unwrapMessage(err)));
                return;
            }
            WebSocket nextWs = null;
            byte[] nextPayload = null;
            synchronized (lock) {
                if (expectedGen != connectionGeneration || activeSocket != ws) {
                    sendInFlight = false;
                    return;
                }
                if (!outboundQueue.isEmpty()) {
                    nextWs = ws;
                    nextPayload = outboundQueue.pollFirst();
                } else {
                    sendInFlight = false;
                }
            }
            if (nextWs != null && nextPayload != null) {
                dispatchBinarySend(expectedGen, nextWs, nextPayload);
            }
        });
    }

    private void handleConnectFailure(int gen, FailureKind kind, String reason) {
        boolean notify = false;
        CountDownLatch latchToRelease = null;
        Runnable nextConnect = null;
        WebSocket toAbort = null;
        synchronized (lock) {
            if (gen != connectionGeneration) {
                return;
            }
            cancelPingLocked();
            cancelGracefulTimeoutLocked();
            if (pendingGracefulClose) {
                pendingGracefulClose = false;
                pendingGracefulReqId = 0;
                pendingGracefulReason = "";
                latchToRelease = gracefulFlushLatch;
                gracefulFlushLatch = null;
                nextConnect = pendingConnectAfterGracefulClose;
                pendingConnectAfterGracefulClose = null;
                connectionGeneration++;
            }
            outboundQueue.clear();
            sendInFlight = false;
            toAbort = activeSocket;
            activeSocket = null;
            e2eInitiator = null;
            e2eSession = null;
            negotiatedProtocolVersion = GraffitiProtocol.PROTOCOL_VERSION;
            if (state != ConnectionState.DISCONNECTED) {
                isAdmin = false;
                authenticatedUuid = null;
                authenticatedUsername = "";
                if (kind != FailureKind.HOST_KEY_MISMATCH) {
                    connectedNodeId = "";
                    connectedNodeName = "";
                }
                failureKind = kind;
                state = ConnectionState.ERROR;
                lastStatusMessage = reason;
                notify = true;
            }
        }
        if (toAbort != null) {
            try {
                toAbort.abort();
            } catch (Exception ignored) {
            }
        }
        if (latchToRelease != null) {
            latchToRelease.countDown();
        }
        if (notify) {
            LOGGER.warn("Graffiti WS connection error: {}", reason);
            listener.onDisconnected(reason);
        }
        if (nextConnect != null) {
            nextConnect.run();
        }
    }

    private void maybeCompleteGracefulClose(int gen, int requestId) {
        String reason = null;
        synchronized (lock) {
            if (gen == connectionGeneration && pendingGracefulClose && pendingGracefulReqId == requestId) {
                reason = pendingGracefulReason;
            }
        }
        if (reason != null) {
            completeGracefulClose(gen, reason);
        }
    }

    private void handleFrame(Minecraft minecraft, int gen, byte[] raw) {
        GraffitiProtocol.Frame outer;
        try {
            outer = GraffitiProtocol.decodeFrame(raw);
        } catch (Exception e) {
            LOGGER.warn("Invalid frame from Graffiti server: {}", e.getMessage());
            return;
        }

        GraffitiE2E.Session sess;
        GraffitiE2E.ClientInitiator initiator;
        GraffitiConfig.ConnectionTarget target;
        int negotiatedVer;
        synchronized (lock) {
            if (gen != connectionGeneration) {
                return;
            }
            sess = this.e2eSession;
            initiator = this.e2eInitiator;
            target = this.currentTarget;
            negotiatedVer = this.negotiatedProtocolVersion;
        }

        if (sess == null) {
            if (outer.type() == GraffitiProtocol.MSG_E2E_RESPONSE) {
                handleE2EResponse(gen, initiator, target, outer.version(), outer.payload());
                return;
            }
            if (outer.type() == GraffitiProtocol.MSG_ERROR) {
                try {
                    handleServerError(minecraft, gen, outer.requestId(), outer.payload());
                } catch (Exception e) {
                    LOGGER.warn("Failed to parse pre-E2E error frame: {}", e.getMessage());
                }
                return;
            }
            abortAndFail(gen, FailureKind.FRAME_ERROR, "E2E handshake expected (got type " + outer.type() + ")");
            return;
        }

        if (outer.version() != negotiatedVer) {
            abortAndFail(gen, FailureKind.FRAME_ERROR,
                    "Unexpected protocol version " + outer.version() + " (negotiated " + negotiatedVer + ")");
            return;
        }

        // Защита от downgrade-атаки: после завершения E2E допустимы только зашифрованные кадры.
        if (outer.type() != GraffitiProtocol.MSG_ENCRYPTED) {
            abortAndFail(gen, FailureKind.FRAME_ERROR, "Plaintext frame rejected after E2E handshake");
            return;
        }
        if (outer.flags() != 0 || outer.requestId() != 0) {
            abortAndFail(gen, FailureKind.FRAME_ERROR, "Invalid encrypted wrapper header");
            return;
        }

        GraffitiProtocol.Frame frame;
        try {
            GraffitiProtocol.EncryptedPayload enc = GraffitiProtocol.decodeEncrypted(outer.payload());
            byte[] innerBytes = sess.openWithHeader(
                    outer.version(), outer.type(), outer.flags(), outer.requestId(), enc.seq(), enc.ciphertext());
            frame = GraffitiProtocol.decodeFrame(innerBytes);
        } catch (Exception e) {
            LOGGER.warn("E2E decryption or framing error: {}", e.getMessage());
            abortAndFail(gen, FailureKind.FRAME_ERROR, "E2E decryption failed: " + e.getMessage());
            return;
        }

        if (frame.version() != negotiatedVer) {
            abortAndFail(gen, FailureKind.FRAME_ERROR,
                    "Unexpected inner protocol version " + frame.version() + " (negotiated " + negotiatedVer + ")");
            return;
        }

        try {
            switch (frame.type()) {
                case GraffitiProtocol.MSG_AUTH_CHALLENGE -> handleAuthChallenge(minecraft, gen, frame.version(), frame.payload());
                case GraffitiProtocol.MSG_AUTH_ACK -> handleAuthAck(gen, frame.payload());
                case GraffitiProtocol.MSG_CONTEXT_ACK -> {
                    GraffitiProtocol.ContextAck ack = GraffitiProtocol.decodeContextAck(frame.payload());
                    listener.onContextAck(ack);
                }
                case GraffitiProtocol.MSG_CREATE_ACK -> {
                    GraffitiProtocol.CreateAck ack = GraffitiProtocol.decodeCreateAck(frame.payload());
                    synchronized (lock) {
                        if (gen == connectionGeneration) {
                            lastAckedCreateReqId = frame.requestId();
                        }
                    }
                    listener.onCreateAck(frame.requestId(), ack);
                    maybeCompleteGracefulClose(gen, frame.requestId());
                }
                case GraffitiProtocol.MSG_RESTORE_ACK -> {
                    GraffitiProtocol.RestoreAck ack = GraffitiProtocol.decodeRestoreAck(frame.payload());
                    listener.onRestoreAck(frame.requestId(), ack);
                }
                case GraffitiProtocol.MSG_EDIT_ACK -> {
                    GraffitiProtocol.EditAck ack = GraffitiProtocol.decodeEditAck(frame.payload());
                    synchronized (lock) {
                        if (gen == connectionGeneration) {
                            lastAckedCreateReqId = frame.requestId();
                        }
                    }
                    listener.onEditAck(frame.requestId(), ack);
                    maybeCompleteGracefulClose(gen, frame.requestId());
                }
                case GraffitiProtocol.MSG_SNAPSHOT -> {
                    GraffitiProtocol.SnapshotBatch batch = GraffitiProtocol.decodeSnapshot(frame.payload());
                    listener.onSnapshot(batch);
                }
                case GraffitiProtocol.MSG_UPDATE_PUSH -> {
                    List<GraffitiProtocol.WireLayer> pushed = GraffitiProtocol.decodeUpdatePush(frame.payload());
                    listener.onUpdatePush(pushed);
                }
                case GraffitiProtocol.MSG_ROLE_UPDATE -> handleRoleUpdate(gen, frame.payload());
                case GraffitiProtocol.MSG_DELETE_ACK -> {
                    long drawingId = GraffitiProtocol.decodeDeleteAck(frame.payload());
                    listener.onDeleteAck(frame.requestId(), drawingId);
                }
                case GraffitiProtocol.MSG_DELETE_PUSH -> {
                    long drawingId = GraffitiProtocol.decodeDeletePush(frame.payload());
                    listener.onDeletePush(drawingId);
                }
                case GraffitiProtocol.MSG_WHITELIST_ACK -> {
                    GraffitiProtocol.WhitelistAck ack = GraffitiProtocol.decodeWhitelistAck(frame.payload());
                    listener.onWhitelistAck(frame.requestId(), ack);
                }
                case GraffitiProtocol.MSG_MIRROR_ACK -> {
                    GraffitiProtocol.MirrorAck ack = GraffitiProtocol.decodeMirrorAck(frame.payload());
                    listener.onMirrorAck(frame.requestId(), ack);
                }
                case GraffitiProtocol.MSG_PONG -> handlePong(gen, frame.payload());
                case GraffitiProtocol.MSG_ERROR -> handleServerError(minecraft, gen, frame.requestId(), frame.payload());
                default -> LOGGER.debug("Received unknown packet type {}", frame.type());
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to parse message type {}: {}", frame.type(), e.getMessage());
        }
    }

    private void handleE2EResponse(
            int gen,
            GraffitiE2E.ClientInitiator initiator,
            GraffitiConfig.ConnectionTarget target,
            int outerVersion,
            byte[] payload) {
        if (initiator == null || target == null) {
            abortAndFail(gen, FailureKind.FRAME_ERROR, "Unexpected E2EResponse");
            return;
        }
        GraffitiProtocol.E2EResponse resp;
        GraffitiE2E.Session session;
        String actualFp;
        try {
            resp = GraffitiProtocol.decodeE2EResponse(outerVersion, payload);
            if (resp.selectedVersion() >= 6
                    && resp.selectedVersion() != Math.min(GraffitiProtocol.PROTOCOL_MAX_VERSION, resp.serverMaxVersion())) {
                abortAndFail(gen, FailureKind.FRAME_ERROR,
                        "Protocol version negotiation mismatch: selected=" + resp.selectedVersion());
                return;
            }
            session = initiator.complete(resp.nodePubKey(), resp.serverEcdhPub(), resp.serverRandom(), resp.signature(), resp.selectedVersion());
            actualFp = GraffitiE2E.keyFingerprint(resp.nodePubKey());
        } catch (Exception e) {
            abortAndFail(gen, FailureKind.FRAME_ERROR, "E2E verification failed: " + e.getMessage());
            return;
        }

        String pinKey = target.pinKey();
        String expectedFp = target.expectedFingerprint();
        if (expectedFp != null && !expectedFp.isEmpty() && !expectedFp.equals(actualFp)) {
            LOGGER.error("SECURITY WARNING: Host Ed25519 key fingerprint mismatch for {} (expected={}, actual={}, node_id={})",
                    pinKey, expectedFp, actualFp, session.nodeId());
            failHostKeyMismatch(gen, session.nodeId());
            return;
        }

        String actualPubB64 = session.nodePubKeyBase64();
        String pinned = config.getPinnedNodeKey(pinKey);
        if (pinned != null && !pinned.equals(actualPubB64)) {
            LOGGER.error("SECURITY WARNING: Host Ed25519 key mismatch for {} (node_id={})", pinKey, session.nodeId());
            failHostKeyMismatch(gen, session.nodeId());
            return;
        }
        if (pinned == null) {
            config.setPinnedNodeKey(pinKey, actualPubB64);
        }

        int negotiatedVer = resp.selectedVersion();
        synchronized (lock) {
            if (gen != connectionGeneration) {
                return;
            }
            this.e2eSession = session;
            this.e2eInitiator = null;
            this.connectedNodeId = session.nodeId();
            this.negotiatedProtocolVersion = negotiatedVer;
        }
        sendBytes(gen, GraffitiProtocol.encodeHelloWithRange(
                nextReqId(),
                clientModVersion,
                negotiatedVer,
                initiator.clientMinVersion(),
                initiator.clientMaxVersion()));
    }

    private void failHostKeyMismatch(int gen, String nodeId) {
        synchronized (lock) {
            if (gen != connectionGeneration) {
                return;
            }
            mismatchNodeId = nodeId;
            autoReconnectEligible = false;
        }
        WebSocket toAbort;
        synchronized (lock) {
            toAbort = activeSocket;
        }
        if (toAbort != null) {
            toAbort.abort();
        }
        handleConnectFailure(gen, FailureKind.HOST_KEY_MISMATCH,
                GraffitiText.tr("graffiti.ws.status.host_key_mismatch", nodeId));
        synchronized (lock) {
            if (gen == connectionGeneration) {
                autoReconnectEligible = false;
            }
        }
    }

    private void abortAndFail(int gen, FailureKind kind, String reason) {
        WebSocket toAbort;
        synchronized (lock) {
            toAbort = gen == connectionGeneration ? activeSocket : null;
        }
        if (toAbort != null) {
            toAbort.abort();
        }
        handleConnectFailure(gen, kind, reason);
    }

    private void handleAuthChallenge(Minecraft minecraft, int gen, int frameVersion, byte[] payload) throws Exception {
        GraffitiProtocol.AuthChallenge challenge = GraffitiProtocol.decodeAuthChallenge(frameVersion, payload);
        if (frameVersion >= 6
                && frameVersion != Math.min(GraffitiProtocol.PROTOCOL_MAX_VERSION, challenge.serverMaxVersion())) {
            abortAndFail(gen, FailureKind.FRAME_ERROR, "Server protocol range mismatch in AuthChallenge");
            return;
        }
        long nowMs = System.currentTimeMillis();

        MojangAuthenticator.SessionCredentials creds;
        CachedSession reusable = null;
        String transcriptServerId;
        synchronized (lock) {
            if (gen != connectionGeneration || currentCredentials == null || e2eSession == null) {
                return;
            }
            transcriptServerId = e2eSession.mojangServerId();
            String nodePub = e2eSession.nodePubKeyBase64();
            if (!transcriptServerId.equals(challenge.serverId())) {
                LOGGER.error("SECURITY WARNING: Node sent untrusted Mojang serverId differing from E2E transcript");
                executor.execute(() -> abortAndFail(gen, FailureKind.FRAME_ERROR,
                        "Node sent invalid Mojang challenge serverId"));
                return;
            }
            String cleanName = GraffitiE2E.sanitizeDisplayText(challenge.nodeName());
            if (!cleanName.isBlank()) {
                connectedNodeName = cleanName;
            }
            creds = currentCredentials;
            String pinKey = currentTarget != null ? currentTarget.pinKey() : "";
            CachedSession candidate = cachedSessions.get(pinKey);
            if (candidate != null && candidate.isReusableFor(pinKey, nodePub, creds.uuid(), nowMs)) {
                reusable = candidate;
                usedTokenAuthInAttempt = true;
            }
        }

        if (reusable != null) {
            LOGGER.debug("Reusing in-memory Graffiti session token (expires in {}s)",
                    (reusable.expiresAtUnixMs() - nowMs) / 1000L);
            sendBytes(gen, GraffitiProtocol.encodeAuthToken(nextReqId(), creds.uuid(), reusable.token()));
            return;
        }

        // Выполняем joinServer на отдельном mojangExecutor, чтобы не блокировать executor WebSocket-событий и таймеров.
        CompletableFuture.runAsync(() -> {
            synchronized (lock) {
                if (gen != connectionGeneration || state != ConnectionState.AUTHENTICATING) {
                    return;
                }
            }
            try {
                authenticator.joinServer(minecraft, creds, transcriptServerId);
                sendBytes(gen, GraffitiProtocol.encodeAuthMojang(nextReqId(), creds.username()));
            } catch (Exception e) {
                boolean missingToken = creds.accessToken() == null || creds.accessToken().isBlank();
                abortAndFail(
                        gen,
                        missingToken ? FailureKind.MISSING_MINECRAFT_TOKEN : FailureKind.MOJANG_AUTH_FAILED,
                        e.getMessage());
            }
        }, mojangExecutor);
    }

    private void handleAuthAck(int gen, byte[] payload) throws Exception {
        GraffitiProtocol.AuthAck ack = GraffitiProtocol.decodeAuthAck(payload);
        synchronized (lock) {
            if (gen != connectionGeneration) {
                return;
            }
            String pinKey = currentTarget != null ? currentTarget.pinKey() : "";
            String nodePub = e2eSession != null ? e2eSession.nodePubKeyBase64() : "";
            cachedSessions.put(pinKey, new CachedSession(
                    pinKey,
                    nodePub,
                    ack.uuid(),
                    ack.username(),
                    ack.sessionToken(),
                    ack.expiresAtUnixMs(),
                    ack.maxValidUntilUnixMs()));
            isAdmin = ack.isAdmin();
            authenticatedUuid = ack.uuid();
            authenticatedUsername = ack.username();
            retriedAfterStaleToken = false;
            failureKind = FailureKind.NONE;
            state = ConnectionState.AUTHENTICATED;
            lastStatusMessage = GraffitiText.tr("graffiti.ws.status.authenticated", ack.username());
            startPingLocked(gen);
        }
        // Токен намеренно не логируется.
        LOGGER.info("Authenticated with Graffiti server: {} (admin={})", ack.username(), ack.isAdmin());
        listener.onAuthenticated(ack.uuid(), ack.username(), ack.expiresAtUnixMs(), ack.maxValidUntilUnixMs(), ack.isAdmin());
    }

    private void handleRoleUpdate(int gen, byte[] payload) throws Exception {
        boolean updatedAdmin = GraffitiProtocol.decodeRoleUpdate(payload);
        synchronized (lock) {
            if (gen != connectionGeneration || state != ConnectionState.AUTHENTICATED) {
                return;
            }
            this.isAdmin = updatedAdmin;
        }
        LOGGER.info("Updated Graffiti admin permissions from server: admin={}", updatedAdmin);
        listener.onRoleUpdated(updatedAdmin);
    }

    private void handlePong(int gen, byte[] payload) throws Exception {
        GraffitiProtocol.Pong pong = GraffitiProtocol.decodePong(payload);
        synchronized (lock) {
            if (gen != connectionGeneration || currentTarget == null) {
                return;
            }
            String pinKey = currentTarget.pinKey();
            CachedSession prev = cachedSessions.get(pinKey);
            if (prev != null && pong.sessionExpiresAtUnixMs() > 0) {
                cachedSessions.put(pinKey, new CachedSession(
                        prev.targetPinKey(),
                        prev.nodePubKeyBase64(),
                        prev.uuid(),
                        prev.username(),
                        prev.token(),
                        pong.sessionExpiresAtUnixMs(),
                        prev.maxValidUntilUnixMs()));
            }
        }
    }

    private void handleServerError(Minecraft minecraft, int gen, int requestId, byte[] payload) throws Exception {
        GraffitiProtocol.ErrorPayload err = GraffitiProtocol.decodeError(payload);
        boolean shouldFallbackToMojang = false;
        GraffitiConfig.ConnectionTarget retryTarget = null;
        synchronized (lock) {
            if (gen != connectionGeneration) {
                return;
            }
            String pinKey = currentTarget != null ? currentTarget.pinKey() : "";
            if (err.code() == GraffitiProtocol.ERR_UNAUTHORIZED) {
                cachedSessions.remove(pinKey);
            }
            if (state != ConnectionState.AUTHENTICATED
                    && err.code() == GraffitiProtocol.ERR_UNAUTHORIZED
                    && usedTokenAuthInAttempt
                    && !retriedAfterStaleToken) {
                retriedAfterStaleToken = true;
                retryTarget = currentTarget;
                shouldFallbackToMojang = true;
            } else if (state == ConnectionState.AUTHENTICATED
                    && err.code() == GraffitiProtocol.ERR_UNAUTHORIZED
                    && !retriedAfterStaleToken) {
                // Истекла 12-часовая сессия: сбрасываем устаревший токен и разрешаем однократный перевход через Mojang.
                retriedAfterStaleToken = true;
                retryTarget = currentTarget;
                shouldFallbackToMojang = true;
            } else {
                lastStatusMessage = GraffitiText.tr("graffiti.ws.status.server_error", err.code(), err.message());
                // Коды 3=ErrNotWhitelisted, 2=ErrUnauthorized, 1=ErrBadProtocol, 12=ErrUnknownRoomCode — не переподключаемся в цикле.
                if (err.code() == GraffitiProtocol.ERR_NOT_WHITELISTED
                        || err.code() == GraffitiProtocol.ERR_UNAUTHORIZED
                        || err.code() == GraffitiProtocol.ERR_BAD_PROTOCOL
                        || err.code() == GraffitiProtocol.ERR_UNKNOWN_ROOM_CODE) {
                    autoReconnectEligible = false;
                }
                if (state != ConnectionState.AUTHENTICATED) {
                    failureKind = switch (err.code()) {
                        case GraffitiProtocol.ERR_UNKNOWN_ROOM_CODE -> FailureKind.UNKNOWN_ROOM_CODE;
                        case GraffitiProtocol.ERR_HOST_OFFLINE -> FailureKind.HOST_OFFLINE;
                        case GraffitiProtocol.ERR_NODE_BUSY -> FailureKind.NODE_BUSY;
                        default -> FailureKind.SERVER_ERROR;
                    };
                    state = ConnectionState.ERROR;
                }
            }
        }

        if (shouldFallbackToMojang && retryTarget != null) {
            final GraffitiConfig.ConnectionTarget t = retryTarget;
            LOGGER.info("Session rejected/expired ({}), re-authenticating via Mojang", err.message());
            executor.execute(() -> {
                synchronized (lock) {
                    if (gen == connectionGeneration && currentCredentials != null && !pendingGracefulClose) {
                        startConnectLocked(minecraft, currentCredentials, t);
                    }
                }
            });
            return;
        }

        LOGGER.warn("Graffiti server returned error [{}] (req={}): {}", err.code(), requestId, err.message());
        listener.onServerError(requestId, err.code(), err.message());
        maybeCompleteGracefulClose(gen, requestId);
    }

    private void startPingLocked(int gen) {
        cancelPingLocked();
        long intervalMs = config.getPingIntervalMs();
        pingTask = executor.scheduleAtFixedRate(() -> {
            if (state == ConnectionState.AUTHENTICATED && !pendingGracefulClose) {
                sendBytes(gen, GraffitiProtocol.encodePing(nextReqId(), System.currentTimeMillis()));
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void cancelPingLocked() {
        if (pingTask != null) {
            pingTask.cancel(false);
            pingTask = null;
        }
    }

    private void cancelGracefulTimeoutLocked() {
        if (gracefulCloseTimeoutTask != null) {
            gracefulCloseTimeoutTask.cancel(false);
            gracefulCloseTimeoutTask = null;
        }
    }

    private int nextReqId() {
        return requestIdGen.getAndIncrement();
    }

    private static String unwrapMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
    }

    private final class WsSocketListener implements WebSocket.Listener {
        private final Minecraft minecraft;
        private final int gen;

        private WsSocketListener(Minecraft minecraft, int gen) {
            this.minecraft = minecraft;
            this.gen = gen;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            webSocket.abort();
            abortAndFail(gen, FailureKind.FRAME_ERROR, "Unexpected text WebSocket frame");
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);

            byte[] complete = null;
            boolean tooLarge = false;
            synchronized (lock) {
                if (gen != connectionGeneration) {
                    return null;
                }
                if (last && partialBinaryChunks.isEmpty()) {
                    if (chunk.length > MAX_INBOUND_FRAME_BYTES) {
                        tooLarge = true;
                    } else {
                        complete = chunk;
                    }
                } else {
                    if ((long) partialBinaryLength + chunk.length > MAX_INBOUND_FRAME_BYTES) {
                        partialBinaryChunks.clear();
                        partialBinaryLength = 0;
                        tooLarge = true;
                    } else {
                        partialBinaryChunks.add(chunk);
                        partialBinaryLength += chunk.length;
                        if (last) {
                            complete = new byte[partialBinaryLength];
                            int offset = 0;
                            for (byte[] part : partialBinaryChunks) {
                                System.arraycopy(part, 0, complete, offset, part.length);
                                offset += part.length;
                            }
                            partialBinaryChunks.clear();
                            partialBinaryLength = 0;
                        }
                    }
                }
            }

            if (tooLarge) {
                webSocket.abort();
                handleConnectFailure(gen, FailureKind.FRAME_ERROR, GraffitiText.tr("graffiti.ws.status.frame_too_large"));
                return null;
            }
            if (complete != null) {
                handleFrame(minecraft, gen, complete);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            String msg = (reason != null && !reason.isEmpty())
                    ? GraffitiText.tr("graffiti.ws.status.closed_reason", statusCode, reason)
                    : GraffitiText.tr("graffiti.ws.status.closed", statusCode);
            boolean notify = false;
            CountDownLatch latchToRelease = null;
            Runnable nextConnect = null;
            synchronized (lock) {
                if (gen != connectionGeneration) {
                    return null;
                }
                cancelPingLocked();
                cancelGracefulTimeoutLocked();
                if (pendingGracefulClose) {
                    pendingGracefulClose = false;
                    pendingGracefulReqId = 0;
                    pendingGracefulReason = "";
                    latchToRelease = gracefulFlushLatch;
                    gracefulFlushLatch = null;
                    nextConnect = pendingConnectAfterGracefulClose;
                    pendingConnectAfterGracefulClose = null;
                    connectionGeneration++;
                }
                outboundQueue.clear();
                sendInFlight = false;
                activeSocket = null;
                e2eInitiator = null;
                e2eSession = null;
                isAdmin = false;
                authenticatedUuid = null;
                authenticatedUsername = "";
                if (state != ConnectionState.DISCONNECTED) {
                    if (state != ConnectionState.ERROR) {
                        failureKind = FailureKind.CLOSED_BY_SERVER;
                        state = ConnectionState.DISCONNECTED;
                        lastStatusMessage = msg;
                    }
                    notify = true;
                }
            }
            if (latchToRelease != null) {
                latchToRelease.countDown();
            }
            if (notify) {
                listener.onDisconnected(msg);
            }
            if (nextConnect != null) {
                nextConnect.run();
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            handleConnectFailure(gen, FailureKind.WEBSOCKET_ERROR,
                    GraffitiText.tr("graffiti.ws.status.ws_error", unwrapMessage(error)));
        }
    }
}
