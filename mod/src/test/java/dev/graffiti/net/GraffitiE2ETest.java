package dev.graffiti.net;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class GraffitiE2ETest {
    private static final byte[] X25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00
    };
    private static final byte[] ED25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    @Test
    void roomCodeAndInviteValidationRejectsAmbiguousCharsBareCodesAndControlRunes() throws Exception {
        assertEquals("K7M4P2", GraffitiE2E.normalizeRoomCode(" k7m4p2 "));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.normalizeRoomCode("AB0DEF"));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.normalizeRoomCode("ABODEF"));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.normalizeRoomCode("AB1DEF"));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.normalizeRoomCode("ABIDEF"));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.normalizeRoomCode("ABLDEF"));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.normalizeRoomCode("SHORT"));
        assertFalse(GraffitiE2E.isValidRoomCode("TOO_LONG"));

        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();
        byte[] rawPub = Arrays.copyOfRange(spki, ED25519_SPKI_PREFIX.length, spki.length);
        String invite = GraffitiE2E.formatInviteCode("k7m4p2", rawPub);
        GraffitiE2E.ParsedInvite parsed = GraffitiE2E.parseInviteCode(" " + invite.toLowerCase() + " ");
        assertEquals(invite, parsed.canonicalInvite());
        assertEquals("K7M4P2", parsed.roomCode());
        assertEquals(17, parsed.fingerprint().length());
        // Bare 6-char room code without key fingerprint must fail invite parsing.
        assertFalse(GraffitiE2E.isValidInviteCode("K7M4P2"));
        assertThrows(IllegalArgumentException.class, () -> GraffitiE2E.parseInviteCode("K7M4P2"));

        // Text sanitization strips § color formatting and Bidi characters.
        assertEquals("Clean Host!", GraffitiE2E.sanitizeDisplayText("§4Clean §lHost!\u202E"));
    }

    @Test
    void e2eHandshakeEncryptDecryptAndReplayTamperGuards() throws Exception {
        KeyPair nodeIdKp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] nodePubSpki = nodeIdKp.getPublic().getEncoded();
        byte[] nodePubRaw = Arrays.copyOfRange(nodePubSpki, ED25519_SPKI_PREFIX.length, nodePubSpki.length);

        GraffitiE2E.ClientInitiator ci = GraffitiE2E.newInitiator("K7M4P2");

        KeyPair srvEcdhKp = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        byte[] srvPubSpki = srvEcdhKp.getPublic().getEncoded();
        byte[] srvEcdhRaw = Arrays.copyOfRange(srvPubSpki, X25519_SPKI_PREFIX.length, srvPubSpki.length);
        byte[] srvRnd = new byte[16];
        new SecureRandom().nextBytes(srvRnd);

        byte[] transcript = GraffitiE2E.handshakeTranscript(
                nodePubRaw, ci.clientEcdhPub(), ci.clientRandom(), srvEcdhRaw, srvRnd, "K7M4P2");
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(nodeIdKp.getPrivate());
        signer.update(transcript);
        byte[] sig = signer.sign();

        GraffitiE2E.Session cliSess = ci.complete(nodePubRaw, srvEcdhRaw, srvRnd, sig);
        assertEquals(24, cliSess.nodeId().length());

        // Derive matching server keys independently using JDK JCA.
        byte[] cSpki = new byte[X25519_SPKI_PREFIX.length + 32];
        System.arraycopy(X25519_SPKI_PREFIX, 0, cSpki, 0, X25519_SPKI_PREFIX.length);
        System.arraycopy(ci.clientEcdhPub(), 0, cSpki, X25519_SPKI_PREFIX.length, 32);
        PublicKey cXKey = KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(cSpki));
        KeyAgreement ka = KeyAgreement.getInstance("XDH");
        ka.init(srvEcdhKp.getPrivate());
        ka.doPhase(cXKey, true);
        byte[] shared = ka.generateSecret();

        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(ci.clientRandom());
        sha.update(srvRnd);
        byte[] salt = sha.digest();
        byte[] codeBytes = "K7M4P2".getBytes(StandardCharsets.UTF_8);
        byte[] domain = "graffiti-e2e-v1-keys\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer infoBuf = ByteBuffer.allocate(domain.length + 32 * 3 + 2 + codeBytes.length);
        infoBuf.put(domain).put(nodePubRaw).put(ci.clientEcdhPub()).put(srvEcdhRaw)
                .putShort((short) codeBytes.length).put(codeBytes);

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
            exp.update(infoBuf.array());
            exp.update(ctr++);
            prev = exp.doFinal();
            int n = Math.min(prev.length, okm.length - off);
            System.arraycopy(prev, 0, okm, off, n);
            off += n;
        }
        SecretKeySpec c2nKey = new SecretKeySpec(okm, 0, 32, "AES");
        SecretKeySpec n2cKey = new SecretKeySpec(okm, 32, 32, "AES");
        byte[] c2nIv = Arrays.copyOfRange(okm, 64, 68);
        byte[] n2cIv = Arrays.copyOfRange(okm, 68, 72);

        // Client seals -> Server decrypts (with full 17-byte outer-header-bound AAD)
        GraffitiE2E.SealedPacket p1 = cliSess.seal("hello e2e".getBytes(StandardCharsets.UTF_8));
        assertEquals(1L, p1.seq());
        assertEquals(32, cliSess.mojangServerId().length());
        assertEquals(GraffitiE2E.deriveMojangServerId(transcript), cliSess.mojangServerId());
        Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
        dec.init(Cipher.DECRYPT_MODE, c2nKey,
                new GCMParameterSpec(128, ByteBuffer.allocate(12).put(c2nIv).putLong(p1.seq()).array()));
        dec.updateAAD(ByteBuffer.allocate(17)
                .putShort((short) GraffitiProtocol.PROTOCOL_VERSION)
                .put((byte) GraffitiProtocol.MSG_ENCRYPTED)
                .put((byte) 0)
                .putInt(0)
                .put((byte) 1)
                .putLong(p1.seq())
                .array());
        assertEquals("hello e2e", new String(dec.doFinal(p1.ciphertext()), StandardCharsets.UTF_8));

        // Server seals -> Client decrypts; outer header tamper, replay, or ciphertext tamper fails
        Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, n2cKey,
                new GCMParameterSpec(128, ByteBuffer.allocate(12).put(n2cIv).putLong(1L).array()));
        enc.updateAAD(ByteBuffer.allocate(17)
                .putShort((short) GraffitiProtocol.PROTOCOL_VERSION)
                .put((byte) GraffitiProtocol.MSG_ENCRYPTED)
                .put((byte) 0)
                .putInt(0)
                .put((byte) 2)
                .putLong(1L)
                .array());
        byte[] ct = enc.doFinal("node ack".getBytes(StandardCharsets.UTF_8));

        byte[] tampered = Arrays.copyOf(ct, ct.length);
        tampered[0] ^= (byte) 0xFF;
        assertThrows(Exception.class, () -> cliSess.open(1L, tampered));
        assertThrows(Exception.class, () -> cliSess.openWithHeader(
                GraffitiProtocol.PROTOCOL_VERSION, GraffitiProtocol.MSG_ENCRYPTED, 1, 0, 1L, ct));
        assertThrows(Exception.class, () -> cliSess.openWithHeader(
                GraffitiProtocol.PROTOCOL_VERSION, GraffitiProtocol.MSG_ENCRYPTED, 0, 42, 1L, ct));
        assertEquals("node ack", new String(cliSess.open(1L, ct), StandardCharsets.UTF_8));
        assertThrows(Exception.class, () -> cliSess.open(1L, ct));
    }

    @Test
    void matchesServerDeterministicTestVectors() throws Exception {
        byte[] nodePub = new byte[32];
        byte[] clientEcdh = new byte[32];
        byte[] serverEcdh = new byte[32];
        for (int i = 0; i < 32; i++) {
            nodePub[i] = (byte) (0x10 + i);
            clientEcdh[i] = (byte) (0x30 + i);
            serverEcdh[i] = (byte) (0x60 + i);
        }
        byte[] clientRnd = new byte[16];
        byte[] serverRnd = new byte[16];
        for (int i = 0; i < 16; i++) {
            clientRnd[i] = (byte) (0x50 + i);
            serverRnd[i] = (byte) (0x80 + i);
        }

        assertEquals("89c7460452eddff119fea041", GraffitiE2E.deriveNodeId(nodePub));
        assertEquals("2WRKEZ588GKQCD6XG", GraffitiE2E.keyFingerprint(nodePub));
        assertEquals("K7M4P2-2WRKEZ588GKQCD6XG", GraffitiE2E.formatInviteCode("K7M4P2", nodePub));

        byte[] transcript = GraffitiE2E.handshakeTranscript(
                nodePub, clientEcdh, clientRnd, serverEcdh, serverRnd, "K7M4P2", 5, 6, 6);
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(transcript);
        StringBuilder hex = new StringBuilder(64);
        for (byte b : sha) {
            hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        assertEquals("899f173cfd6eef98ad3da16f45d336c594fda8865950fca625f3dd7deb459a53", hex.toString());
        assertEquals("a385d9e32e2f9a8f5b67770f95f36a65", GraffitiE2E.deriveMojangServerId(transcript));
        // Downgrade tamper simulation: signed (5, 5, 5) rejected by client expecting [5..6]
        assertThrows(Exception.class, () -> {
            byte[] wrongTranscript = GraffitiE2E.handshakeTranscript(
                    nodePub, clientEcdh, clientRnd, serverEcdh, serverRnd, "K7M4P2", 5, 5, 5);
            assertNotEquals(MessageDigest.getInstance("SHA-256").digest(wrongTranscript), sha);
            KeyPair tmp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(tmp.getPrivate());
            s.update(wrongTranscript);
            byte[] wrongSig = s.sign();
            byte[] tmpPub = Arrays.copyOfRange(tmp.getPublic().getEncoded(), ED25519_SPKI_PREFIX.length, tmp.getPublic().getEncoded().length);
            GraffitiE2E.newInitiator("K7M4P2", 5, 6).complete(tmpPub, serverEcdh, serverRnd, wrongSig, 5);
        });
    }
}
