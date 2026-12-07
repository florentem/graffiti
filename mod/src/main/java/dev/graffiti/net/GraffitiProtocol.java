package dev.graffiti.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;

/**
 * Бинарный протокол обмена с сервером Graffiti (v5..v6, big-endian).
 * Формат заголовка: version(u16) | msgType(u8) | flags(u8=0) | requestId(u32).
 */
public final class GraffitiProtocol {
    public static final int PROTOCOL_MIN_VERSION = 5;
    public static final int PROTOCOL_MAX_VERSION = 6;
    public static final int PROTOCOL_VERSION = PROTOCOL_MAX_VERSION;
    public static final int HEADER_SIZE = 8;

    public static final int MSG_HELLO = 1;
    public static final int MSG_AUTH_CHALLENGE = 2;
    public static final int MSG_AUTH = 3;
    public static final int MSG_AUTH_ACK = 4;
    public static final int MSG_WORLD_CONTEXT = 5;
    public static final int MSG_CHUNK_FINGERPRINTS = 6;
    public static final int MSG_CONTEXT_ACK = 7;
    public static final int MSG_SUBSCRIBE = 8;
    public static final int MSG_SNAPSHOT = 9;
    public static final int MSG_CREATE = 10;
    public static final int MSG_CREATE_ACK = 11;
    public static final int MSG_UPDATE_PUSH = 12;
    public static final int MSG_PING = 13;
    public static final int MSG_PONG = 14;
    public static final int MSG_ROLE_UPDATE = 15;
    public static final int MSG_DELETE = 16;
    public static final int MSG_DELETE_ACK = 17;
    public static final int MSG_DELETE_PUSH = 18;
    public static final int MSG_WHITELIST = 19;
    public static final int MSG_WHITELIST_ACK = 20;
    public static final int MSG_MIRROR = 21;
    public static final int MSG_MIRROR_ACK = 22;
    /** Правка своего рисунка (полный новый набор слоёв); версия заголовка не меняется. */
    public static final int MSG_EDIT = 23;
    public static final int MSG_EDIT_ACK = 24;
    /** Журнал удалений и восстановление рисунков. */
    public static final int MSG_RESTORE = 25;
    public static final int MSG_RESTORE_ACK = 26;
    public static final int RESTORE_ACTION_LIST = 0;
    public static final int RESTORE_ACTION_BY_ID = 1;
    public static final int RESTORE_ACTION_LAST = 2;
    /** Сквозное шифрование Клиент <-> Узел (X25519 + Ed25519 + AES-256-GCM). */
    public static final int MSG_E2E_INIT = 27;
    public static final int MSG_E2E_RESPONSE = 28;
    public static final int MSG_ENCRYPTED = 29;
    public static final int MSG_ERROR = 255;

    public static final int ERR_BAD_PROTOCOL = 1;
    public static final int ERR_UNAUTHORIZED = 2;
    public static final int ERR_NOT_WHITELISTED = 3;
    public static final int ERR_UNKNOWN_SERVER = 4;
    public static final int ERR_NO_WORLD_CONTEXT = 5;
    public static final int ERR_RATE_LIMITED = 6;
    public static final int ERR_LIMIT_EXCEEDED = 7;
    public static final int ERR_INVALID_PAYLOAD = 8;
    public static final int ERR_INTERNAL = 9;
    public static final int ERR_FORBIDDEN = 10;
    public static final int ERR_NOT_FOUND = 11;
    public static final int ERR_UNKNOWN_ROOM_CODE = 12;
    public static final int ERR_HOST_OFFLINE = 13;
    public static final int ERR_NODE_BUSY = 14;

    public static final int ADMIN_ACTION_ADD = 0;
    public static final int ADMIN_ACTION_REMOVE = 1;
    public static final int ADMIN_ACTION_LIST = 2;

    public static final int AUTH_MODE_MOJANG = 0;
    public static final int AUTH_MODE_TOKEN = 1;
    public static final int TEXEL_FORMAT_RGBA8_BINARY_ALPHA = 1;

    private GraffitiProtocol() {
    }

    public record Frame(int version, int type, int flags, int requestId, byte[] payload) {
    }

    public record ChunkFingerprint(int chunkX, int chunkZ, long hash) {
    }

