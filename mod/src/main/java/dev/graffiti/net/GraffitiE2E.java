package dev.graffiti.net;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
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
import java.util.Locale;

/**
 * Сквозное шифрование Клиент <-> Узел (X25519 + Ed25519 + HKDF-SHA256 + AES-256-GCM),
 * полностью совместимое с Go-пакетом internal/e2e.
 */
public final class GraffitiE2E {
    public static final String CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    public static final int ROOM_CODE_LENGTH = 6;
    public static final int INVITE_FINGERPRINT_BYTES = 10;
    public static final int INVITE_FINGERPRINT_LENGTH = 17;
    public static final int KEY_SIZE = 32;
    public static final int RANDOM_SIZE = 16;
    public static final int SIGNATURE_SIZE = 64;
    public static final int IV_PREFIX_SIZE = 4;
    public static final int GCM_NONCE_SIZE = 12;
    public static final int GCM_TAG_BITS = 128;

    private static final byte DIR_CLIENT_TO_NODE = 1;
    private static final byte DIR_NODE_TO_CLIENT = 2;

    private static final BigInteger BASE31 = BigInteger.valueOf(CODE_ALPHABET.length());
    private static final BigInteger U80_LIMIT = BigInteger.ONE.shiftLeft(INVITE_FINGERPRINT_BYTES * 8);

    private static final byte[] TRANSCRIPT_DOMAIN = "graffiti-e2e-v2\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_INFO_DOMAIN = "graffiti-e2e-v1-keys\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MOJANG_SERVER_ID_DOMAIN = "graffiti-mojang-v1\0".getBytes(StandardCharsets.US_ASCII);

