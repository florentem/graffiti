package dev.graffiti.world;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ExternalWorldIdCodecTest {
    @Test
    void parsesXaeroLevelMapPropertiesMinimapAndWorldMap() {
        byte[] payload = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
                .put((byte) 0x00)
                .putInt(-1048576)
                .array();

        Optional<ExternalWorldIdCodec.ParsedExternalId> minimap =
                ExternalWorldIdCodec.parse(ExternalWorldIdCodec.CHANNEL_XAERO_MINIMAP, payload);
        assertTrue(minimap.isPresent());
        assertEquals(ExternalWorldIdCodec.Source.XAERO_MINIMAP, minimap.get().source());
        assertEquals("xaero:-1048576", minimap.get().canonicalId());

        Optional<ExternalWorldIdCodec.ParsedExternalId> worldmap =
                ExternalWorldIdCodec.parse(ExternalWorldIdCodec.CHANNEL_XAERO_WORLDMAP, payload);
        assertTrue(worldmap.isPresent());
        assertEquals(ExternalWorldIdCodec.Source.XAERO_WORLDMAP, worldmap.get().source());
        assertEquals("xaero:-1048576", worldmap.get().canonicalId());
    }

    @Test
    void rejectsUnconfirmedXaeroOpcodesAndWrongLengths() {
        assertTrue(ExternalWorldIdCodec.parseXaeroLevelMapProperties(new byte[]{0x01, 0, 0, 0, 1}).isEmpty());
        assertTrue(ExternalWorldIdCodec.parseXaeroLevelMapProperties(new byte[]{0x00, 0, 0, 1}).isEmpty());
        assertTrue(ExternalWorldIdCodec.parseXaeroLevelMapProperties(new byte[]{0x00, 0, 0, 0, 1, 2}).isEmpty());
    }

    @Test
    void parsesWorldInfoFormatsAndIgnoresClientQuery() {
        byte[] idBytes = "lobby-overworld-42".getBytes(StandardCharsets.UTF_8);

        // Современный ответ: [0x00, 0x2A, len, UTF-8...]
        byte[] modern = new byte[3 + idBytes.length];
        modern[0] = 0x00;
        modern[1] = 0x2A;
        modern[2] = (byte) idBytes.length;
        System.arraycopy(idBytes, 0, modern, 3, idBytes.length);
        assertEquals(Optional.of("worldinfo:lobby-overworld-42"),
                ExternalWorldIdCodec.parseWorldInfoWorldId(modern));

        // Legacy Fabric без 0x00: [0x2A, len, UTF-8...]
        byte[] legacyFabric = new byte[2 + idBytes.length];
        legacyFabric[0] = 0x2A;
        legacyFabric[1] = (byte) idBytes.length;
        System.arraycopy(idBytes, 0, legacyFabric, 2, idBytes.length);
        assertEquals(Optional.of("worldinfo:lobby-overworld-42"),
                ExternalWorldIdCodec.parseWorldInfoWorldId(legacyFabric));

        // Legacy Forge <=1.16.3: [0x00, len, UTF-8...]
        byte[] legacyForge = new byte[2 + idBytes.length];
        legacyForge[0] = 0x00;
        legacyForge[1] = (byte) idBytes.length;
        System.arraycopy(idBytes, 0, legacyForge, 2, idBytes.length);
        assertEquals(Optional.of("worldinfo:lobby-overworld-42"),
                ExternalWorldIdCodec.parseWorldInfoWorldId(legacyForge));

        // Клиентский пакет-запрос [0x00, 0x2A, 0x00] не должен восприниматься как ответ.
        assertTrue(ExternalWorldIdCodec.parseWorldInfoWorldId(ExternalWorldIdCodec.WORLDINFO_QUERY_PACKET).isEmpty());
        assertTrue(ExternalWorldIdCodec.parse("unknown:channel", modern).isEmpty());
    }

    @Test
    void enforcesCanonical256ByteCapAndRejectsControlChars() {
        byte[] okId = "a".repeat(246).getBytes(StandardCharsets.UTF_8);
        byte[] okPkt = new byte[3 + okId.length];
        okPkt[0] = 0x00;
        okPkt[1] = 0x2A;
        okPkt[2] = (byte) okId.length;
        System.arraycopy(okId, 0, okPkt, 3, okId.length);
        assertTrue(ExternalWorldIdCodec.parseWorldInfoWorldId(okPkt).isPresent());

        byte[] tooLongId = "a".repeat(247).getBytes(StandardCharsets.UTF_8);
        byte[] longPkt = new byte[3 + tooLongId.length];
        longPkt[0] = 0x00;
        longPkt[1] = 0x2A;
        longPkt[2] = (byte) tooLongId.length;
        System.arraycopy(tooLongId, 0, longPkt, 3, tooLongId.length);
        assertTrue(ExternalWorldIdCodec.parseWorldInfoWorldId(longPkt).isEmpty());

        byte[] ctrlId = "world\nline".getBytes(StandardCharsets.UTF_8);
        byte[] ctrlPkt = new byte[3 + ctrlId.length];
        ctrlPkt[0] = 0x00;
        ctrlPkt[1] = 0x2A;
        ctrlPkt[2] = (byte) ctrlId.length;
        System.arraycopy(ctrlId, 0, ctrlPkt, 3, ctrlId.length);
        assertTrue(ExternalWorldIdCodec.parseWorldInfoWorldId(ctrlPkt).isEmpty());
    }
}
