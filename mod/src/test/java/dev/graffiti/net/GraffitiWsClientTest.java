package dev.graffiti.net;

import dev.graffiti.config.GraffitiConfig;
import net.minecraft.client.Minecraft;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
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

        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                while (!ss.isClosed()) {
                    try (Socket sock = ss.accept()) {
                        int connNum = serverConnections.incrementAndGet();
                        performWsHandshake(sock);
                        InputStream in = sock.getInputStream();
                        OutputStream out = sock.getOutputStream();

                        // 1. Read Hello, send AuthChallenge
                        byte[] hello = readWsBinaryFrame(in);
                        GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                        assertEquals(GraffitiProtocol.MSG_HELLO, hf.type());
                        writeWsBinaryFrame(out, encodeChallenge(hf.requestId(), "srv-id-" + connNum));

                        // 2. Read Auth
                        byte[] auth = readWsBinaryFrame(in);
                        GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                        assertEquals(GraffitiProtocol.MSG_AUTH, af.type());

                        if (connNum == 1) {
                            // First connection succeeds with Mojang -> issues token "tok-1"
                            writeWsBinaryFrame(out, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-1"));
                            // Drain 20 concurrent Subscribe frames
                            for (int i = 0; i < 20; i++) {
                                byte[] frameBytes = readWsBinaryFrame(in);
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
                            writeWsBinaryFrame(out, encodeError(af.requestId(), 3, "not whitelisted"));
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
        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    performWsHandshake(sock);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();

                    byte[] hello = readWsBinaryFrame(in);
                    GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                    writeWsBinaryFrame(out, encodeChallenge(hf.requestId(), "srv-id"));
                    readWsBinaryFrame(in); // auth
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
        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srvThread = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    performWsHandshake(sock);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();

                    byte[] hello = readWsBinaryFrame(in);
                    GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                    writeWsBinaryFrame(out, encodeChallenge(hf.requestId(), "srv-flush"));

                    byte[] auth = readWsBinaryFrame(in);
                    GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                    writeWsBinaryFrame(out, encodeAuthAck(af.requestId(), playerUuid, "Alex", "tok-flush"));

                    byte[] next = readWsBinaryFrame(in);
                    GraffitiProtocol.Frame cf = GraffitiProtocol.decodeFrame(next);
                    assertEquals(GraffitiProtocol.MSG_CREATE, cf.type());
                    createReceivedOnServer.countDown();
                    Thread.sleep(60);
                    writeWsBinaryFrame(out, encodeCreateAck(cf.requestId(), 777L, 12L));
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

    private static byte[] encodeChallenge(int reqId, String serverId) throws IOException {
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