    // RFC 8410 SubjectPublicKeyInfo 12-байтные префиксы для raw 32-байтных ключей.
    private static final byte[] X25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00
    };
    private static final byte[] ED25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private GraffitiE2E() {
    }

    /** Проверка и нормализация 6-символьного кода комнаты (без 0/O/1/I/L). */
    public static String normalizeRoomCode(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Room code cannot be empty");
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.length() != ROOM_CODE_LENGTH) {
            throw new IllegalArgumentException("Room code must be " + ROOM_CODE_LENGTH + " characters");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (CODE_ALPHABET.indexOf(trimmed.charAt(i)) < 0) {
                throw new IllegalArgumentException("Room code contains invalid character '" + trimmed.charAt(i) + "'");
            }
        }
        return trimmed;
    }

    public static boolean isValidRoomCode(String raw) {
        try {
            normalizeRoomCode(raw);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public record ParsedInvite(String canonicalInvite, String roomCode, String fingerprint) {
    }

    /** Вычисляет 17-символьный 80-битный отпечаток Ed25519 ключа в CODE_ALPHABET. */
    public static String keyFingerprint(byte[] nodePubKey32) {
        if (nodePubKey32 == null || nodePubKey32.length != KEY_SIZE) {
            throw new IllegalArgumentException("Invalid Ed25519 public key length");
        }
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(nodePubKey32);
            byte[] fpBytes = Arrays.copyOf(sum, INVITE_FINGERPRINT_BYTES);
            BigInteger val = new BigInteger(1, fpBytes);
            char[] out = new char[INVITE_FINGERPRINT_LENGTH];
            for (int i = INVITE_FINGERPRINT_LENGTH - 1; i >= 0; i--) {
                BigInteger[] qr = val.divideAndRemainder(BASE31);
                val = qr[0];
                out[i] = CODE_ALPHABET.charAt(qr[1].intValue());
            }
            return new String(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String parseKeyFingerprint(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Key fingerprint cannot be empty");
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.length() != INVITE_FINGERPRINT_LENGTH) {
            throw new IllegalArgumentException("Key fingerprint must be " + INVITE_FINGERPRINT_LENGTH + " characters");
        }
        BigInteger val = BigInteger.ZERO;
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            int idx = CODE_ALPHABET.indexOf(ch);
            if (idx < 0) {
                throw new IllegalArgumentException("Key fingerprint contains invalid character '" + ch + "'");
            }
            val = val.multiply(BASE31).add(BigInteger.valueOf(idx));
        }
        if (val.compareTo(U80_LIMIT) >= 0) {
            throw new IllegalArgumentException("Key fingerprint out of 80-bit range");
        }
        return trimmed;
    }

    public static String formatInviteCode(String roomCode, byte[] nodePubKey32) {
        return normalizeRoomCode(roomCode) + "-" + keyFingerprint(nodePubKey32);
    }

    /** Разбирает и нормализует полное приглашение формата CODE-FINGERPRINT. */
    public static ParsedInvite parseInviteCode(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Invite code cannot be empty");
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        int dash = trimmed.indexOf('-');
        if (dash < 0 || trimmed.indexOf('-', dash + 1) >= 0) {
            throw new IllegalArgumentException(
                    "Invite code must have format CODE-FINGERPRINT (" + ROOM_CODE_LENGTH + "-" + INVITE_FINGERPRINT_LENGTH + " characters)");
        }
        String code = normalizeRoomCode(trimmed.substring(0, dash));
        String fp = parseKeyFingerprint(trimmed.substring(dash + 1));
        return new ParsedInvite(code + "-" + fp, code, fp);
    }

    public static boolean isValidInviteCode(String raw) {
        try {
            parseInviteCode(raw);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Вычисляет детерминированный Mojang serverId по транскрипту рукопожатия E2E. */
    public static String deriveMojangServerId(byte[] transcript) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(MOJANG_SERVER_ID_DOMAIN);
            md.update(transcript);
            byte[] sum = md.digest();
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit((sum[i] >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(sum[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Удаляет §-коды и bidi/управляющие символы из отображаемого имени узла. */
    public static String sanitizeDisplayText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        boolean skipNext = false;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (cp == '§') {
                skipNext = true;
                continue;
            }
            if (isForbiddenFormatCodePoint(cp) || Character.isISOControl(cp)) {
                continue;
            }
            sb.appendCodePoint(cp);
        }
        return sb.toString().trim();
    }

    private static boolean isForbiddenFormatCodePoint(int cp) {
        return cp == 0x061C
                || cp == 0xFEFF
                || (cp >= 0x200B && cp <= 0x200F)
                || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069);
    }

    /** Вычисляет node_id (24 hex-символа от SHA-256 публичного ключа Ed25519), аналогично серверу. */
    public static String deriveNodeId(byte[] nodePubKey32) {
        if (nodePubKey32 == null || nodePubKey32.length != KEY_SIZE) {
            return "";
        }
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(nodePubKey32);
            StringBuilder sb = new StringBuilder(24);
            for (int i = 0; i < 12; i++) {
                sb.append(Character.forDigit((sum[i] >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(sum[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String encodePublicKeyBase64(byte[] nodePubKey32) {
        return Base64.getEncoder().encodeToString(nodePubKey32);
    }

    public static byte[] handshakeTranscript(
            byte[] nodePub32,
            byte[] clientEcdhPub32,
            byte[] clientRandom16,
            byte[] serverEcdhPub32,
            byte[] serverRandom16,
            String roomCode) {
        return handshakeTranscript(
                nodePub32, clientEcdhPub32, clientRandom16, serverEcdhPub32, serverRandom16,
                roomCode, GraffitiProtocol.PROTOCOL_MIN_VERSION, GraffitiProtocol.PROTOCOL_MAX_VERSION, GraffitiProtocol.PROTOCOL_MAX_VERSION);
    }

    public static byte[] handshakeTranscript(
            byte[] nodePub32,
            byte[] clientEcdhPub32,
            byte[] clientRandom16,
            byte[] serverEcdhPub32,
            byte[] serverRandom16,
            String roomCode,
            int clientMinVersion,
            int clientMaxVersion,
            int selectedVersion) {
        byte[] codeBytes = (roomCode == null ? "" : roomCode).getBytes(StandardCharsets.UTF_8);
        try {
            ByteArrayOutputStream raw = new ByteArrayOutputStream(
                    TRANSCRIPT_DOMAIN.length + KEY_SIZE * 3 + RANDOM_SIZE * 2 + 2 + codeBytes.length + 6);
            DataOutputStream out = new DataOutputStream(raw);
            out.write(TRANSCRIPT_DOMAIN);
            out.write(nodePub32);
            out.write(clientEcdhPub32);
            out.write(clientRandom16);
            out.write(serverEcdhPub32);
            out.write(serverRandom16);
            out.writeShort(codeBytes.length);
            out.write(codeBytes);
            out.writeShort(clientMinVersion);
            out.writeShort(clientMaxVersion);
            out.writeShort(selectedVersion);
            out.flush();
            return raw.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] buildKeyInfo(
            byte[] nodePub32,
            byte[] clientEcdhPub32,
            byte[] serverEcdhPub32,
            String roomCode) {
        byte[] codeBytes = (roomCode == null ? "" : roomCode).getBytes(StandardCharsets.UTF_8);
        try {
            ByteArrayOutputStream raw = new ByteArrayOutputStream(
                    KEY_INFO_DOMAIN.length + KEY_SIZE * 3 + 2 + codeBytes.length);
            DataOutputStream out = new DataOutputStream(raw);
            out.write(KEY_INFO_DOMAIN);
            out.write(nodePub32);
            out.write(clientEcdhPub32);
            out.write(serverEcdhPub32);
            out.writeShort(codeBytes.length);
            out.write(codeBytes);
            out.flush();
            return raw.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hkdfSha256(byte[] salt, byte[] ikm, byte[] info, int outLen) throws GeneralSecurityException {
        Mac extract = Mac.getInstance("HmacSHA256");
        extract.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = extract.doFinal(ikm);

        byte[] okm = new byte[outLen];
        byte[] prev = new byte[0];
        int offset = 0;
        byte counter = 1;
        while (offset < outLen) {
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(prev);
            expand.update(info);
            expand.update(counter++);
            prev = expand.doFinal();
            int take = Math.min(prev.length, outLen - offset);
            System.arraycopy(prev, 0, okm, offset, take);
            offset += take;
        }
        return okm;
    }

    public static ClientInitiator newInitiator(String roomCode) throws GeneralSecurityException {
        return newInitiator(roomCode, GraffitiProtocol.PROTOCOL_MIN_VERSION, GraffitiProtocol.PROTOCOL_MAX_VERSION);
    }

    public static ClientInitiator newInitiator(String roomCode, int clientMinVersion, int clientMaxVersion) throws GeneralSecurityException {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("X25519");
        KeyPair kp = kpg.generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();
        if (spki.length != X25519_SPKI_PREFIX.length + KEY_SIZE
                || !Arrays.equals(spki, 0, X25519_SPKI_PREFIX.length, X25519_SPKI_PREFIX, 0, X25519_SPKI_PREFIX.length)) {
            throw new GeneralSecurityException("Unexpected X25519 SPKI encoding length: " + spki.length);
        }
        byte[] clientEcdhPub = Arrays.copyOfRange(spki, X25519_SPKI_PREFIX.length, spki.length);
        byte[] rnd = new byte[RANDOM_SIZE];
        SECURE_RANDOM.nextBytes(rnd);
        return new ClientInitiator(kp, clientEcdhPub, rnd, roomCode == null ? "" : roomCode, clientMinVersion, clientMaxVersion);
    }

    /** Одноразовый клиентский инициатор E2E-рукопожатия. */
    public static final class ClientInitiator {
        private final KeyPair keyPair;
        private final byte[] clientEcdhPub;
        private final byte[] clientRandom;
        private final String roomCode;
        private final int clientMinVersion;
        private final int clientMaxVersion;

        private ClientInitiator(
                KeyPair keyPair,
                byte[] clientEcdhPub,
                byte[] clientRandom,
                String roomCode,
                int clientMinVersion,
                int clientMaxVersion) {
            this.keyPair = keyPair;
            this.clientEcdhPub = clientEcdhPub;
            this.clientRandom = clientRandom;
            this.roomCode = roomCode;
            this.clientMinVersion = clientMinVersion;
            this.clientMaxVersion = clientMaxVersion;
        }

        public byte[] clientEcdhPub() {
            return Arrays.copyOf(clientEcdhPub, clientEcdhPub.length);
        }

        public byte[] clientRandom() {
            return Arrays.copyOf(clientRandom, clientRandom.length);
        }

        public String roomCode() {
            return roomCode;
        }

        public int clientMinVersion() {
            return clientMinVersion;
        }

        public int clientMaxVersion() {
            return clientMaxVersion;
        }

        public Session complete(
                byte[] nodePub32,
                byte[] serverEcdhPub32,
                byte[] serverRandom16,
                byte[] signature64) throws GeneralSecurityException {
            return complete(nodePub32, serverEcdhPub32, serverRandom16, signature64, clientMaxVersion);
        }

        public Session complete(
                byte[] nodePub32,
                byte[] serverEcdhPub32,
                byte[] serverRandom16,
                byte[] signature64,
                int selectedVersion) throws GeneralSecurityException {
            if (nodePub32 == null || nodePub32.length != KEY_SIZE
                    || serverEcdhPub32 == null || serverEcdhPub32.length != KEY_SIZE
                    || serverRandom16 == null || serverRandom16.length != RANDOM_SIZE
                    || signature64 == null || signature64.length != SIGNATURE_SIZE) {
                throw new GeneralSecurityException("Malformed E2EResponse key material");
            }

            // 1. Проверяем Ed25519 подпись узла по полному транскрипту рукопожатия (включая версии протокола).
            byte[] edSpki = new byte[ED25519_SPKI_PREFIX.length + KEY_SIZE];
            System.arraycopy(ED25519_SPKI_PREFIX, 0, edSpki, 0, ED25519_SPKI_PREFIX.length);
            System.arraycopy(nodePub32, 0, edSpki, ED25519_SPKI_PREFIX.length, KEY_SIZE);
            PublicKey nodeEdKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(edSpki));

            byte[] transcript = handshakeTranscript(
                    nodePub32, clientEcdhPub, clientRandom, serverEcdhPub32, serverRandom16,
                    roomCode, clientMinVersion, clientMaxVersion, selectedVersion);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(nodeEdKey);
            verifier.update(transcript);
            if (!verifier.verify(signature64)) {
                throw new GeneralSecurityException("Invalid node Ed25519 signature on E2E handshake");
            }

            // 2. Вычисляем общий секрет X25519.
            byte[] xSpki = new byte[X25519_SPKI_PREFIX.length + KEY_SIZE];
            System.arraycopy(X25519_SPKI_PREFIX, 0, xSpki, 0, X25519_SPKI_PREFIX.length);
            System.arraycopy(serverEcdhPub32, 0, xSpki, X25519_SPKI_PREFIX.length, KEY_SIZE);
            PublicKey srvXKey = KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(xSpki));

            KeyAgreement ka = KeyAgreement.getInstance("XDH");
            ka.init(keyPair.getPrivate());
            ka.doPhase(srvXKey, true);
            byte[] sharedSecret = ka.generateSecret();
            if (sharedSecret.length != KEY_SIZE || isAllZero(sharedSecret)) {
                throw new GeneralSecurityException("Invalid X25519 shared secret");
            }

            // 3. Деривация ключей HKDF-SHA256.
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(clientRandom);
            sha.update(serverRandom16);
            byte[] salt = sha.digest();
            byte[] info = buildKeyInfo(nodePub32, clientEcdhPub, serverEcdhPub32, roomCode);
            byte[] okm = hkdfSha256(salt, sharedSecret, info, 72);

            SecretKeySpec c2nKey = new SecretKeySpec(okm, 0, 32, "AES");
            SecretKeySpec n2cKey = new SecretKeySpec(okm, 32, 32, "AES");
            byte[] c2nIv = Arrays.copyOfRange(okm, 64, 68);
            byte[] n2cIv = Arrays.copyOfRange(okm, 68, 72);
            String mojangServerId = deriveMojangServerId(transcript);
            return new Session(c2nKey, n2cKey, c2nIv, n2cIv, deriveNodeId(nodePub32),
                    encodePublicKeyBase64(nodePub32), mojangServerId);
        }
    }

    public record SealedPacket(long seq, byte[] ciphertext) {
    }

    /** Установленная E2E-сессия AES-256-GCM с монотонными порядковыми номерами кадров. */
    public static final class Session {
        private final SecretKeySpec sendKey;
        private final SecretKeySpec recvKey;
        private final byte[] sendIvPrefix;
        private final byte[] recvIvPrefix;
        private final String nodeId;
        private final String nodePubKeyBase64;
        private final String mojangServerId;

        private final Object sendLock = new Object();
        private long sendSeq = 1L;

        private final Object recvLock = new Object();
        private long recvSeq = 1L;

        private Session(
                SecretKeySpec sendKey,
                SecretKeySpec recvKey,
                byte[] sendIvPrefix,
                byte[] recvIvPrefix,
                String nodeId,
                String nodePubKeyBase64,
                String mojangServerId) {
            this.sendKey = sendKey;
            this.recvKey = recvKey;
            this.sendIvPrefix = sendIvPrefix;
            this.recvIvPrefix = recvIvPrefix;
            this.nodeId = nodeId;
            this.nodePubKeyBase64 = nodePubKeyBase64;
            this.mojangServerId = mojangServerId;
        }

        public String nodeId() {
            return nodeId;
        }

        public String nodePubKeyBase64() {
            return nodePubKeyBase64;
        }

        public String mojangServerId() {
            return mojangServerId;
        }

        public SealedPacket seal(byte[] plaintext) throws GeneralSecurityException {
            return sealWithHeader(GraffitiProtocol.PROTOCOL_VERSION, GraffitiProtocol.MSG_ENCRYPTED, 0, 0, plaintext);
        }

        public SealedPacket sealWithHeader(
                int outerVersion,
                int outerType,
                int outerFlags,
                int outerReqId,
                byte[] plaintext) throws GeneralSecurityException {
            synchronized (sendLock) {
                if (sendSeq <= 0L || sendSeq == Long.MAX_VALUE) {
                    throw new GeneralSecurityException("E2E send sequence exhausted");
                }
                long seq = sendSeq++;
                byte[] nonce = buildNonce(sendIvPrefix, seq);
                byte[] aad = buildAad(outerVersion, outerType, outerFlags, outerReqId, DIR_CLIENT_TO_NODE, seq);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, sendKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
                cipher.updateAAD(aad);
                return new SealedPacket(seq, cipher.doFinal(plaintext));
            }
        }

        public byte[] open(long seq, byte[] ciphertext) throws GeneralSecurityException {
            return openWithHeader(GraffitiProtocol.PROTOCOL_VERSION, GraffitiProtocol.MSG_ENCRYPTED, 0, 0, seq, ciphertext);
        }

        public byte[] openWithHeader(
                int outerVersion,
                int outerType,
                int outerFlags,
                int outerReqId,
                long seq,
                byte[] ciphertext) throws GeneralSecurityException {
            synchronized (recvLock) {
                if (seq != recvSeq) {
                    throw new GeneralSecurityException("Unexpected E2E sequence: got " + seq + ", expected " + recvSeq);
                }
                byte[] nonce = buildNonce(recvIvPrefix, seq);
                byte[] aad = buildAad(outerVersion, outerType, outerFlags, outerReqId, DIR_NODE_TO_CLIENT, seq);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, recvKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
                cipher.updateAAD(aad);
                byte[] pt = cipher.doFinal(ciphertext);
                recvSeq++;
                return pt;
            }
        }

        private static byte[] buildNonce(byte[] prefix4, long seq) {
            ByteBuffer buf = ByteBuffer.allocate(GCM_NONCE_SIZE);
            buf.put(prefix4);
            buf.putLong(seq);
            return buf.array();
        }

        private static byte[] buildAad(
                int outerVersion,
                int outerType,
                int outerFlags,
                int outerReqId,
                byte dir,
                long seq) {
            ByteBuffer buf = ByteBuffer.allocate(17);
            buf.putShort((short) outerVersion);
            buf.put((byte) outerType);
            buf.put((byte) outerFlags);
            buf.putInt(outerReqId);
            buf.put(dir);
            buf.putLong(seq);
            return buf.array();
        }
    }

    private static boolean isAllZero(byte[] b) {
        int acc = 0;
        for (byte v : b) {
            acc |= (v & 0xFF);
        }
        return acc == 0;
    }
}
