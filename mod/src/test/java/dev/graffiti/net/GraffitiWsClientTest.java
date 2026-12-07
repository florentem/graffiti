package dev.graffiti.net;

import dev.graffiti.config.GraffitiConfig;
import net.minecraft.client.Minecraft;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiWsClientTest {
    @TempDir
    Path tempDir;

    private static final class RecordingListener implements GraffitiWsClient.Listener {
        final CountDownLatch authedLatch = new CountDownLatch(1);
        final CountDownLatch errorLatch = new CountDownLatch(1);
        final CountDownLatch disconnectLatch = new CountDownLatch(1);
        final CountDownLatch createAckLatch = new CountDownLatch(1);
        final List<Integer> errorCodes = new CopyOnWriteArrayList<>();

        @Override
        public void onAuthenticated(UUID uuid, String username, long expiresAtUnixMs, long maxValidUntilUnixMs, boolean isAdmin) {
            authedLatch.countDown();
        }

        @Override
        public void onContextAck(GraffitiProtocol.ContextAck ack) {
        }

        @Override
        public void onCreateAck(int requestId, GraffitiProtocol.CreateAck ack) {
            createAckLatch.countDown();
        }

        @Override
        public void onServerError(int requestId, int code, String message) {
            errorCodes.add(code);
            errorLatch.countDown();
        }

        @Override
        public void onDisconnected(String reason) {
            disconnectLatch.countDown();
        }
    }

    @Test
    void serializesConcurrentOutboundSendsAndHandlesTokenErrorSemantics() throws Exception {
        UUID playerUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        AtomicInteger mojangJoinCalls = new AtomicInteger();
        AtomicInteger serverConnections = new AtomicInteger();
        List<Integer> receivedMsgTypes = new CopyOnWriteArrayList<>();
        CountDownLatch twentySubscribesLatch = new CountDownLatch(20);

        KeyPair hostId = generateEd25519Identity();
        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                while (!ss.isClosed()) {
                    try (Socket sock = ss.accept()) {
                        int connNum = serverConnections.incrementAndGet();
                        performWsHandshake(sock);
                        InputStream in = sock.getInputStream();
                        OutputStream out = sock.getOutputStream();

                        ServerE2E e2e = acceptServerE2E(in, out, hostId, "");

                        // 1. Read Hello, send AuthChallenge bound to handshake transcript serverId
                        byte[] hello = readEncryptedFrame(in, e2e);
                        GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                        assertEquals(GraffitiProtocol.MSG_HELLO, hf.type());
                        writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "Test Node"));

                        // 2. Read Auth
                        byte[] auth = readEncryptedFrame(in, e2e);
                        GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                        assertEquals(GraffitiProtocol.MSG_AUTH, af.type());

                        if (connNum == 1) {
                            // First connection succeeds with Mojang -> issues token "tok-1"
                            writeEncryptedFrame(out, e2e, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-1"));
                            // Drain 20 concurrent Subscribe frames
                            for (int i = 0; i < 20; i++) {
                                byte[] frameBytes = readEncryptedFrame(in, e2e);
                                GraffitiProtocol.Frame f = GraffitiProtocol.decodeFrame(frameBytes);
                                receivedMsgTypes.add(f.type());
                                if (f.type() == GraffitiProtocol.MSG_SUBSCRIBE) {
                                    twentySubscribesLatch.countDown();
                                }
                            }
                            // Force close to drop to reconnect test
                            sock.close();
                        } else if (connNum == 2) {
                            // Second connection (reusing token) rejects with ErrNotWhitelisted (3):
                            // client MUST NOT trigger Mojang fallback for ErrNotWhitelisted.
                            writeEncryptedFrame(out, e2e, encodeError(af.requestId(), 3, "not whitelisted"));
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "test-ws-server");
            srvThread.setDaemon(true);
            srvThread.start();

            Path cfgPath = tempDir.resolve("client.json");
            Files.writeString(cfgPath, """
                    {
                      "serverUrl": "ws://127.0.0.1:%d/ws",
                      "autoConnect": true
                    }
                    """.formatted(ss.getLocalPort()));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);

            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(playerUuid, "Alex", "access-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                    mojangJoinCalls.incrementAndGet();
                }
            };

            RecordingListener listener = new RecordingListener();
            GraffitiWsClient client = new GraffitiWsClient(cfg, "0.1.0-test", auth, listener);
            try {
                client.connect(null);
                assertTrue(listener.authedLatch.await(5, TimeUnit.SECONDS), "Should authenticate");
                assertEquals(1, mojangJoinCalls.get());

                // Fire 20 concurrent sends across multiple threads — must never fail with Send pending.
                CountDownLatch startGate = new CountDownLatch(1);
                List<Thread> senders = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    final int cx = i;
                    Thread t = new Thread(() -> {
                        try {
                            startGate.await();
                            assertTrue(client.sendSubscribe(cx, cx + 1, 0, 1));
                        } catch (InterruptedException ignored) {
                        }
                    });
                    t.start();
                    senders.add(t);
                }
                startGate.countDown();
                for (Thread t : senders) {
                    t.join(3000);
                }
                assertTrue(twentySubscribesLatch.await(5, TimeUnit.SECONDS), "All 20 concurrent frames must arrive");
                assertTrue(listener.disconnectLatch.await(5, TimeUnit.SECONDS));

                // Reconnect reusing cached token; server sends ErrNotWhitelisted(3) -> no Mojang fallback!
                client.connect(null, true);
                assertTrue(listener.errorLatch.await(5, TimeUnit.SECONDS));
                assertEquals(List.of(3), listener.errorCodes);
                assertEquals(1, mojangJoinCalls.get(), "ErrNotWhitelisted must not trigger Mojang fallback");
                assertFalse(client.isAutoReconnectEligible());
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    void rejectsOversizedFragmentedInboundMessageWithoutOom() throws Exception {
        UUID playerUuid = UUID.fromString("22222222-2222-2222-2222-222222222222");
        KeyPair hostId = generateEd25519Identity();
        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    performWsHandshake(sock);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();

                    ServerE2E e2e = acceptServerE2E(in, out, hostId, "");
                    byte[] hello = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                    writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "Oversize Node"));
                    readEncryptedFrame(in, e2e); // auth
                    // Stream > 16 MiB across fragmented non-final binary frames.
                    byte[] bigChunk = new byte[1024 * 1024];
                    for (int i = 0; i < 18; i++) {
                        writeRawWsFrame(out, i == 0 ? 0x02 : 0x00, bigChunk);
                    }
                    Thread.sleep(500);
                } catch (Exception ignored) {
                }
            }, "test-ws-oversized");
            srvThread.setDaemon(true);
            srvThread.start();

            Path cfgPath = tempDir.resolve("client-oversized.json");
            Files.writeString(cfgPath, """
                    {
                      "serverUrl": "ws://127.0.0.1:%d/ws",
                      "autoConnect": true
                    }
                    """.formatted(ss.getLocalPort()));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(playerUuid, "Steve", "access-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                }
            };
            RecordingListener listener = new RecordingListener();
            GraffitiWsClient client = new GraffitiWsClient(cfg, "0.1.0-test", auth, listener);
            try {
                client.connect(null);
                assertTrue(listener.disconnectLatch.await(5, TimeUnit.SECONDS),
                        "Client must abort oversized inbound fragmented stream");
                assertEquals(GraffitiWsClient.ConnectionState.ERROR, client.getState());
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    void flushAndDisconnectWaitsForCreateAckBeforeClosing() throws Exception {
        UUID playerUuid = UUID.fromString("33333333-3333-3333-3333-333333333333");
        CountDownLatch createReceivedOnServer = new CountDownLatch(1);
        KeyPair hostId = generateEd25519Identity();
        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    performWsHandshake(sock);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();

                    ServerE2E e2e = acceptServerE2E(in, out, hostId, "");
                    byte[] hello = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                    writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "Flush Node"));

                    byte[] auth = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                    writeEncryptedFrame(out, e2e, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-flush"));

                    byte[] next = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame cf = GraffitiProtocol.decodeFrame(next);
                    assertEquals(GraffitiProtocol.MSG_CREATE, cf.type());
                    createReceivedOnServer.countDown();
                    Thread.sleep(60);
                    writeEncryptedFrame(out, e2e, encodeCreateAck(cf.requestId(), 777L, 12L));
                    Thread.sleep(300);
                } catch (Exception ignored) {
                }
            }, "test-ws-flush");
            srvThread.setDaemon(true);
            srvThread.start();

            Path cfgPath = tempDir.resolve("client-flush.json");
            Files.writeString(cfgPath, """
                    {
                      "serverUrl": "ws://127.0.0.1:%d/ws",
                      "autoConnect": true
                    }
                    """.formatted(ss.getLocalPort()));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(playerUuid, "Alex", "access-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                }
            };
            RecordingListener listener = new RecordingListener();
            GraffitiWsClient client = new GraffitiWsClient(cfg, "0.3.0-test", auth, listener);
            try {
                client.connect(null);
                assertTrue(listener.authedLatch.await(5, TimeUnit.SECONDS));
                assertEquals(playerUuid, client.getAuthenticatedUuid());
                assertEquals("Alex", client.getAuthenticatedUsername());

                byte[] qv = dev.graffiti.raycast.RayTriangleMath.packQuadVerts(
                        new org.joml.Vector3f(1, 1, 0),
                        new org.joml.Vector3f(1, 0, 0),
                        new org.joml.Vector3f(0, 0, 0),
                        new org.joml.Vector3f(0, 1, 0));
                int[] px = new int[16 * 16];
                px[0] = dev.graffiti.canvas.MapArtPalette.argb(4, dev.graffiti.canvas.MapArtPalette.Tone.HIGH);
                byte[] compressed = GraffitiProtocol.compressArgbToZlibRgba8BinaryAlpha(px, 16, 16);
                int reqId = client.allocateRequestId();
                byte[] frame = GraffitiProtocol.encodeCreate(reqId, List.of(
                        new GraffitiProtocol.CreateLayer(0, 64, 0, 0, 2, qv, 16, 16, 1L, compressed)));
                assertTrue(client.sendPreparedCreateFrame(frame));

                long t0 = System.nanoTime();
                client.flushAndDisconnect("left mc", reqId, 4000L);

                assertTrue(createReceivedOnServer.await(3, TimeUnit.SECONDS), "Server must receive MsgCreate");
                assertTrue(listener.createAckLatch.await(3, TimeUnit.SECONDS), "Client must receive CreateAck before closing");
                assertTrue(listener.disconnectLatch.await(3, TimeUnit.SECONDS), "Client must disconnect after CreateAck");
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                assertTrue(elapsedMs < 2000L, "flushAndDisconnect should complete right after CreateAck, took " + elapsedMs + "ms");
                assertEquals(GraffitiWsClient.ConnectionState.DISCONNECTED, client.getState());
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    void enforcesInviteFingerprintOnFirstConnectSanitizesNodeNameAndRejectsRelayErrors() throws Exception {
        UUID playerUuid = UUID.fromString("44444444-4444-4444-4444-444444444444");
        KeyPair hostId1 = generateEd25519Identity();
        KeyPair hostId2 = generateEd25519Identity();
        byte[] spki1 = hostId1.getPublic().getEncoded();
        byte[] rawPub1 = Arrays.copyOfRange(spki1, ED25519_SPKI_PREFIX.length, spki1.length);
        String invite1 = GraffitiE2E.formatInviteCode("K7M4P2", rawPub1);
        AtomicInteger attempt = new AtomicInteger();

        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                while (!ss.isClosed()) {
                    try (Socket sock = ss.accept()) {
                        int n = attempt.incrementAndGet();
                        performWsHandshake(sock);
                        InputStream in = sock.getInputStream();
                        OutputStream out = sock.getOutputStream();

                        if (n == 1) {
                            // Attempt 1: Relay reports host offline (13).
                            writeWsBinaryFrame(out, encodeError(0, GraffitiProtocol.ERR_HOST_OFFLINE, "host offline"));
                            Thread.sleep(100);
                        } else if (n == 2) {
                            // Attempt 2 (FIRST E2E connect!): malicious relay responds with DIFFERENT key hostId2.
                            // Must be rejected immediately by invite fingerprint check (NO TOFU MITM!).
                            acceptServerE2E(in, out, hostId2, "K7M4P2");
                            Thread.sleep(150);
                        } else {
                            // Attempt 3: valid E2E with expected hostId1, sends §/Bidi dirty nodeName -> must be sanitized.
                            ServerE2E e2e = acceptServerE2E(in, out, hostId1, "K7M4P2");
                            byte[] hello = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                            writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "House §cOf Friends\u202E"));
                            byte[] auth = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                            writeEncryptedFrame(out, e2e, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-room"));
                            Thread.sleep(150);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "test-ws-invite");
            srvThread.setDaemon(true);
            srvThread.start();

            Path cfgPath = tempDir.resolve("client-invite.json");
            Files.writeString(cfgPath, """
                    {
                      "relayUrl": "ws://127.0.0.1:%d",
                      "autoConnect": true
                    }
                    """.formatted(ss.getLocalPort()));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
            cfg.setRoomCodeForServer("play.friends.mc", invite1);
            GraffitiConfig.ConnectionTarget target = cfg.resolveTarget("play.friends.mc:25565");

            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(playerUuid, "Alex", "mc-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                }
            };
            RecordingListener listener = new RecordingListener();
            GraffitiWsClient client = new GraffitiWsClient(cfg, "0.5.0-test", auth, listener);
            try {
                // 1. Pre-E2E HostOffline (13)
                client.connect(null, target, true);
                assertTrue(listener.errorLatch.await(3, TimeUnit.SECONDS));
                assertEquals(GraffitiWsClient.FailureKind.HOST_OFFLINE, client.getFailureKind());
                assertTrue(client.isAutoReconnectEligible());

                // 2. First E2E connect with attacker's key hostId2 MUST fail HOST_KEY_MISMATCH!
                client.disconnect("retry");
                client.connect(null, target, true);
                long deadline = System.currentTimeMillis() + 3000L;
                while (client.getFailureKind() != GraffitiWsClient.FailureKind.HOST_KEY_MISMATCH
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(GraffitiWsClient.FailureKind.HOST_KEY_MISMATCH, client.getFailureKind());
                assertFalse(client.isAutoReconnectEligible());

                // 3. Real node hostId1 connects, verifies fingerprint & sanitizes nodeName!
                client.disconnect("retry2");
                client.connect(null, target, true);
                assertTrue(listener.authedLatch.await(3, TimeUnit.SECONDS));
                assertEquals("House Of Friends", client.getConnectedNodeName());
                assertNotNull(cfg.getPinnedNodeKey(cfg.roomPinKey("K7M4P2")));
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    void rejectsForeignMojangServerIdPreventsTokenLeakAfterRepinAndBlocksDowngrade() throws Exception {
        UUID playerUuid = UUID.fromString("55555555-5555-5555-5555-555555555555");
        KeyPair hostId1 = generateEd25519Identity();
        KeyPair hostId2 = generateEd25519Identity();
        AtomicInteger attempt = new AtomicInteger();
        AtomicInteger joinCalls = new AtomicInteger();
        List<Integer> observedAuthModes = new CopyOnWriteArrayList<>();

        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                while (!ss.isClosed()) {
                    try (Socket sock = ss.accept()) {
                        int n = attempt.incrementAndGet();
                        performWsHandshake(sock);
                        InputStream in = sock.getInputStream();
                        OutputStream out = sock.getOutputStream();

                        if (n == 1) {
                            // 1. Valid direct host1 connection -> issues cached session token "tok-h1".
                            ServerE2E e2e = acceptServerE2E(in, out, hostId1, "");
                            byte[] hello = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                            writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "Host1"));
                            byte[] auth = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                            observedAuthModes.add((int) af.payload()[0]);
                            writeEncryptedFrame(out, e2e, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-h1"));
                            Thread.sleep(150);
                        } else if (n == 2) {
                            // 2. Host key changes to hostId2 -> TOFU mismatch!
                            acceptServerE2E(in, out, hostId2, "");
                            Thread.sleep(150);
                        } else if (n == 3) {
                            // 3. After repin/trust, connects to hostId2: MUST use Mojang auth (NOT cached tok-h1!),
                            // AND sends FOREIGN serverId to verify client rejects foreign serverId without calling joinServer!
                            ServerE2E e2e = acceptServerE2E(in, out, hostId2, "");
                            byte[] hello = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                            writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), "foreign-mc-server-id", "EvilNode"));
                            Thread.sleep(150);
                        } else if (n == 4) {
                            // 4. Legit hostId2 challenge -> verifies AuthModeMojang (0), NOT AuthModeToken (1),
                            // then injects plaintext frame (downgrade guard!).
                            ServerE2E e2e = acceptServerE2E(in, out, hostId2, "");
                            byte[] hello = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                            writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "Host2"));
                            byte[] auth = readEncryptedFrame(in, e2e);
                            GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                            observedAuthModes.add((int) af.payload()[0]);
                            writeEncryptedFrame(out, e2e, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-h2"));
                            Thread.sleep(50);
                            writeWsBinaryFrame(out, encodeChallenge(99, "plaintext-downgrade", "Evil"));
                            Thread.sleep(150);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "test-ws-repin-mojang");
            srvThread.setDaemon(true);
            srvThread.start();

            Path cfgPath = tempDir.resolve("client-repin.json");
            String directUrl = "ws://127.0.0.1:" + ss.getLocalPort() + "/ws";
            Files.writeString(cfgPath, """
                    {
                      "serverUrl": "%s",
                      "autoConnect": true
                    }
                    """.formatted(directUrl));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(playerUuid, "Alex", "mc-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                    joinCalls.incrementAndGet();
                }
            };
            RecordingListener listener = new RecordingListener();
            GraffitiWsClient client = new GraffitiWsClient(cfg, "0.5.0-test", auth, listener);
            try {
                // 1. First host1 auth -> joins via Mojang (joinCalls == 1)
                client.connect(null, true);
                assertTrue(listener.authedLatch.await(3, TimeUnit.SECONDS));
                assertEquals(1, joinCalls.get());

                // 2. Host2 triggers TOFU mismatch
                client.disconnect("retry1");
                client.connect(null, true);
                long deadline = System.currentTimeMillis() + 3000L;
                while (client.getFailureKind() != GraffitiWsClient.FailureKind.HOST_KEY_MISMATCH
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(GraffitiWsClient.FailureKind.HOST_KEY_MISMATCH, client.getFailureKind());

                // 3. Reset pin (simulate repin): host2 sends FOREIGN serverId -> MUST NOT call joinServer!
                assertTrue(cfg.clearPinnedNodeKey("direct:" + directUrl));
                client.clearCachedSession("direct:" + directUrl);
                client.disconnect("retry2");
                client.connect(null, true);
                deadline = System.currentTimeMillis() + 3000L;
                while (client.getFailureKind() != GraffitiWsClient.FailureKind.FRAME_ERROR
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(GraffitiWsClient.FailureKind.FRAME_ERROR, client.getFailureKind());
                assertEquals(1, joinCalls.get(), "Foreign serverId MUST NOT trigger Mojang joinServer!");

                // 4. Legit host2 challenge -> MUST re-auth with Mojang (mode 0, NOT cached tok-h1!), then fail on plaintext downgrade
                client.disconnect("retry3");
                client.connect(null, true);
                deadline = System.currentTimeMillis() + 3000L;
                while (client.getFailureKind() != GraffitiWsClient.FailureKind.FRAME_ERROR
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(GraffitiWsClient.FailureKind.FRAME_ERROR, client.getFailureKind());
                assertEquals(2, joinCalls.get(), "Repin MUST force fresh Mojang auth instead of leaking old token");
                assertEquals(List.of(GraffitiProtocol.AUTH_MODE_MOJANG, GraffitiProtocol.AUTH_MODE_MOJANG), observedAuthModes);
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    void negotiatesDownToV5WhenServerSelectsV5() throws Exception {
        UUID playerUuid = UUID.fromString("66666666-6666-6666-6666-666666666666");
        KeyPair hostId = generateEd25519Identity();
        List<Integer> clientInnerVersions = new CopyOnWriteArrayList<>();

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    performWsHandshake(sock);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();

                    // Read client E2EInit (v6 range [5..6]), respond with v5 E2EResponse.
                    byte[] raw = readWsBinaryFrame(in);
                    GraffitiProtocol.Frame init = GraffitiProtocol.decodeFrame(raw);
                    assertEquals(GraffitiProtocol.MSG_E2E_INIT, init.type());
                    ByteBuffer p = ByteBuffer.wrap(init.payload());
                    byte[] cliEcdh = new byte[32];
                    p.get(cliEcdh);
                    byte[] cliRnd = new byte[16];
                    p.get(cliRnd);
                    int codeLen = Short.toUnsignedInt(p.getShort());
                    p.position(p.position() + codeLen);
                    assertEquals(5, Short.toUnsignedInt(p.getShort()));
                    assertEquals(6, Short.toUnsignedInt(p.getShort()));

                    byte[] nodePubSpki = hostId.getPublic().getEncoded();
                    byte[] nodePubRaw = Arrays.copyOfRange(nodePubSpki, ED25519_SPKI_PREFIX.length, nodePubSpki.length);
                    KeyPair srvEcdhKp = KeyPairGenerator.getInstance("X25519").generateKeyPair();
                    byte[] srvSpki = srvEcdhKp.getPublic().getEncoded();
                    byte[] srvEcdhRaw = Arrays.copyOfRange(srvSpki, X25519_SPKI_PREFIX.length, srvSpki.length);
                    byte[] srvRnd = new byte[16];
                    new SecureRandom().nextBytes(srvRnd);
                    byte[] transcript = GraffitiE2E.handshakeTranscript(nodePubRaw, cliEcdh, cliRnd, srvEcdhRaw, srvRnd, "", 5, 6, 5);
                    Signature signer = Signature.getInstance("Ed25519");
                    signer.initSign(hostId.getPrivate());
                    signer.update(transcript);
                    byte[] sig = signer.sign();

                    // Respond strictly with v5 frame + 144-byte E2EResponse payload.
                    ByteArrayOutputStream respOut = new ByteArrayOutputStream();
                    DataOutputStream dos = new DataOutputStream(respOut);
                    dos.writeShort(5);
                    dos.writeByte(GraffitiProtocol.MSG_E2E_RESPONSE);
                    dos.writeByte(0);
                    dos.writeInt(init.requestId());
                    dos.write(nodePubRaw);
                    dos.write(srvEcdhRaw);
                    dos.write(srvRnd);
                    dos.write(sig);
                    writeWsBinaryFrame(out, respOut.toByteArray());

                    // Derive ServerE2E matching client.
                    byte[] cSpki = new byte[X25519_SPKI_PREFIX.length + 32];
                    System.arraycopy(X25519_SPKI_PREFIX, 0, cSpki, 0, X25519_SPKI_PREFIX.length);
                    System.arraycopy(cliEcdh, 0, cSpki, X25519_SPKI_PREFIX.length, 32);
                    PublicKey cliKey = KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(cSpki));
                    KeyAgreement ka = KeyAgreement.getInstance("XDH");
                    ka.init(srvEcdhKp.getPrivate());
                    ka.doPhase(cliKey, true);
                    byte[] shared = ka.generateSecret();
                    MessageDigest sha = MessageDigest.getInstance("SHA-256");
                    sha.update(cliRnd);
                    sha.update(srvRnd);
                    byte[] salt = sha.digest();
                    byte[] infoDomain = "graffiti-e2e-v1-keys\0".getBytes(StandardCharsets.US_ASCII);
                    ByteBuffer info = ByteBuffer.allocate(infoDomain.length + 32 * 3 + 2);
                    info.put(infoDomain).put(nodePubRaw).put(cliEcdh).put(srvEcdhRaw).putShort((short) 0);
                    Mac ext = Mac.getInstance("HmacSHA256");
                    ext.init(new SecretKeySpec(salt, "HmacSHA256"));
                    byte[] prk = ext.doFinal(shared);
                    byte[] okm = new byte[72];
                    byte[] prev = new byte[0];
                    int off = 0;
                    byte ctr = 1;
                    while (off < okm.length) {
                        Mac exp = Mac.getInstance("HmacSHA256");
                        exp.init(new SecretKeySpec(prk, "HmacSHA256"));
                        exp.update(prev);
                        exp.update(info.array());
                        exp.update(ctr++);
                        prev = exp.doFinal();
                        int take = Math.min(prev.length, okm.length - off);
                        System.arraycopy(prev, 0, okm, off, take);
                        off += take;
                    }
                    ServerE2E e2e = new ServerE2E(
                            new SecretKeySpec(okm, 32, 32, "AES"),
                            new SecretKeySpec(okm, 0, 32, "AES"),
                            Arrays.copyOfRange(okm, 68, 72),
                            Arrays.copyOfRange(okm, 64, 68),
                            GraffitiE2E.deriveMojangServerId(transcript));

                    // Verify client stepped down to v5 in outer AND inner Hello!
                    byte[] helloRaw = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(helloRaw);
                    assertEquals(5, hf.version());
                    clientInnerVersions.add(hf.version());

                    // Reply with v5 AuthChallenge & v5 encrypted AAD.
                    ByteArrayOutputStream cb = new ByteArrayOutputStream();
                    DataOutputStream cout = new DataOutputStream(cb);
                    cout.writeShort(5);
                    cout.writeByte(GraffitiProtocol.MSG_AUTH_CHALLENGE);
                    cout.writeByte(0);
                    cout.writeInt(hf.requestId());
                    byte[] idBytes = e2e.mojangServerId.getBytes(StandardCharsets.UTF_8);
                    cout.writeShort(idBytes.length);
                    cout.write(idBytes);
                    cout.writeLong(System.currentTimeMillis() + 30000L);
                    cout.writeShort(2);
                    cout.writeBytes("V5");
                    byte[] challengeV5 = cb.toByteArray();

                    long seq = e2e.sendSeq++;
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, e2e.sendKey,
                            new GCMParameterSpec(128, ByteBuffer.allocate(12).put(e2e.sendIv).putLong(seq).array()));
                    cipher.updateAAD(ByteBuffer.allocate(17)
                            .putShort((short) 5).put((byte) GraffitiProtocol.MSG_ENCRYPTED).put((byte) 0).putInt(0)
                            .put((byte) 2).putLong(seq).array());
                    byte[] ct = cipher.doFinal(challengeV5);
                    writeWsBinaryFrame(out, GraffitiProtocol.encodeEncryptedWithVersion(5, 0, seq, ct));

                    byte[] authRaw = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(authRaw);
                    assertEquals(5, af.version());
                    clientInnerVersions.add(af.version());

                    byte[] ackV5 = GraffitiProtocol.withFrameVersion(5, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok5"));
                    long seq2 = e2e.sendSeq++;
                    Cipher cipher2 = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher2.init(Cipher.ENCRYPT_MODE, e2e.sendKey,
                            new GCMParameterSpec(128, ByteBuffer.allocate(12).put(e2e.sendIv).putLong(seq2).array()));
                    cipher2.updateAAD(ByteBuffer.allocate(17)
                            .putShort((short) 5).put((byte) GraffitiProtocol.MSG_ENCRYPTED).put((byte) 0).putInt(0)
                            .put((byte) 2).putLong(seq2).array());
                    writeWsBinaryFrame(out, GraffitiProtocol.encodeEncryptedWithVersion(5, 0, seq2, cipher2.doFinal(ackV5)));
                    Thread.sleep(200);
                } catch (Exception ignored) {
                }
            }, "test-v5-negotiate");
            srvThread.setDaemon(true);
            srvThread.start();

            Path cfgPath = tempDir.resolve("client-v5.json");
            String directUrl = "ws://127.0.0.1:" + ss.getLocalPort() + "/ws";
            Files.writeString(cfgPath, """
                    {
                      "serverUrl": "%s",
                      "autoConnect": true
                    }
                    """.formatted(directUrl));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(playerUuid, "Alex", "mc-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                }
            };
            RecordingListener rec = new RecordingListener();
            GraffitiWsClient client = new GraffitiWsClient(cfg, "0.4.1-test", auth, rec);
            try {
                client.connect(null);
                assertTrue(rec.authedLatch.await(5, TimeUnit.SECONDS), "expected client to negotiate v5 and authenticate");
                assertEquals(List.of(5, 5), clientInnerVersions);
            } finally {
                client.shutdown();
            }
        }
    }

    private static byte[] encodeCreateAck(int reqId, long drawingId, long seq) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_CREATE_ACK);
        out.writeByte(0);
        out.writeInt(reqId);
        out.writeLong(drawingId);
        out.writeLong(seq);
        out.writeLong(System.currentTimeMillis());
        return b.toByteArray();
    }

    private static void performWsHandshake(Socket sock) throws Exception {
        InputStream in = sock.getInputStream();
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException();
            hdr.write(b);
            byte[] arr = hdr.toByteArray();
            int n = arr.length;
            if (n >= 4 && arr[n - 4] == '\r' && arr[n - 3] == '\n' && arr[n - 2] == '\r' && arr[n - 1] == '\n') {
                break;
            }
        }
        String req = hdr.toString(StandardCharsets.US_ASCII);
        String key = "";
        for (String line : req.split("\r\n")) {
            if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                key = line.substring(line.indexOf(':') + 1).trim();
            }
        }
        String accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        sock.getOutputStream().write(resp.getBytes(StandardCharsets.US_ASCII));
        sock.getOutputStream().flush();
    }

    private static byte[] readWsBinaryFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) throw new EOFException();
        int b1 = in.read();
        if (b1 < 0) throw new EOFException();
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | (in.read() & 0xFF);
            }
        }
        byte[] mask = new byte[4];
        if (masked && in.readNBytes(mask, 0, 4) != 4) throw new EOFException();
        byte[] payload = in.readNBytes((int) len);
        if (payload.length != len) throw new EOFException();
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return payload;
    }

    private static void writeWsBinaryFrame(OutputStream out, byte[] payload) throws IOException {
        writeRawWsFrame(out, 0x82, payload);
    }

    private static void writeRawWsFrame(OutputStream out, int firstByte, byte[] payload) throws IOException {
        out.write(firstByte);
        if (payload.length < 126) {
            out.write(payload.length);
        } else if (payload.length <= 65535) {
            out.write(126);
            out.write((payload.length >> 8) & 0xFF);
            out.write(payload.length & 0xFF);
        } else {
            out.write(127);
            long len = payload.length;
            for (int i = 7; i >= 0; i--) {
                out.write((int) ((len >>> (i * 8)) & 0xFF));
            }
        }
        out.write(payload);
        out.flush();
    }

    private static final byte[] X25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00
    };
    private static final byte[] ED25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    private static final class ServerE2E {
        final SecretKeySpec sendKey;
        final SecretKeySpec recvKey;
        final byte[] sendIv;
        final byte[] recvIv;
        final String mojangServerId;
        long sendSeq = 1L;
        long recvSeq = 1L;

        ServerE2E(SecretKeySpec sendKey, SecretKeySpec recvKey, byte[] sendIv, byte[] recvIv, String mojangServerId) {
            this.sendKey = sendKey;
            this.recvKey = recvKey;
            this.sendIv = sendIv;
            this.recvIv = recvIv;
            this.mojangServerId = mojangServerId;
        }
    }

    private static KeyPair generateEd25519Identity() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static ServerE2E acceptServerE2E(InputStream in, OutputStream out, KeyPair hostId, String expectedRoomCode)
            throws Exception {
        byte[] raw = readWsBinaryFrame(in);
        GraffitiProtocol.Frame f = GraffitiProtocol.decodeFrame(raw);
        assertEquals(GraffitiProtocol.MSG_E2E_INIT, f.type());

        ByteBuffer p = ByteBuffer.wrap(f.payload());
        byte[] cliEcdh = new byte[32];
        p.get(cliEcdh);
        byte[] cliRnd = new byte[16];
        p.get(cliRnd);
        int codeLen = Short.toUnsignedInt(p.getShort());
        byte[] codeBytes = new byte[codeLen];
        p.get(codeBytes);
        String roomCode = new String(codeBytes, StandardCharsets.UTF_8);
        assertEquals(expectedRoomCode, roomCode);
        if (f.version() >= 6) {
            int cliMin = Short.toUnsignedInt(p.getShort());
            int cliMax = Short.toUnsignedInt(p.getShort());
            assertTrue(cliMin <= cliMax);
        }

        byte[] nodePubSpki = hostId.getPublic().getEncoded();
        byte[] nodePubRaw = Arrays.copyOfRange(nodePubSpki, ED25519_SPKI_PREFIX.length, nodePubSpki.length);

        KeyPair srvEcdhKp = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        byte[] srvSpki = srvEcdhKp.getPublic().getEncoded();
        byte[] srvEcdhRaw = Arrays.copyOfRange(srvSpki, X25519_SPKI_PREFIX.length, srvSpki.length);
        byte[] srvRnd = new byte[16];
        new SecureRandom().nextBytes(srvRnd);

        byte[] transcript = GraffitiE2E.handshakeTranscript(nodePubRaw, cliEcdh, cliRnd, srvEcdhRaw, srvRnd, roomCode);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(hostId.getPrivate());
        signer.update(transcript);
        byte[] sig = signer.sign();

        ByteArrayOutputStream respOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(respOut);
        dos.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        dos.writeByte(GraffitiProtocol.MSG_E2E_RESPONSE);
        dos.writeByte(0);
        dos.writeInt(f.requestId());
        dos.write(nodePubRaw);
        dos.write(srvEcdhRaw);
        dos.write(srvRnd);
        dos.write(sig);
        if (GraffitiProtocol.PROTOCOL_VERSION >= 6) {
            dos.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
            dos.writeShort(GraffitiProtocol.PROTOCOL_MIN_VERSION);
            dos.writeShort(GraffitiProtocol.PROTOCOL_MAX_VERSION);
        }
        dos.flush();
        writeWsBinaryFrame(out, respOut.toByteArray());

        byte[] cSpki = new byte[X25519_SPKI_PREFIX.length + 32];
        System.arraycopy(X25519_SPKI_PREFIX, 0, cSpki, 0, X25519_SPKI_PREFIX.length);
        System.arraycopy(cliEcdh, 0, cSpki, X25519_SPKI_PREFIX.length, 32);
        PublicKey cliKey = KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(cSpki));
        KeyAgreement ka = KeyAgreement.getInstance("XDH");
        ka.init(srvEcdhKp.getPrivate());
        ka.doPhase(cliKey, true);
        byte[] shared = ka.generateSecret();

        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(cliRnd);
        sha.update(srvRnd);
        byte[] salt = sha.digest();

        byte[] infoDomain = "graffiti-e2e-v1-keys\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer info = ByteBuffer.allocate(infoDomain.length + 32 * 3 + 2 + codeBytes.length);
        info.put(infoDomain).put(nodePubRaw).put(cliEcdh).put(srvEcdhRaw).putShort((short) codeBytes.length).put(codeBytes);

        Mac ext = Mac.getInstance("HmacSHA256");
        ext.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = ext.doFinal(shared);
        byte[] okm = new byte[72];
        byte[] prev = new byte[0];
        int off = 0;
        byte ctr = 1;
        while (off < okm.length) {
            Mac exp = Mac.getInstance("HmacSHA256");
            exp.init(new SecretKeySpec(prk, "HmacSHA256"));
            exp.update(prev);
            exp.update(info.array());
            exp.update(ctr++);
            prev = exp.doFinal();
            int take = Math.min(prev.length, okm.length - off);
            System.arraycopy(prev, 0, okm, off, take);
            off += take;
        }
        return new ServerE2E(
                new SecretKeySpec(okm, 32, 32, "AES"),
                new SecretKeySpec(okm, 0, 32, "AES"),
                Arrays.copyOfRange(okm, 68, 72),
                Arrays.copyOfRange(okm, 64, 68),
                GraffitiE2E.deriveMojangServerId(transcript));
    }

    private static byte[] readEncryptedFrame(InputStream in, ServerE2E e2e) throws Exception {
        byte[] raw = readWsBinaryFrame(in);
        GraffitiProtocol.Frame outer = GraffitiProtocol.decodeFrame(raw);
        assertEquals(GraffitiProtocol.MSG_ENCRYPTED, outer.type());
        GraffitiProtocol.EncryptedPayload enc = GraffitiProtocol.decodeEncrypted(outer.payload());
        assertEquals(e2e.recvSeq, enc.seq());
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, e2e.recvKey,
                new GCMParameterSpec(128, ByteBuffer.allocate(12).put(e2e.recvIv).putLong(enc.seq()).array()));
        cipher.updateAAD(ByteBuffer.allocate(17)
                .putShort((short) outer.version())
                .put((byte) outer.type())
                .put((byte) outer.flags())
                .putInt(outer.requestId())
                .put((byte) 1)
                .putLong(enc.seq())
                .array());
        e2e.recvSeq++;
        return cipher.doFinal(enc.ciphertext());
    }

    private static void writeEncryptedFrame(OutputStream out, ServerE2E e2e, byte[] innerPlainFrame) throws Exception {
        long seq = e2e.sendSeq++;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, e2e.sendKey,
                new GCMParameterSpec(128, ByteBuffer.allocate(12).put(e2e.sendIv).putLong(seq).array()));
        cipher.updateAAD(ByteBuffer.allocate(17)
                .putShort((short) GraffitiProtocol.PROTOCOL_VERSION)
                .put((byte) GraffitiProtocol.MSG_ENCRYPTED)
                .put((byte) 0)
                .putInt(0)
                .put((byte) 2)
                .putLong(seq)
                .array());
        byte[] ct = cipher.doFinal(innerPlainFrame);
        writeWsBinaryFrame(out, GraffitiProtocol.encodeEncrypted(0, seq, ct));
    }

    private static byte[] encodeChallenge(int reqId, String serverId, String nodeName) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_AUTH_CHALLENGE);
        out.writeByte(0);
        out.writeInt(reqId);
        byte[] utf8 = serverId.getBytes(StandardCharsets.UTF_8);
        out.writeShort(utf8.length);
        out.write(utf8);
        out.writeLong(System.currentTimeMillis() + 30000L);
        byte[] nameBytes = nodeName.getBytes(StandardCharsets.UTF_8);
        out.writeShort(nameBytes.length);
        out.write(nameBytes);
        if (GraffitiProtocol.PROTOCOL_VERSION >= 6) {
            out.writeShort(GraffitiProtocol.PROTOCOL_MIN_VERSION);
            out.writeShort(GraffitiProtocol.PROTOCOL_MAX_VERSION);
        }
        return b.toByteArray();
    }

    private static byte[] encodeAuthAck(int reqId, UUID uuid, String name, String token) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_AUTH_ACK);
        out.writeByte(0);
        out.writeInt(reqId);
        out.writeLong(uuid.getMostSignificantBits());
        out.writeLong(uuid.getLeastSignificantBits());
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        out.writeShort(nameBytes.length);
        out.write(nameBytes);
        byte[] tokBytes = token.getBytes(StandardCharsets.UTF_8);
        out.writeShort(tokBytes.length);
        out.write(tokBytes);
        out.writeLong(System.currentTimeMillis() + 600_000L);
        out.writeLong(System.currentTimeMillis() + 3_600_000L);
        out.writeByte(0);
        return b.toByteArray();
    }

    private static byte[] encodeError(int reqId, int code, String message) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_ERROR);
        out.writeByte(0);
        out.writeInt(reqId);
        out.writeShort(code);
        byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
        out.writeShort(msgBytes.length);
        out.write(msgBytes);
        return b.toByteArray();
    }
}