    public record AuthChallenge(
            String serverId,
            long expiresAtUnixMs,
            String nodeName,
            int serverMinVersion,
            int serverMaxVersion) {
        public AuthChallenge(String serverId, long expiresAtUnixMs, String nodeName) {
            this(serverId, expiresAtUnixMs, nodeName, 5, 5);
        }
    }

    public record E2EResponse(
            byte[] nodePubKey,
            byte[] serverEcdhPub,
            byte[] serverRandom,
            byte[] signature,
            int selectedVersion,
            int serverMinVersion,
            int serverMaxVersion) {
        public E2EResponse(byte[] nodePubKey, byte[] serverEcdhPub, byte[] serverRandom, byte[] signature) {
            this(nodePubKey, serverEcdhPub, serverRandom, signature, 5, 5, 5);
        }
    }

    public record EncryptedPayload(long seq, byte[] ciphertext) {
    }

    public record AuthAck(
            UUID uuid,
            String username,
            String sessionToken,
            long expiresAtUnixMs,
            long maxValidUntilUnixMs,
            boolean isAdmin) {
    }

    public record ContextAck(long serverId, String serverName, long backendId, String backendName, String dimId, String method) {
    }

    public record Pong(long clientTimeMs, long serverTimeMs, long sessionExpiresAtUnixMs) {
    }

    public record ErrorPayload(int code, String message) {
    }

    public record CreateLayer(
            int blockX,
            int blockY,
            int blockZ,
            int surfaceId,
            int face,
            byte[] quadVerts48,
            int width,
            int height,
            long blockHash,
            byte[] compressedTexels) {
        public CreateLayer {
            if (quadVerts48 == null || quadVerts48.length != 48) {
                throw new IllegalArgumentException("quadVerts48 must be 48 bytes long");
            }
            quadVerts48 = Arrays.copyOf(quadVerts48, 48);
            compressedTexels = Arrays.copyOf(compressedTexels, compressedTexels.length);
        }
    }

    public record EditAck(long drawingId, long seq) {
    }

    /** Запись журнала удалений: центр и размер рисунка в блоках. */
    public record DeletedEntry(
            long drawingId, long seq, String authorName, String deletedByName, long deletedAtMs, int layers,
            int centerX, int centerY, int centerZ, int sizeX, int sizeY, int sizeZ) {
    }

    /** Ответ на MsgRestore: список (action = LIST) или восстановленный рисунок. */
    public record RestoreAck(int action, List<DeletedEntry> entries, long drawingId, long seq, int layers) {
    }

    public static byte[] encodeRestore(int requestId, int action, long drawingId) {
        return frame(MSG_RESTORE, requestId, out -> {
            out.writeByte(action);
            out.writeLong(drawingId);
        });
    }

