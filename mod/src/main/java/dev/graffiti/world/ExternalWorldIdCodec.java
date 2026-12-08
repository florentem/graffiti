package dev.graffiti.world;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Разбор подтверждённых каналов идентификации мира от серверных плагинов:
 * - xaerominimap:main / xaeroworldmap:main (пакет LevelMapProperties: 0x00 + int32 BE)
 * - worldinfo:world_id (ответ PrefixedId формата VoxelMap / JourneyMap)
 *
 * Прочие opcodes Xaero не разбираются, т.к. их спецификация не подтверждена документацией/исходниками.
 */
public final class ExternalWorldIdCodec {
    public static final String CHANNEL_XAERO_MINIMAP = "xaerominimap:main";
    public static final String CHANNEL_XAERO_WORLDMAP = "xaeroworldmap:main";
    public static final String CHANNEL_WORLDINFO_ID = "worldinfo:world_id";

    /** Запрос world_id по протоколу worldinfo:world_id (0x00, 0x2A, 0x00). */
    public static final byte[] WORLDINFO_QUERY_PACKET = new byte[]{0x00, 0x2A, 0x00};

    private static final byte XAERO_OPCODE_LEVEL_MAP_PROPERTIES = 0x00;
    private static final int WORLDINFO_PACKET_ID = 0x2A;
    private static final int MAX_WORLDINFO_LEN = 246; // "worldinfo:" (10) + 246 <= 256 UTF-8 protocol cap
    private static final int MAX_CANONICAL_WORLDINFO_BYTES = 256;

    private ExternalWorldIdCodec() {
    }

    /**
     * Источник подтверждённого внешнего идентификатора мира.
     */
    public enum Source {
        XAERO_MINIMAP,
        XAERO_WORLDMAP,
        WORLDINFO_WORLD_ID
    }

    public record ParsedExternalId(Source source, String canonicalId) {
    }

    /**
     * Проверяет, является ли канал одним из поддерживаемых каналов world_id.
     */
    public static boolean isSupportedChannel(String channelId) {
        return CHANNEL_XAERO_MINIMAP.equals(channelId)
                || CHANNEL_XAERO_WORLDMAP.equals(channelId)
                || CHANNEL_WORLDINFO_ID.equals(channelId);
    }

    /**
     * Пытается извлечь внешний идентификатор мира из сырых байтов custom payload.
     */
    public static Optional<ParsedExternalId> parse(String channelId, byte[] payload) {
        if (channelId == null || payload == null || payload.length == 0) {
            return Optional.empty();
        }
        return switch (channelId) {
            case CHANNEL_XAERO_MINIMAP -> parseXaeroLevelMapProperties(payload)
                    .map(id -> new ParsedExternalId(Source.XAERO_MINIMAP, id));
            case CHANNEL_XAERO_WORLDMAP -> parseXaeroLevelMapProperties(payload)
                    .map(id -> new ParsedExternalId(Source.XAERO_WORLDMAP, id));
            case CHANNEL_WORLDINFO_ID -> parseWorldInfoWorldId(payload)
                    .map(id -> new ParsedExternalId(Source.WORLDINFO_WORLD_ID, id));
            default -> Optional.empty();
        };
    }

    /**
     * Подтверждённый формат LevelMapProperties (MapModCompanion, Map-Chameleon, XaeroMultiWorld):
     * ровно 5 байт: 0x00 (opcode) + signed int32 big-endian (worldId).
     */
    public static Optional<String> parseXaeroLevelMapProperties(byte[] payload) {
        if (payload == null || payload.length != 5 || payload[0] != XAERO_OPCODE_LEVEL_MAP_PROPERTIES) {
            return Optional.empty();
        }
        int id = ByteBuffer.wrap(payload, 1, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        return Optional.of("xaero:" + id);
    }

    /**
     * Подтверждённые варианты ответа worldinfo:world_id (JourneyMap-Bukkit / VoxelMap / WorldHost):
     * 1) [0x00, 0x2A, u8 len, UTF-8...] — современный ответ серверов (Paper/Spigot/JourneyMap-Bukkit);
     * 2) [0x2A, u8 len, UTF-8...] — вариант без ведущего 0x00 (legacy Fabric без indexed discriminator);
     * 3) [0x00, u8 len, UTF-8...] — legacy Forge <= 1.16.3.
     */
    public static Optional<String> parseWorldInfoWorldId(byte[] payload) {
        if (payload == null || payload.length < 3) {
            return Optional.empty();
        }
        // Вариант 1: [0x00, 0x2A, len, bytes...]
        if (payload[0] == 0x00 && Byte.toUnsignedInt(payload[1]) == WORLDINFO_PACKET_ID && payload.length >= 4) {
            Optional<String> parsed = tryReadPrefixedUtf8(payload, 2);
            if (parsed.isPresent()) {
                return parsed.map(s -> "worldinfo:" + s);
            }
        }
        // Вариант 2: [0x2A, len, bytes...]
        if (Byte.toUnsignedInt(payload[0]) == WORLDINFO_PACKET_ID) {
            Optional<String> parsed = tryReadPrefixedUtf8(payload, 1);
            if (parsed.isPresent()) {
                return parsed.map(s -> "worldinfo:" + s);
            }
        }
        // Вариант 3: [0x00, len, bytes...] (legacy Forge; убеждаемся, что второй байт — не 0x2A с битым пакетом)
        if (payload[0] == 0x00 && Byte.toUnsignedInt(payload[1]) != WORLDINFO_PACKET_ID) {
            Optional<String> parsed = tryReadPrefixedUtf8(payload, 1);
            if (parsed.isPresent()) {
                return parsed.map(s -> "worldinfo:" + s);
            }
        }
        return Optional.empty();
    }

    private static Optional<String> tryReadPrefixedUtf8(byte[] payload, int lenIndex) {
        int len = Byte.toUnsignedInt(payload[lenIndex]);
        if (len == 0 || len > MAX_WORLDINFO_LEN) {
            return Optional.empty();
        }
        int start = lenIndex + 1;
        if (start + len != payload.length) {
            return Optional.empty();
        }
        String value = new String(payload, start, len, StandardCharsets.UTF_8).trim();
        if (value.isEmpty() || ("worldinfo:" + value).getBytes(StandardCharsets.UTF_8).length > MAX_CANONICAL_WORLDINFO_BYTES) {
            return Optional.empty();
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return Optional.empty();
            }
        }
        return Optional.of(value);
    }
}
