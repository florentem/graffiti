package dev.graffiti.world;

import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.net.GraffitiE2E;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.net.GraffitiWsClient;
import dev.graffiti.projection.GraffitiLayerData;
import dev.graffiti.raycast.RayTriangleMath;
import dev.graffiti.render.GraffitiWorldStore;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.joml.Vector3f;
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
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WorldContextManagerTest {
    @TempDir
    Path tempDir;

    private static String translationKey(MutableComponent component) {
        TranslatableContents contents = assertInstanceOf(TranslatableContents.class, component.getContents());
        return contents.getKey();
    }

    @Test
    void formatPlayerErrorMapsKnownErrorCodesAndLimitSubtypes() {
        assertEquals("graffiti.chat.error.bad_protocol", translationKey(WorldContextManager.formatPlayerError(1, "v1")));
        assertEquals("graffiti.chat.error.unauthorized", translationKey(WorldContextManager.formatPlayerError(2, "")));
        assertEquals("graffiti.chat.error.not_whitelisted", translationKey(WorldContextManager.formatPlayerError(3, "")));
        assertEquals("graffiti.chat.error.unknown_server", translationKey(WorldContextManager.formatPlayerError(4, "")));
        assertEquals("graffiti.chat.error.no_world_context", translationKey(WorldContextManager.formatPlayerError(5, "")));
        assertEquals("graffiti.chat.error.rate_limited", translationKey(WorldContextManager.formatPlayerError(6, "")));

        assertEquals("graffiti.chat.error.limit_surface",
                translationKey(WorldContextManager.formatPlayerError(7, "per-surface layer limit exceeded")));
        assertEquals("graffiti.chat.error.limit_drawings",
                translationKey(WorldContextManager.formatPlayerError(7, "player drawing limit reached")));
        assertEquals("graffiti.chat.error.limit_texels",
                translationKey(WorldContextManager.formatPlayerError(7, "texel budget exceeded")));
        assertEquals("graffiti.chat.error.limit_exceeded",
                translationKey(WorldContextManager.formatPlayerError(7, "other limit")));

        assertEquals("graffiti.chat.error.invalid_payload", translationKey(WorldContextManager.formatPlayerError(8, "")));
        assertEquals("graffiti.chat.error.invalid_username",
                translationKey(WorldContextManager.formatPlayerError(8, "invalid Minecraft username")));
        assertEquals("graffiti.chat.error.mirror_conflict",
                translationKey(WorldContextManager.formatPlayerError(8, "address x is already bound to server \"y\"")));
        assertEquals("graffiti.chat.error.invalid_mirror",
                translationKey(WorldContextManager.formatPlayerError(8, "no mirror addresses specified")));
        assertEquals("graffiti.chat.error.internal", translationKey(WorldContextManager.formatPlayerError(9, "")));
        assertEquals("graffiti.chat.error.forbidden", translationKey(WorldContextManager.formatPlayerError(10, "")));
        assertEquals("graffiti.chat.error.not_found", translationKey(WorldContextManager.formatPlayerError(11, "")));
        assertEquals("graffiti.chat.error.player_not_found_mojang",
                translationKey(WorldContextManager.formatPlayerError(11, "player \"Notch\" not found in Mojang")));
        assertEquals("graffiti.chat.error.player_not_in_whitelist",
                translationKey(WorldContextManager.formatPlayerError(11, "player \"Steve\" not found in whitelist")));
        assertEquals("graffiti.chat.error.mirror_server_not_found",
                translationKey(WorldContextManager.formatPlayerError(11, "logical server \"pepeland\" not found")));
        assertEquals("graffiti.chat.error.unknown_room_code",
                translationKey(WorldContextManager.formatPlayerError(12, "room code not found")));
        assertEquals("graffiti.chat.error.host_offline",
                translationKey(WorldContextManager.formatPlayerError(13, "host offline")));
        assertEquals("graffiti.chat.error.node_busy",
                translationKey(WorldContextManager.formatPlayerError(14, "node busy")));
    }

    @Test
    void formatPlayerErrorHandlesUnknownCodeAndNullMessage() {
        MutableComponent unknown = WorldContextManager.formatPlayerError(99, "custom error");
        TranslatableContents contents = assertInstanceOf(TranslatableContents.class, unknown.getContents());
        assertEquals("graffiti.chat.error.generic", contents.getKey());
        assertArrayEquals(new Object[]{"custom error"}, contents.getArgs());

        MutableComponent nullMsg = WorldContextManager.formatPlayerError(99, null);
        TranslatableContents nullContents = assertInstanceOf(TranslatableContents.class, nullMsg.getContents());
        assertEquals("graffiti.chat.error.generic", nullContents.getKey());
        assertArrayEquals(new Object[]{""}, nullContents.getArgs());
    }

    @Test
    void handlesServerErrorPendingCleanupAndDeleteAckSafely() {
        GraffitiConfig cfg = GraffitiConfig.loadOrCreate(tempDir.resolve("cfg.json"));
        GraffitiWorldStore store = new GraffitiWorldStore();
        WorldContextManager mgr = new WorldContextManager(cfg, "0.1.0-test", store);

        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 1, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 1, 0));
        int[] px = new int[16 * 16];
        px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
        GraffitiLayerData layer = GraffitiLayerData.fromQuadVerts48(
                "live", 0L, 0L, "", new BlockPos(1, 64, 1), 1, 2, qv, 16, 16, 123L, px, 1L);

        // CreateAck links drawingId -> DeleteAck removes even before UpdatePush arrives.
        store.addPendingUpload(101, List.of(layer));
        mgr.onCreateAck(101, new GraffitiProtocol.CreateAck(555L, 10L, 1000L));
        assertEquals(1, store.getRenderSnapshot().layers().size());
        mgr.onDeleteAck(102, 555L);
        assertEquals(0, store.getRenderSnapshot().layers().size());

        // Server error removes matching pending upload and records error code cleanly.
        store.addPendingUpload(103, List.of(layer));
        mgr.onServerError(103, 4, "server is not registered in mirrors.json");
        assertEquals(0, store.getRenderSnapshot().layers().size());
        assertEquals(4, mgr.getLastServerErrorCode());

        // Background subscribe/fingerprint rate limits must not break state.
        mgr.onServerError(104, 6, "too many subscribe requests (rate limit)");
        assertEquals(6, mgr.getLastServerErrorCode());
        assertTrue(mgr.snapshot().lastServerError().contains("[6]"));

        // Admin ack callbacks update completion caches and clean up on disconnect.
        java.util.UUID zero = new java.util.UUID(0L, 0L);
        mgr.onWhitelistAck(201, new GraffitiProtocol.WhitelistAck(
                GraffitiProtocol.ADMIN_ACTION_ADD, true, zero, "Steve", 0L, List.of()));
        assertEquals(List.of("Steve"), mgr.getKnownWhitelistNames());
        mgr.onWhitelistAck(202, new GraffitiProtocol.WhitelistAck(
                GraffitiProtocol.ADMIN_ACTION_REMOVE, true, zero, "steve", 1L, List.of()));
        assertEquals(List.of(), mgr.getKnownWhitelistNames());

        mgr.onMirrorAck(203, new GraffitiProtocol.MirrorAck(
                GraffitiProtocol.ADMIN_ACTION_LIST, false, false, "", List.of(), 0L,
                List.of(new GraffitiProtocol.MirrorServer("main", List.of("play.example.com:25565")))));
        assertEquals(List.of("main"), mgr.getKnownMirrorServerNames());
        assertEquals(List.of("play.example.com:25565"), mgr.getKnownMirrorAddresses("MAIN"));

        mgr.onDisconnected("closed");
        assertEquals(List.of(), mgr.getKnownMirrorServerNames());
    }

    @Test
    void enforcesSelfDeleteOwnershipAndAutoSavesUnsavedDrawingOnUnexpectedExit() throws Exception {
        UUID alexUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID steveUuid = UUID.fromString("22222222-2222-2222-2222-222222222222");
        List<Integer> serverReceivedTypes = new CopyOnWriteArrayList<>();
        CountDownLatch deleteReceived = new CountDownLatch(1);
        CountDownLatch autoCreateReceived = new CountDownLatch(1);

        KeyPair hostId = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        try (ServerSocket ss = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread srv = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    performWsHandshake(sock);
                    InputStream in = sock.getInputStream();
                    OutputStream out = sock.getOutputStream();

                    ServerE2E e2e = acceptServerE2E(in, out, hostId, "");
                    byte[] hello = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame hf = GraffitiProtocol.decodeFrame(hello);
                    writeEncryptedFrame(out, e2e, encodeChallenge(hf.requestId(), e2e.mojangServerId, "WCM Node"));

                    byte[] auth = readEncryptedFrame(in, e2e);
                    GraffitiProtocol.Frame af = GraffitiProtocol.decodeFrame(auth);
                    writeEncryptedFrame(out, e2e, encodeAuthAck(af.requestId(), alexUuid, "Alex", "tok-wcm", false));

                    while (!sock.isClosed()) {
                        byte[] raw = readEncryptedFrame(in, e2e);
                        GraffitiProtocol.Frame f = GraffitiProtocol.decodeFrame(raw);
                        serverReceivedTypes.add(f.type());
                        if (f.type() == GraffitiProtocol.MSG_DELETE) {
                            writeEncryptedFrame(out, e2e, encodeDeleteAck(f.requestId(), 101L));
                            deleteReceived.countDown();
                        } else if (f.type() == GraffitiProtocol.MSG_CREATE) {
                            writeEncryptedFrame(out, e2e, encodeCreateAck(f.requestId(), 500L, 99L));
                            autoCreateReceived.countDown();
                        } else if (f.type() == GraffitiProtocol.MSG_EDIT) {
                            writeEncryptedFrame(out, e2e, encodeEditAck(f.requestId(), 101L, 100L));
                            autoCreateReceived.countDown();
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "test-wcm-ws");
            srv.setDaemon(true);
            srv.start();

            Path cfgPath = tempDir.resolve("wcm-ws.json");
            Files.writeString(cfgPath, """
                    {
                      "serverUrl": "ws://127.0.0.1:%d/ws",
                      "autoConnect": true
                    }
                    """.formatted(ss.getLocalPort()));
            GraffitiConfig cfg = GraffitiConfig.loadOrCreate(cfgPath);
            GraffitiWorldStore store = new GraffitiWorldStore();
            GraffitiWsClient.MojangAuthenticator auth = new GraffitiWsClient.MojangAuthenticator() {
                @Override
                public SessionCredentials currentPlayer(Minecraft minecraft) {
                    return new SessionCredentials(alexUuid, "Alex", "mc-tok");
                }

                @Override
                public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) {
                }
            };
            WorldContextManager mgr = new WorldContextManager(cfg, "0.3.0-test", store, auth);
            try {
                mgr.setSyncEnabledForTest(true);
                mgr.getWsClientForTest().connect(null, true);
                long deadline = System.currentTimeMillis() + 4000L;
                while (!mgr.getWsClientForTest().isAuthenticated() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(15);
                }
                assertTrue(mgr.getWsClientForTest().isAuthenticated());
                mgr.onContextAck(new GraffitiProtocol.ContextAck(1L, "main", 1L, "b1", "minecraft:overworld", "ext"));

                assertTrue(mgr.isOnlineSynced());
                assertFalse(mgr.isOnlineAdmin());
                assertTrue(mgr.canManageLayers(), "Regular online players must be able to open Layers tab for own drawings");

                byte[] qv = RayTriangleMath.packQuadVerts(
                        new Vector3f(1, 1, 0),
                        new Vector3f(1, 0, 0),
                        new Vector3f(0, 0, 0),
                        new Vector3f(0, 1, 0));
                int[] px = new int[16 * 16];
                px[0] = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH);
                store.applySnapshotBatch(new GraffitiProtocol.SnapshotBatch(0, 1, List.of(
                        new GraffitiProtocol.WireLayer(101L, 1L, alexUuid, "Alex", 1000L, 1, 64, 1, 0, 2, qv, 1, 16, 16, 1L, px),
                        new GraffitiProtocol.WireLayer(102L, 2L, steveUuid, "Steve", 2000L, 2, 64, 1, 0, 2, qv, 1, 16, 16, 1L, px)
                )));

                // Non-admin cannot send delete for Steve's drawing (102), CAN send delete for own drawing (101).
                assertFalse(mgr.deleteDrawing(false, 102L));
                assertTrue(mgr.deleteDrawing(false, 101L));
                assertTrue(deleteReceived.await(3, TimeUnit.SECONDS));

                // Verify server error formatting sanitizes control chars / formatting codes.
                String sanitizedErr = WorldContextManager.formatPlayerError(99, "§4Evil\u202EText\nline").getString();
                assertFalse(sanitizedErr.contains("§"));
                assertFalse(sanitizedErr.contains("\u202E"));
                assertFalse(sanitizedErr.contains("\n"));

                // Simulate unexpected level clear / server kick while editing an existing server drawing:
                // must send MsgEdit (not MsgCreate) and close gracefully on MsgEditAck.
                GraffitiLayerData unsaved = GraffitiLayerData.fromQuadVerts48(
                        "live:0", 0L, 0L, "", new BlockPos(5, 64, 5), 0, 2, qv, 16, 16, 1L, px, 1L);
                mgr.setUnexpectedExitSaveSupplier(() -> new WorldContextManager.PendingExitSave(101L, List.of(unsaved)));

                WorldContextManager.onLevelCleared();
                mgr.triggerDisconnectFlushForTest("kicked from mc server");

                assertTrue(autoCreateReceived.await(3, TimeUnit.SECONDS),
                        "Unsaved edit must be uploaded to server on level clear / kick");
                long waitDc = System.currentTimeMillis() + 3000L;
                while (mgr.getWsClientForTest().getState() != GraffitiWsClient.ConnectionState.DISCONNECTED
                        && System.currentTimeMillis() < waitDc) {
                    Thread.sleep(15);
                }
                assertEquals(GraffitiWsClient.ConnectionState.DISCONNECTED, mgr.getWsClientForTest().getState());
                assertTrue(serverReceivedTypes.contains(GraffitiProtocol.MSG_EDIT));
                assertFalse(serverReceivedTypes.contains(GraffitiProtocol.MSG_CREATE));
            } finally {
                mgr.getWsClientForTest().shutdown();
            }
        }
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
        out.write(0x82);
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
            p.getShort();
            p.getShort();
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
        var out = new DataOutputStream(b);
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

    private static byte[] encodeAuthAck(int reqId, UUID uuid, String name, String token, boolean isAdmin) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new DataOutputStream(b);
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
        out.writeByte(isAdmin ? 1 : 0);
        return b.toByteArray();
    }

    private static byte[] encodeDeleteAck(int reqId, long drawingId) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_DELETE_ACK);
        out.writeByte(0);
        out.writeInt(reqId);
        out.writeLong(drawingId);
        return b.toByteArray();
    }

    private static byte[] encodeCreateAck(int reqId, long drawingId, long seq) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_CREATE_ACK);
        out.writeByte(0);
        out.writeInt(reqId);
        out.writeLong(drawingId);
        out.writeLong(seq);
        out.writeLong(System.currentTimeMillis());
        return b.toByteArray();
    }

    private static byte[] encodeEditAck(int reqId, long drawingId, long seq) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        var out = new DataOutputStream(b);
        out.writeShort(GraffitiProtocol.PROTOCOL_VERSION);
        out.writeByte(GraffitiProtocol.MSG_EDIT_ACK);
        out.writeByte(0);
        out.writeInt(reqId);
        out.writeLong(drawingId);
        out.writeLong(seq);
        return b.toByteArray();
    }
}
