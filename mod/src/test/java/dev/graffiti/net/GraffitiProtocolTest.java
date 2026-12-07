package dev.graffiti.net;

import dev.graffiti.canvas.MapArtPalette;
import dev.graffiti.raycast.RayTriangleMath;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiProtocolTest {
    @Test
    void roundTripHelloAndWorldContextFrames() throws IOException {
        byte[] helloRaw = GraffitiProtocol.encodeHello(42, "0.1.0");
        GraffitiProtocol.Frame helloFrame = GraffitiProtocol.decodeFrame(helloRaw);
        assertEquals(GraffitiProtocol.PROTOCOL_VERSION, helloFrame.version());
        assertEquals(GraffitiProtocol.MSG_HELLO, helloFrame.type());
        assertEquals(42, helloFrame.requestId());

        List<GraffitiProtocol.ChunkFingerprint> fps = List.of(
                new GraffitiProtocol.ChunkFingerprint(-3, 7, 0x123456789ABCDEF0L),
                new GraffitiProtocol.ChunkFingerprint(0, 0, -9876543210123L)
        );
        byte[] ctxRaw = GraffitiProtocol.encodeWorldContext(
                99,
                "mc.example.org:25565",
                "minecraft:the_nether",
                "minecraft:the_nether",
                -123456789L,
                "xaero:-42",
                false,
                fps);

        GraffitiProtocol.Frame ctxFrame = GraffitiProtocol.decodeFrame(ctxRaw);
        assertEquals(GraffitiProtocol.MSG_WORLD_CONTEXT, ctxFrame.type());
        assertEquals(99, ctxFrame.requestId());

        GraffitiProtocol.DecodedWorldContext decoded = GraffitiProtocol.decodeWorldContext(ctxFrame.payload());
        assertEquals("mc.example.org:25565", decoded.rawAddress());
        assertEquals("minecraft:the_nether", decoded.dimId());
        assertEquals("minecraft:the_nether", decoded.dimTypeId());
        assertEquals(-123456789L, decoded.biomeZoomSeed());
        assertEquals("xaero:-42", decoded.externalWorldId());
        assertFalse(decoded.viaLogin());
        assertEquals(fps, decoded.fingerprints());
    }

    @Test
    void decodeServerPayloadsMatchesGoWireFormat() throws IOException {
        // Имитация бинарного AuthAck от Go-сервера (v2 с флагом isAdmin).
        UUID expectedUuid = UUID.fromString("11223344-5566-7788-99aa-bbccddeeff00");
        ByteArrayOutputStream authAckBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(authAckBytes)) {
            out.writeLong(expectedUuid.getMostSignificantBits());
            out.writeLong(expectedUuid.getLeastSignificantBits());
            writeUtf(out, "Steve");
            writeUtf(out, "secret-token");
            out.writeLong(1700001800L);
            out.writeLong(1700043200L);
            out.writeByte(1);
        }
        GraffitiProtocol.AuthAck authAck = GraffitiProtocol.decodeAuthAck(authAckBytes.toByteArray());
        assertEquals(expectedUuid, authAck.uuid());
        assertEquals("Steve", authAck.username());
        assertEquals("secret-token", authAck.sessionToken());
        assertEquals(1700001800L, authAck.expiresAtUnixMs());
        assertEquals(1700043200L, authAck.maxValidUntilUnixMs());
        assertTrue(authAck.isAdmin());

        // Имитация бинарного ContextAck от Go-сервера.
        ByteArrayOutputStream ctxAckBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(ctxAckBytes)) {
            out.writeLong(5L);
            writeUtf(out, "play.example.com:25565");
            out.writeLong(12L);
            writeUtf(out, "survival-1");
            writeUtf(out, "minecraft:overworld");
            writeUtf(out, "external_id");
        }
        GraffitiProtocol.ContextAck ctxAck = GraffitiProtocol.decodeContextAck(ctxAckBytes.toByteArray());
        assertEquals(5L, ctxAck.serverId());
        assertEquals("play.example.com:25565", ctxAck.serverName());
        assertEquals(12L, ctxAck.backendId());
        assertEquals("survival-1", ctxAck.backendName());
        assertEquals("minecraft:overworld", ctxAck.dimId());
        assertEquals("external_id", ctxAck.method());

        // Имитация бинарного Error от Go-сервера.
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(errBytes)) {
            out.writeShort(403);
            writeUtf(out, "player is not whitelisted");
        }
        GraffitiProtocol.ErrorPayload err = GraffitiProtocol.decodeError(errBytes.toByteArray());
        assertEquals(403, err.code());
        assertEquals("player is not whitelisted", err.message());
    }

    @Test
    void encodesCreateAndDecodesCreateAckSnapshotAndUpdatePush() throws IOException {
        int red = MapArtPalette.argb(4, MapArtPalette.Tone.HIGH); // 255, 0, 0
        int[] srcPixels = new int[16 * 8];
        srcPixels[0] = red;
        srcPixels[srcPixels.length - 1] = MapArtPalette.argb(1, MapArtPalette.Tone.NORMAL);

        byte[] compressed = GraffitiProtocol.compressArgbToZlibRgba8BinaryAlpha(srcPixels, 16, 8);
        int[] unpacked = GraffitiProtocol.decompressZlibRgba8ToArgb(compressed, 16, 8);
        assertArrayEquals(srcPixels, unpacked);

        byte[] qv = RayTriangleMath.packQuadVerts(
                new Vector3f(1, 0.5f, 0),
                new Vector3f(1, 0, 0),
                new Vector3f(0, 0, 0),
                new Vector3f(0, 0.5f, 0));
        byte[] createFrameRaw = GraffitiProtocol.encodeCreate(77, List.of(
                new GraffitiProtocol.CreateLayer(12, 64, -5, 3, 2, qv, 16, 8, 999L, compressed)));
        GraffitiProtocol.Frame frame = GraffitiProtocol.decodeFrame(createFrameRaw);
        assertEquals(GraffitiProtocol.MSG_CREATE, frame.type());
        assertEquals(77, frame.requestId());

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(frame.payload()))) {
            assertEquals(1, in.readUnsignedShort());
            assertEquals(12, in.readInt());
            assertEquals(64, in.readInt());
            assertEquals(-5, in.readInt());
            assertEquals(3, in.readUnsignedShort());
            assertEquals(2, in.readUnsignedByte());
            assertArrayEquals(qv, in.readNBytes(48));
            assertEquals(1, in.readUnsignedByte());
            assertEquals(16, in.readUnsignedShort());
            assertEquals(8, in.readUnsignedShort());
            assertEquals(999L, in.readLong());
            int len = in.readInt();
            assertEquals(compressed.length, len);
            assertArrayEquals(compressed, in.readNBytes(len));
            assertEquals(0, in.available());
        }

        // Имитация бинарного SnapshotBatch и UpdatePush от Go-сервера.
        UUID authorId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        ByteArrayOutputStream snapBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(snapBytes)) {
            out.writeShort(0);
            out.writeShort(1);
            out.writeInt(1);
            out.writeLong(10L);
            out.writeLong(42L);
            out.writeLong(authorId.getMostSignificantBits());
            out.writeLong(authorId.getLeastSignificantBits());
            writeUtf(out, "Alex");
            out.writeLong(1700000000000L);
            out.writeInt(12);
            out.writeInt(64);
            out.writeInt(-5);
            out.writeShort(3);
            out.writeByte(2);
            out.write(qv);
            out.writeByte(1);
            out.writeShort(16);
            out.writeShort(8);
            out.writeLong(999L);
            out.writeInt(compressed.length);
            out.write(compressed);
        }
        GraffitiProtocol.SnapshotBatch batch = GraffitiProtocol.decodeSnapshot(snapBytes.toByteArray());
        assertEquals(0, batch.batchIndex());
        assertEquals(1, batch.batchTotal());
        assertEquals(1, batch.layers().size());
        GraffitiProtocol.WireLayer wl = batch.layers().get(0);
        assertEquals(10L, wl.drawingId());
        assertEquals("Alex", wl.authorName());
        assertEquals(16, wl.width());
        assertEquals(8, wl.height());
        assertArrayEquals(srcPixels, wl.pixelsArgb());

        ByteArrayOutputStream ackBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(ackBytes)) {
            out.writeLong(10L);
            out.writeLong(42L);
            out.writeLong(1700000000000L);
        }
        GraffitiProtocol.CreateAck ack = GraffitiProtocol.decodeCreateAck(ackBytes.toByteArray());
        assertEquals(10L, ack.drawingId());
        assertEquals(42L, ack.seq());
    }

    @Test
    void encodesDeleteAndDecodesRoleUpdateAndDeleteNotifications() throws IOException {
        byte[] delFrameRaw = GraffitiProtocol.encodeDelete(55, 987654321L);
        GraffitiProtocol.Frame delFrame = GraffitiProtocol.decodeFrame(delFrameRaw);
        assertEquals(GraffitiProtocol.PROTOCOL_VERSION, delFrame.version());
        assertEquals(GraffitiProtocol.MSG_DELETE, delFrame.type());
        assertEquals(55, delFrame.requestId());
        assertEquals(987654321L, GraffitiProtocol.decodeDeleteAck(delFrame.payload()));
        assertEquals(987654321L, GraffitiProtocol.decodeDeletePush(delFrame.payload()));

        assertTrue(GraffitiProtocol.decodeRoleUpdate(new byte[]{1}));
        assertFalse(GraffitiProtocol.decodeRoleUpdate(new byte[]{0}));
    }

    @Test
    void encodesWhitelistAndMirrorAndDecodesAcks() throws IOException {
        byte[] wlReq = GraffitiProtocol.encodeWhitelist(31, GraffitiProtocol.ADMIN_ACTION_ADD, "Notch");
        GraffitiProtocol.Frame wlFrame = GraffitiProtocol.decodeFrame(wlReq);
        assertEquals(GraffitiProtocol.MSG_WHITELIST, wlFrame.type());
        assertEquals(31, wlFrame.requestId());
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(wlFrame.payload()))) {
            assertEquals(GraffitiProtocol.ADMIN_ACTION_ADD, in.readUnsignedByte());
            int len = in.readUnsignedShort();
            assertEquals("Notch", new String(in.readNBytes(len), StandardCharsets.UTF_8));
            assertEquals(0, in.available());
        }

        UUID u1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID u2 = UUID.fromString("22222222-2222-2222-2222-222222222222");
        ByteArrayOutputStream wlAckBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(wlAckBytes)) {
            out.writeByte(GraffitiProtocol.ADMIN_ACTION_LIST);
            out.writeByte(1);
            out.writeLong(u1.getMostSignificantBits());
            out.writeLong(u1.getLeastSignificantBits());
            writeUtf(out, "Alex");
            out.writeInt(2);
            out.writeShort(2);
            out.writeLong(u1.getMostSignificantBits());
            out.writeLong(u1.getLeastSignificantBits());
            writeUtf(out, "Alex");
            out.writeLong(u2.getMostSignificantBits());
            out.writeLong(u2.getLeastSignificantBits());
            writeUtf(out, "Steve");
        }
        GraffitiProtocol.WhitelistAck wlAck = GraffitiProtocol.decodeWhitelistAck(wlAckBytes.toByteArray());
        assertEquals(GraffitiProtocol.ADMIN_ACTION_LIST, wlAck.action());
        assertTrue(wlAck.changed());
        assertEquals(u1, wlAck.targetUuid());
        assertEquals("Alex", wlAck.targetName());
        assertEquals(2L, wlAck.kickedClients());
        assertEquals(2, wlAck.entries().size());
        assertEquals("Steve", wlAck.entries().get(1).name());

        byte[] mrReq = GraffitiProtocol.encodeMirror(
                32,
                GraffitiProtocol.ADMIN_ACTION_REMOVE,
                false,
                "pepeland",
                List.of("play.pepeland.net", "mc.pepeland.net:25565"));
        GraffitiProtocol.Frame mrFrame = GraffitiProtocol.decodeFrame(mrReq);
        assertEquals(GraffitiProtocol.MSG_MIRROR, mrFrame.type());
        assertEquals(32, mrFrame.requestId());
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(mrFrame.payload()))) {
            assertEquals(GraffitiProtocol.ADMIN_ACTION_REMOVE, in.readUnsignedByte());
            assertEquals(0, in.readUnsignedByte());
            int srvLen = in.readUnsignedShort();
            assertEquals("pepeland", new String(in.readNBytes(srvLen), StandardCharsets.UTF_8));
            assertEquals(2, in.readUnsignedShort());
            int a1Len = in.readUnsignedShort();
            assertEquals("play.pepeland.net", new String(in.readNBytes(a1Len), StandardCharsets.UTF_8));
            int a2Len = in.readUnsignedShort();
            assertEquals("mc.pepeland.net:25565", new String(in.readNBytes(a2Len), StandardCharsets.UTF_8));
            assertEquals(0, in.available());
        }

        ByteArrayOutputStream mrAckBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(mrAckBytes)) {
            out.writeByte(GraffitiProtocol.ADMIN_ACTION_REMOVE);
            out.writeByte(1);
            out.writeByte(0);
            writeUtf(out, "pepeland");
            out.writeShort(1);
            writeUtf(out, "play.pepeland.net:25565");
            out.writeInt(4);
            out.writeShort(1);
            writeUtf(out, "pepeland");
            out.writeShort(1);
            writeUtf(out, "mc.pepeland.net:25565");
        }
        GraffitiProtocol.MirrorAck mrAck = GraffitiProtocol.decodeMirrorAck(mrAckBytes.toByteArray());
        assertEquals(GraffitiProtocol.ADMIN_ACTION_REMOVE, mrAck.action());
        assertTrue(mrAck.changed());
        assertFalse(mrAck.removeAll());
        assertEquals("pepeland", mrAck.targetServer());
        assertEquals(List.of("play.pepeland.net:25565"), mrAck.addresses());
        assertEquals(4L, mrAck.affectedClients());
        assertEquals(1, mrAck.servers().size());
        assertEquals("mc.pepeland.net:25565", mrAck.servers().get(0).addresses().get(0));
    }

    @Test
    void rejectsTruncatedAndWrongVersionFrames() throws Exception {
        assertThrows(IOException.class, () -> GraffitiProtocol.decodeFrame(new byte[]{0, 5, 1}));
        assertThrows(IOException.class, () -> GraffitiProtocol.decodeFrame(new byte[]{0, (byte) (GraffitiProtocol.PROTOCOL_MIN_VERSION - 1), 1, 0, 0, 0, 0, 1}));
        assertThrows(IOException.class, () -> GraffitiProtocol.decodeFrame(new byte[]{0, (byte) (GraffitiProtocol.PROTOCOL_MAX_VERSION + 1), 1, 0, 0, 0, 0, 1}));

        GraffitiProtocol.Frame v5 = GraffitiProtocol.decodeFrame(
                new byte[]{0, (byte) GraffitiProtocol.PROTOCOL_MIN_VERSION, 1, 0, 0, 0, 0, 9});
        assertEquals(GraffitiProtocol.PROTOCOL_MIN_VERSION, v5.version());
    }

    private static void writeUtf(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeShort(b.length);
        out.write(b);
    }

    @Test
    void editFrameCarriesDrawingIdThenCreateLayersAndAckDecodes() throws Exception {
        GraffitiProtocol.CreateLayer layer = new GraffitiProtocol.CreateLayer(
                1, 64, -3, 2, 2, new byte[48], 16, 16, 99L, new byte[]{1, 2, 3});
        byte[] frame = GraffitiProtocol.encodeEdit(9, 42L, List.of(layer));
        GraffitiProtocol.Frame decoded = GraffitiProtocol.decodeFrame(frame);
        assertEquals(GraffitiProtocol.MSG_EDIT, decoded.type());
        assertEquals(9, decoded.requestId());
        java.nio.ByteBuffer body = java.nio.ByteBuffer.wrap(decoded.payload());
        assertEquals(42L, body.getLong());
        assertEquals(1, Short.toUnsignedInt(body.getShort()));

        java.nio.ByteBuffer ack = java.nio.ByteBuffer.allocate(16).putLong(42L).putLong(7L);
        GraffitiProtocol.EditAck editAck = GraffitiProtocol.decodeEditAck(ack.array());
        assertEquals(42L, editAck.drawingId());
        assertEquals(7L, editAck.seq());
    }

    @Test
    void restoreRequestAndListAckRoundTrip() throws Exception {
        GraffitiProtocol.Frame req = GraffitiProtocol.decodeFrame(
                GraffitiProtocol.encodeRestore(5, GraffitiProtocol.RESTORE_ACTION_BY_ID, 77L));
        assertEquals(GraffitiProtocol.MSG_RESTORE, req.type());
        java.nio.ByteBuffer body = java.nio.ByteBuffer.wrap(req.payload());
        assertEquals(GraffitiProtocol.RESTORE_ACTION_BY_ID, body.get());
        assertEquals(77L, body.getLong());

        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(raw);
        out.writeByte(GraffitiProtocol.RESTORE_ACTION_LIST);
        out.writeShort(1);
        out.writeLong(77L);
        out.writeLong(3L);
        for (String str : new String[]{"Alex", "Admin"}) {
            byte[] b = str.getBytes(StandardCharsets.UTF_8);
            out.writeShort(b.length);
            out.write(b);
        }
        out.writeLong(1000L);
        out.writeShort(4);
        for (int v : new int[]{10, 64, -5, 3, 2, 1}) {
            out.writeInt(v);
        }
        GraffitiProtocol.RestoreAck ack = GraffitiProtocol.decodeRestoreAck(raw.toByteArray());
        assertEquals(1, ack.entries().size());
        GraffitiProtocol.DeletedEntry e = ack.entries().get(0);
        assertEquals("Admin", e.deletedByName());
        assertEquals(-5, e.centerZ());
        assertEquals(3, e.sizeX());
    }

    @Test
    void protocolMinMaxNegotiationRoundTrip() throws Exception {
        byte[] init = GraffitiProtocol.encodeE2EInit(7, new byte[32], new byte[16], "K7M4P2");
        GraffitiProtocol.Frame initFrame = GraffitiProtocol.decodeFrame(init);
        assertEquals(GraffitiProtocol.PROTOCOL_MAX_VERSION, initFrame.version());
        java.nio.ByteBuffer body = java.nio.ByteBuffer.wrap(initFrame.payload());
        body.position(32 + 16);
        int codeLen = Short.toUnsignedInt(body.getShort());
        body.position(body.position() + codeLen);
        assertEquals(GraffitiProtocol.PROTOCOL_MIN_VERSION, Short.toUnsignedInt(body.getShort()));
        assertEquals(GraffitiProtocol.PROTOCOL_MAX_VERSION, Short.toUnsignedInt(body.getShort()));

        byte[] stamped = GraffitiProtocol.withFrameVersion(5, GraffitiProtocol.encodeHelloWithRange(1, "0.4.1", 5, 5, 5));
        GraffitiProtocol.Frame f5 = GraffitiProtocol.decodeFrame(stamped);
        assertEquals(5, f5.version());
    }
}