    public static RestoreAck decodeRestoreAck(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            int action = in.readUnsignedByte();
            if (action == RESTORE_ACTION_LIST) {
                int count = in.readUnsignedShort();
                List<DeletedEntry> entries = new java.util.ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    entries.add(new DeletedEntry(
                            in.readLong(), in.readLong(), readString(in), readString(in), in.readLong(),
                            in.readUnsignedShort(), in.readInt(), in.readInt(), in.readInt(),
                            in.readInt(), in.readInt(), in.readInt()));
                }
                ensureExhausted(in);
                return new RestoreAck(action, List.copyOf(entries), 0L, 0L, 0);
            }
            long drawingId = in.readLong();
            long seq = in.readLong();
            int layers = in.readUnsignedShort();
            ensureExhausted(in);
            return new RestoreAck(action, List.of(), drawingId, seq, layers);
        }
    }

    public record CreateAck(long drawingId, long seq, long createdAtMs) {
    }

    public record WireLayer(
            long drawingId,
            long seq,
            UUID authorUuid,
            String authorName,
            long createdAtMs,
            int blockX,
            int blockY,
            int blockZ,
            int surfaceId,
            int face,
            byte[] quadVerts48,
            int texelFormat,
            int width,
            int height,
            long blockHash,
            int[] pixelsArgb) {
    }

    public record SnapshotBatch(int batchIndex, int batchTotal, List<WireLayer> layers) {
    }

    public record WhitelistEntry(UUID uuid, String name) {
    }

    public record WhitelistAck(
            int action,
            boolean changed,
            UUID targetUuid,
            String targetName,
            long kickedClients,
            List<WhitelistEntry> entries) {
    }

    public record MirrorServer(String name, List<String> addresses) {
    }

    public record MirrorAck(
            int action,
            boolean changed,
            boolean removeAll,
            String targetServer,
            List<String> addresses,
            long affectedClients,
            List<MirrorServer> servers) {
    }

    public static byte[] encodeE2EInit(int requestId, byte[] clientEcdhPub32, byte[] clientRandom16, String roomCode) {
        return encodeE2EInit(
                requestId,
                clientEcdhPub32,
                clientRandom16,
                roomCode,
                PROTOCOL_MIN_VERSION,
                PROTOCOL_MAX_VERSION);
    }

    public static byte[] encodeE2EInit(
            int requestId,
            byte[] clientEcdhPub32,
            byte[] clientRandom16,
            String roomCode,
            int minVersion,
            int maxVersion) {
        return frameWithVersion(maxVersion, MSG_E2E_INIT, requestId, out -> {
            out.write(clientEcdhPub32);
            out.write(clientRandom16);
            writeString(out, roomCode == null ? "" : roomCode);
            if (maxVersion >= 6) {
                out.writeShort(minVersion);
                out.writeShort(maxVersion);
            }
        });
    }

    public static E2EResponse decodeE2EResponse(byte[] payload) throws IOException {
        return decodeE2EResponse(PROTOCOL_VERSION, payload);
    }

    public static E2EResponse decodeE2EResponse(int outerVersion, byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            byte[] nodePub = in.readNBytes(GraffitiE2E.KEY_SIZE);
            byte[] srvEcdh = in.readNBytes(GraffitiE2E.KEY_SIZE);
            byte[] srvRnd = in.readNBytes(GraffitiE2E.RANDOM_SIZE);
            byte[] sig = in.readNBytes(GraffitiE2E.SIGNATURE_SIZE);
            if (nodePub.length != GraffitiE2E.KEY_SIZE
                    || srvEcdh.length != GraffitiE2E.KEY_SIZE
                    || srvRnd.length != GraffitiE2E.RANDOM_SIZE
                    || sig.length != GraffitiE2E.SIGNATURE_SIZE) {
                throw new EOFException("Truncated E2EResponse payload");
            }
            int selected = outerVersion;
            int srvMin = 5;
            int srvMax = 5;
            if (outerVersion >= 6) {
                selected = in.readUnsignedShort();
                srvMin = in.readUnsignedShort();
                srvMax = in.readUnsignedShort();
                if (selected != outerVersion
                        || selected < PROTOCOL_MIN_VERSION
                        || selected > PROTOCOL_MAX_VERSION
                        || srvMin > selected
                        || srvMax < selected) {
                    throw new IOException("Invalid negotiated protocol range in E2EResponse: selected="
                            + selected + " range=[" + srvMin + ".." + srvMax + "]");
                }
            }
            ensureExhausted(in);
            return new E2EResponse(nodePub, srvEcdh, srvRnd, sig, selected, srvMin, srvMax);
        }
    }

    public static byte[] encodeEncrypted(int requestId, long seq, byte[] ciphertext) {
        return encodeEncryptedWithVersion(PROTOCOL_VERSION, requestId, seq, ciphertext);
    }

    public static byte[] encodeEncryptedWithVersion(int version, int requestId, long seq, byte[] ciphertext) {
        return frameWithVersion(version, MSG_ENCRYPTED, requestId, out -> {
            out.writeLong(seq);
            out.write(ciphertext);
        });
    }

    public static byte[] withFrameVersion(int version, byte[] raw) {
        if (raw == null || raw.length < HEADER_SIZE) {
            return raw;
        }
        int cur = ((raw[0] & 0xFF) << 8) | (raw[1] & 0xFF);
        if (cur == version) {
            return raw;
        }
        byte[] cp = Arrays.copyOf(raw, raw.length);
        cp[0] = (byte) ((version >>> 8) & 0xFF);
        cp[1] = (byte) (version & 0xFF);
        return cp;
    }

    public static EncryptedPayload decodeEncrypted(byte[] payload) throws IOException {
        if (payload.length < 8) {
            throw new EOFException("Truncated MsgEncrypted payload");
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        long seq = buf.getLong();
        byte[] ct = new byte[buf.remaining()];
        buf.get(ct);
        return new EncryptedPayload(seq, ct);
    }

    public static byte[] encodeHello(int requestId, String clientModVersion) {
        return encodeHelloWithRange(requestId, clientModVersion, PROTOCOL_VERSION, PROTOCOL_MIN_VERSION, PROTOCOL_MAX_VERSION);
    }

    public static byte[] encodeHelloWithRange(
            int requestId,
            String clientModVersion,
            int negotiatedVersion,
            int minVersion,
            int maxVersion) {
        return frameWithVersion(negotiatedVersion, MSG_HELLO, requestId, out -> {
            writeString(out, clientModVersion);
            if (negotiatedVersion >= 6) {
                out.writeShort(minVersion);
                out.writeShort(maxVersion);
            }
        });
    }

    public static byte[] encodeAuthMojang(int requestId, String username) {
        return frame(MSG_AUTH, requestId, out -> {
            out.writeByte(AUTH_MODE_MOJANG);
            writeString(out, username);
        });
    }

    public static byte[] encodeAuthToken(int requestId, UUID uuid, String token) {
        return frame(MSG_AUTH, requestId, out -> {
            out.writeByte(AUTH_MODE_TOKEN);
            writeUuid(out, uuid);
            writeString(out, token);
        });
    }

    public static byte[] encodeWorldContext(
            int requestId,
            String rawAddress,
            String dimId,
            String dimTypeId,
            long biomeZoomSeed,
            String externalWorldId,
            boolean viaLogin,
            List<ChunkFingerprint> fingerprints) {
        if (fingerprints.size() > 65535) {
            throw new IllegalArgumentException("Too many fingerprints in one packet: " + fingerprints.size());
        }
        return frame(MSG_WORLD_CONTEXT, requestId, out -> {
            writeString(out, rawAddress);
            writeString(out, dimId);
            writeString(out, dimTypeId);
            out.writeLong(biomeZoomSeed);
            writeString(out, externalWorldId == null ? "" : externalWorldId);
            out.writeByte(viaLogin ? 1 : 0);
            out.writeShort(fingerprints.size());
            for (ChunkFingerprint fp : fingerprints) {
                out.writeInt(fp.chunkX());
                out.writeInt(fp.chunkZ());
                out.writeLong(fp.hash());
            }
        });
    }

    public static byte[] encodeChunkFingerprints(int requestId, String dimId, List<ChunkFingerprint> fingerprints) {
        if (fingerprints.size() > 65535) {
            throw new IllegalArgumentException("Too many fingerprints in one packet: " + fingerprints.size());
        }
        return frame(MSG_CHUNK_FINGERPRINTS, requestId, out -> {
            writeString(out, dimId);
            out.writeShort(fingerprints.size());
            for (ChunkFingerprint fp : fingerprints) {
                out.writeInt(fp.chunkX());
                out.writeInt(fp.chunkZ());
                out.writeLong(fp.hash());
            }
        });
    }

    public static byte[] encodeSubscribe(int requestId, int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ) {
        return frame(MSG_SUBSCRIBE, requestId, out -> {
            out.writeInt(minChunkX);
            out.writeInt(maxChunkX);
            out.writeInt(minChunkZ);
            out.writeInt(maxChunkZ);
        });
    }

    public static byte[] encodePing(int requestId, long clientTimeMs) {
        return frame(MSG_PING, requestId, out -> out.writeLong(clientTimeMs));
    }

    public static byte[] encodeDelete(int requestId, long drawingId) {
        return frame(MSG_DELETE, requestId, out -> out.writeLong(drawingId));
    }

    public static byte[] encodeWhitelist(int requestId, int action, String targetName) {
        validateAdminAction(action);
        return frame(MSG_WHITELIST, requestId, out -> {
            out.writeByte(action);
            writeString(out, targetName == null ? "" : targetName);
        });
    }

    public static byte[] encodeMirror(
            int requestId,
            int action,
            boolean removeAll,
            String serverName,
            List<String> addresses) {
        validateAdminAction(action);
        List<String> safeAddrs = addresses == null ? List.of() : addresses;
        return frame(MSG_MIRROR, requestId, out -> {
            out.writeByte(action);
            out.writeByte(removeAll ? 1 : 0);
            writeString(out, serverName == null ? "" : serverName);
            writeStringList(out, safeAddrs);
        });
    }

    public static byte[] encodeCreate(int requestId, List<CreateLayer> layers) {
        if (layers == null || layers.isEmpty() || layers.size() > 65535) {
            throw new IllegalArgumentException("Invalid layer count in Create: " + (layers == null ? 0 : layers.size()));
        }
        return frame(MSG_CREATE, requestId, out -> writeCreateLayers(out, layers));
    }

    /** MsgEdit: id рисунка + слои в формате Create. */
    public static byte[] encodeEdit(int requestId, long drawingId, List<CreateLayer> layers) {
        if (layers == null || layers.isEmpty() || layers.size() > 65535) {
            throw new IllegalArgumentException("Invalid layer count in Edit: " + (layers == null ? 0 : layers.size()));
        }
        return frame(MSG_EDIT, requestId, out -> {
            out.writeLong(drawingId);
            writeCreateLayers(out, layers);
        });
    }

    public static EditAck decodeEditAck(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            long drawingId = in.readLong();
            long seq = in.readLong();
            ensureExhausted(in);
            return new EditAck(drawingId, seq);
        }
    }

    private static void writeCreateLayers(DataOutputStream out, List<CreateLayer> layers) throws IOException {
        out.writeShort(layers.size());
        for (CreateLayer l : layers) {
            out.writeInt(l.blockX());
            out.writeInt(l.blockY());
            out.writeInt(l.blockZ());
            out.writeShort(l.surfaceId());
            out.writeByte(l.face());
            out.write(l.quadVerts48());
            out.writeByte(TEXEL_FORMAT_RGBA8_BINARY_ALPHA);
            out.writeShort(l.width());
            out.writeShort(l.height());
            out.writeLong(l.blockHash());
            out.writeInt(l.compressedTexels().length);
            out.write(l.compressedTexels());
        }
    }

    public static byte[] compressArgbToZlibRgba8BinaryAlpha(int[] pixelsArgb, int width, int height) {
        if (pixelsArgb.length != width * height) {
            throw new IllegalArgumentException("Buffer size does not match width*height");
        }
        byte[] raw = new byte[width * height * 4];
        for (int i = 0; i < pixelsArgb.length; i++) {
            int p = pixelsArgb[i];
            int off = i * 4;
            if ((p >>> 24) >= 128) {
                raw[off] = (byte) ((p >> 16) & 0xFF);
                raw[off + 1] = (byte) ((p >> 8) & 0xFF);
                raw[off + 2] = (byte) (p & 0xFF);
                raw[off + 3] = (byte) 255;
            } else {
                raw[off] = 0;
                raw[off + 1] = 0;
                raw[off + 2] = 0;
                raw[off + 3] = 0;
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(baos, deflater)) {
            dos.write(raw);
            dos.finish();
        } catch (IOException e) {
            throw new IllegalStateException("Zlib texel compression failed", e);
        } finally {
            deflater.end();
        }
        return baos.toByteArray();
    }

    public static int[] decompressZlibRgba8ToArgb(byte[] compressed, int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > MAX_WIRE_LAYER_RESOLUTION || height > MAX_WIRE_LAYER_RESOLUTION) {
            throw new IOException("Invalid layer size: " + width + "x" + height);
        }
        int expectedBytes = width * height * 4;
        byte[] raw = new byte[expectedBytes];
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            int offset = 0;
            while (!inflater.finished()) {
                if (offset == expectedBytes) {
                    byte[] probe = new byte[1];
                    int extra = inflater.inflate(probe);
                    if (extra > 0) {
                        throw new IOException("Decompressed RGBA8 exceeds expected size " + expectedBytes);
                    }
                    if (!inflater.finished()) {
                        if (inflater.needsInput()) {
                            throw new IOException("Incomplete zlib stream");
                        }
                    }
                    break;
                }
                int n = inflater.inflate(raw, offset, expectedBytes - offset);
                if (n == 0) {
                    if (inflater.needsInput()) {
                        throw new IOException("Truncated zlib stream: read " + offset + " of " + expectedBytes);
                    }
                    break;
                }
                offset += n;
            }
            if (offset != expectedBytes) {
                throw new IOException("Expected " + expectedBytes + " RGBA8 bytes, got " + offset);
            }
        } catch (DataFormatException e) {
            throw new IOException("Corrupted layer zlib data: " + e.getMessage(), e);
        } finally {
            inflater.end();
        }

        int[] pixels = new int[width * height];
        for (int i = 0; i < pixels.length; i++) {
            int off = i * 4;
            int a = Byte.toUnsignedInt(raw[off + 3]);
            if (a >= 128) {
                int r = Byte.toUnsignedInt(raw[off]);
                int g = Byte.toUnsignedInt(raw[off + 1]);
                int b = Byte.toUnsignedInt(raw[off + 2]);
                pixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            } else {
                pixels[i] = 0;
            }
        }
        return pixels;
    }

    public static Frame decodeFrame(byte[] raw) throws IOException {
        if (raw.length < HEADER_SIZE) {
            throw new IOException("Frame shorter than header: " + raw.length);
        }
        ByteBuffer buf = ByteBuffer.wrap(raw);
        int version = Short.toUnsignedInt(buf.getShort());
        if (version < PROTOCOL_MIN_VERSION || version > PROTOCOL_MAX_VERSION) {
            throw new IOException("Unsupported protocol version: " + version);
        }
        int type = Byte.toUnsignedInt(buf.get());
        int flags = Byte.toUnsignedInt(buf.get());
        int requestId = buf.getInt();
        byte[] payload = new byte[raw.length - HEADER_SIZE];
        buf.get(payload);
        return new Frame(version, type, flags, requestId, payload);
    }

    public static AuthChallenge decodeAuthChallenge(byte[] payload) throws IOException {
        return decodeAuthChallenge(PROTOCOL_MIN_VERSION, payload);
    }

    public static AuthChallenge decodeAuthChallenge(int frameVersion, byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            String serverId = readString(in);
            long expiresAt = in.readLong();
            String nodeName = readString(in);
            int srvMin = 5;
            int srvMax = 5;
            if (frameVersion >= 6) {
                srvMin = in.readUnsignedShort();
                srvMax = in.readUnsignedShort();
            }
            ensureExhausted(in);
            return new AuthChallenge(serverId, expiresAt, nodeName, srvMin, srvMax);
        }
    }

    public static AuthAck decodeAuthAck(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            UUID uuid = readUuid(in);
            String username = readString(in);
            String token = readString(in);
            long expiresAt = in.readLong();
            long maxValidUntil = in.readLong();
            boolean isAdmin = in.readUnsignedByte() != 0;
            ensureExhausted(in);
            return new AuthAck(uuid, username, token, expiresAt, maxValidUntil, isAdmin);
        }
    }

    public static boolean decodeRoleUpdate(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            boolean isAdmin = in.readUnsignedByte() != 0;
            ensureExhausted(in);
            return isAdmin;
        }
    }

    public static ContextAck decodeContextAck(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            long serverId = in.readLong();
            String serverName = readString(in);
            long backendId = in.readLong();
            String backendName = readString(in);
            String dimId = readString(in);
            String method = readString(in);
            ensureExhausted(in);
            return new ContextAck(serverId, serverName, backendId, backendName, dimId, method);
        }
    }

    public static Pong decodePong(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            long clientTimeMs = in.readLong();
            long serverTimeMs = in.readLong();
            long sessionExpiresAt = in.readLong();
            ensureExhausted(in);
            return new Pong(clientTimeMs, serverTimeMs, sessionExpiresAt);
        }
    }

    public static ErrorPayload decodeError(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            int code = in.readUnsignedShort();
            String message = readString(in);
            ensureExhausted(in);
            return new ErrorPayload(code, message);
        }
    }

    public static CreateAck decodeCreateAck(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            long drawingId = in.readLong();
            long seq = in.readLong();
            long createdAt = in.readLong();
            ensureExhausted(in);
            return new CreateAck(drawingId, seq, createdAt);
        }
    }

    public static final int MAX_WIRE_LAYER_RESOLUTION = 64;
    public static final long MAX_BATCH_TOTAL_PIXELS = 4_194_304L;
    public static final int MAX_FACE_INDEX = 6;

    public static SnapshotBatch decodeSnapshot(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            int batchIndex = in.readUnsignedShort();
            int batchTotal = in.readUnsignedShort();
            List<WireLayer> layers = readWireLayersChecked(in, 16384, "Snapshot");
            ensureExhausted(in);
            return new SnapshotBatch(batchIndex, batchTotal, layers);
        }
    }

    public static List<WireLayer> decodeUpdatePush(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            List<WireLayer> layers = readWireLayersChecked(in, 4096, "UpdatePush");
            ensureExhausted(in);
            return layers;
        }
    }

    private static List<WireLayer> readWireLayersChecked(DataInputStream in, int maxLayers, String kind) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > maxLayers) {
            throw new IOException("Invalid layer count in " + kind + ": " + count);
        }
        List<WireLayer> layers = new ArrayList<>(Math.min(count, 256));
        long totalPixels = 0L;
        for (int i = 0; i < count; i++) {
            WireLayer layer = readWireLayer(in);
            totalPixels += (long) layer.width() * layer.height();
            if (totalPixels > MAX_BATCH_TOTAL_PIXELS) {
                throw new IOException(kind + " unpacked pixel budget exceeded: " + totalPixels + " > " + MAX_BATCH_TOTAL_PIXELS);
            }
            layers.add(layer);
        }
        return layers;
    }

    public static long decodeDeleteAck(byte[] payload) throws IOException {
        return readSingleDrawingId(payload);
    }

    public static long decodeDeletePush(byte[] payload) throws IOException {
        return readSingleDrawingId(payload);
    }

    public static WhitelistAck decodeWhitelistAck(byte[] payload) throws IOException {
        DataInputStream in = stream(payload);
        int action = in.readUnsignedByte();
        validateAdminAction(action);
        boolean changed = in.readUnsignedByte() != 0;
        UUID targetUuid = readUuid(in);
        String targetName = readString(in);
        long kickedClients = Integer.toUnsignedLong(in.readInt());
        int count = in.readUnsignedShort();
        if (count > 10000) {
            throw new IOException("Whitelist entry count exceeds limit: " + count);
        }
        List<WhitelistEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID uuid = readUuid(in);
            String name = readString(in);
            entries.add(new WhitelistEntry(uuid, name));
        }
        ensureExhausted(in);
        return new WhitelistAck(action, changed, targetUuid, targetName, kickedClients, List.copyOf(entries));
    }

    public static MirrorAck decodeMirrorAck(byte[] payload) throws IOException {
        DataInputStream in = stream(payload);
        int action = in.readUnsignedByte();
        validateAdminAction(action);
        boolean changed = in.readUnsignedByte() != 0;
        boolean removeAll = in.readUnsignedByte() != 0;
        String targetServer = readString(in);
        List<String> addresses = readStringList(in, 64);
        long affectedClients = Integer.toUnsignedLong(in.readInt());
        int serverCount = in.readUnsignedShort();
        if (serverCount > 1024) {
            throw new IOException("Mirror server count exceeds limit: " + serverCount);
        }
        List<MirrorServer> servers = new ArrayList<>(serverCount);
        for (int i = 0; i < serverCount; i++) {
            String name = readString(in);
            List<String> srvAddrs = readStringList(in, 64);
            servers.add(new MirrorServer(name, List.copyOf(srvAddrs)));
        }
        ensureExhausted(in);
        return new MirrorAck(
                action,
                changed,
                removeAll,
                targetServer,
                List.copyOf(addresses),
                affectedClients,
                List.copyOf(servers));
    }

    private static long readSingleDrawingId(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            long drawingId = in.readLong();
            ensureExhausted(in);
            return drawingId;
        }
    }

    private static WireLayer readWireLayer(DataInputStream in) throws IOException {
        long drawingId = in.readLong();
        long seq = in.readLong();
        UUID authorUuid = readUuid(in);
        String authorName = readString(in);
        long createdAtMs = in.readLong();
        int blockX = in.readInt();
        int blockY = in.readInt();
        int blockZ = in.readInt();
        int surfaceId = in.readUnsignedShort();
        int face = in.readUnsignedByte();
        if (face > MAX_FACE_INDEX) {
            throw new IOException("Invalid layer face: " + face);
        }
        byte[] quadVerts48 = in.readNBytes(48);
        if (quadVerts48.length != 48) {
            throw new EOFException("Unexpected end of payload reading quad_verts");
        }
        validateQuadVerts48(quadVerts48);
        int texelFormat = in.readUnsignedByte();
        if (texelFormat != TEXEL_FORMAT_RGBA8_BINARY_ALPHA) {
            throw new IOException("Unsupported texelFormat: " + texelFormat);
        }
        int width = in.readUnsignedShort();
        int height = in.readUnsignedShort();
        long blockHash = in.readLong();
        int texLen = in.readInt();
        if (texLen <= 0 || texLen > 1048576) {
            throw new IOException("Invalid texels buffer length: " + texLen);
        }
        byte[] compressed = in.readNBytes(texLen);
        if (compressed.length != texLen) {
            throw new EOFException("Unexpected end of payload reading texels");
        }
        int[] pixels = decompressZlibRgba8ToArgb(compressed, width, height);
        return new WireLayer(
                drawingId, seq, authorUuid, authorName, createdAtMs,
                blockX, blockY, blockZ, surfaceId, face, quadVerts48,
                texelFormat, width, height, blockHash, pixels);
    }

    private static void validateQuadVerts48(byte[] quadVerts48) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(quadVerts48);
        for (int i = 0; i < 12; i++) {
            float v = buf.getFloat();
            if (!Float.isFinite(v) || v < -2.0f || v > 3.0f) {
                throw new IOException("Invalid quad vertex coordinate: " + v);
            }
        }
    }

    /**
     * Вспомогательный разбор WorldContext (используется в unit-тестах совместимости с Go-сервером).
     */
    public static DecodedWorldContext decodeWorldContext(byte[] payload) throws IOException {
        try (DataInputStream in = stream(payload)) {
            String rawAddress = readString(in);
            String dimId = readString(in);
            String dimTypeId = readString(in);
            long biomeZoomSeed = in.readLong();
            String externalWorldId = readString(in);
            boolean viaLogin = in.readUnsignedByte() != 0;
            int count = in.readUnsignedShort();
            List<ChunkFingerprint> fps = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                fps.add(new ChunkFingerprint(in.readInt(), in.readInt(), in.readLong()));
            }
            ensureExhausted(in);
            return new DecodedWorldContext(rawAddress, dimId, dimTypeId, biomeZoomSeed, externalWorldId, viaLogin, fps);
        }
    }

    public record DecodedWorldContext(
            String rawAddress,
            String dimId,
            String dimTypeId,
            long biomeZoomSeed,
            String externalWorldId,
            boolean viaLogin,
            List<ChunkFingerprint> fingerprints) {
    }

    @FunctionalInterface
    private interface PayloadWriter {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] frame(int type, int requestId, PayloadWriter writer) {
        return frameWithVersion(PROTOCOL_VERSION, type, requestId, writer);
    }

    private static byte[] frameWithVersion(int version, int type, int requestId, PayloadWriter writer) {
        try {
            ByteArrayOutputStream raw = new ByteArrayOutputStream(128);
            DataOutputStream out = new DataOutputStream(raw);
            out.writeShort(version);
            out.writeByte(type);
            out.writeByte(0);
            out.writeInt(requestId);
            writer.write(out);
            out.flush();
            return raw.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize binary frame", e);
        }
    }

    private static DataInputStream stream(byte[] payload) {
        return new DataInputStream(new ByteArrayInputStream(payload));
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] utf8 = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        if (utf8.length > 65535) {
            throw new IllegalArgumentException("String exceeds 65535 UTF-8 byte limit");
        }
        out.writeShort(utf8.length);
        out.write(utf8);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] buf = in.readNBytes(len);
        if (buf.length != len) {
            throw new EOFException("Unexpected end of payload reading string");
        }
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static void writeUuid(DataOutputStream out, UUID uuid) throws IOException {
        out.writeLong(uuid.getMostSignificantBits());
        out.writeLong(uuid.getLeastSignificantBits());
    }

    private static UUID readUuid(DataInputStream in) throws IOException {
        long msb = in.readLong();
        long lsb = in.readLong();
        return new UUID(msb, lsb);
    }

    private static void ensureExhausted(DataInputStream in) throws IOException {
        if (in.available() != 0) {
            throw new IOException("Trailing bytes at end of payload: " + in.available());
        }
    }

    private static void validateAdminAction(int action) {
        if (action < ADMIN_ACTION_ADD || action > ADMIN_ACTION_LIST) {
            throw new IllegalArgumentException("Unsupported admin action: " + action);
        }
    }

    private static void writeStringList(DataOutputStream out, List<String> items) throws IOException {
        if (items.size() > 65535) {
            throw new IllegalArgumentException("String list exceeds 65535 elements");
        }
        out.writeShort(items.size());
        for (String item : items) {
            writeString(out, item);
        }
    }

    private static List<String> readStringList(DataInputStream in, int maxCount) throws IOException {
        int count = in.readUnsignedShort();
        if (count > maxCount) {
            throw new IOException("String list count exceeds limit: " + count);
        }
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(readString(in));
        }
        return out;
    }
}
