package e2e

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"unicode/utf8"

	_ "modernc.org/sqlite"
)

func TestIdentityPersistenceAndSignature(t *testing.T) {
	dir := t.TempDir()
	keyPath := filepath.Join(dir, "node.key")

	id1, err := LoadOrCreateIdentity(keyPath)
	if err != nil {
		t.Fatalf("LoadOrCreateIdentity create: %v", err)
	}
	if len(id1.NodeID) != NodeIDHexLen {
		t.Fatalf("unexpected node_id length: %d", len(id1.NodeID))
	}

	id2, err := LoadOrCreateIdentity(keyPath)
	if err != nil {
		t.Fatalf("LoadOrCreateIdentity reload: %v", err)
	}
	if id1.NodeID != id2.NodeID || !bytes.Equal(id1.PubKey, id2.PubKey) {
		t.Fatalf("reloaded identity differs from created")
	}

	sig := id1.Sign([]byte("hello relay"))
	if !VerifySignature(id2.PubKey, []byte("hello relay"), sig) {
		t.Fatal("expected valid Ed25519 signature")
	}
	if VerifySignature(id2.PubKey, []byte("tampered"), sig) {
		t.Fatal("expected invalid Ed25519 signature on tampered payload")
	}
}

func TestRoomCodeAndClientIPHashing(t *testing.T) {
	for i := 0; i < 64; i++ {
		code, err := GenerateRoomCode()
		if err != nil {
			t.Fatalf("GenerateRoomCode: %v", err)
		}
		if len(code) != RoomCodeLength {
			t.Fatalf("unexpected code len: %q", code)
		}
		norm, err := NormalizeRoomCode(strings.ToLower(code))
		if err != nil || norm != code {
			t.Fatalf("NormalizeRoomCode(%q) = %q, %v", code, norm, err)
		}
		for _, ch := range code {
			if ch == '0' || ch == 'O' || ch == '1' || ch == 'I' || ch == 'L' {
				t.Fatalf("ambiguous char %q in room code %q", ch, code)
			}
		}
	}
	if _, err := NormalizeRoomCode("AB0DEF"); err == nil {
		t.Fatal("expected 0 to be rejected")
	}
	if _, err := NormalizeRoomCode("SHORT"); err == nil {
		t.Fatal("expected short code to be rejected")
	}

	id, _ := GenerateEphemeralIdentity()
	fp, err := KeyFingerprint(id.PubKey)
	if err != nil || len(fp) != InviteFingerprintLength {
		t.Fatalf("KeyFingerprint = %q, %v", fp, err)
	}
	invite, err := FormatInviteCode("K7M4P2", id.PubKey)
	if err != nil {
		t.Fatalf("FormatInviteCode: %v", err)
	}
	canon, rc, parsedFp, err := ParseInviteCode(" " + strings.ToLower(invite) + " ")
	if err != nil || canon != invite || rc != "K7M4P2" || parsedFp != fp {
		t.Fatalf("ParseInviteCode = %q %q %q %v", canon, rc, parsedFp, err)
	}
	// Bare 6-char room code without fingerprint MUST be rejected to prevent relay MITM.
	if _, _, _, err := ParseInviteCode("K7M4P2"); err == nil {
		t.Fatal("expected bare 6-char room code without fingerprint to fail ParseInviteCode")
	}
	if got := NormalizeIPLimitKey("2001:db8:1234:5678:9999::1"); got != "2001:db8:1234:5678::/64" {
		t.Fatalf("NormalizeIPLimitKey IPv6 = %q", got)
	}

	secret := []byte("0123456789abcdef0123456789abcdef")
	h1 := HashClientIP(secret, "nodeA", "198.51.100.12")
	h2 := HashClientIP(secret, "nodeA", "::ffff:198.51.100.12")
	if h1 != h2 {
		t.Fatalf("expected IPv4 and IPv4-mapped IPv6 to hash identically: %s vs %s", h1, h2)
	}
	if h1 == HashClientIP(secret, "nodeB", "198.51.100.12") {
		t.Fatal("expected distinct per-node hashes for unlinkability")
	}
	v6a := HashClientIP(secret, "nodeA", "2001:db8:1234:5678::1")
	v6b := HashClientIP(secret, "nodeA", "2001:db8:1234:5678:abcd::99")
	if v6a != v6b {
		t.Fatalf("expected same IPv6 /64 prefix to share rate-limit hash: %s vs %s", v6a, v6b)
	}
}

func TestE2ESessionEncryptDecryptAndRejectTamper(t *testing.T) {
	id, err := GenerateEphemeralIdentity()
	if err != nil {
		t.Fatalf("GenerateEphemeralIdentity: %v", err)
	}

	ci, err := NewClientInitiator("K7M4P2")
	if err != nil {
		t.Fatalf("NewClientInitiator: %v", err)
	}

	srvSess, srvEcdhPub, srvRnd, sig, err := AcceptHandshake(id, ci.ClientEcdhPub, ci.ClientRandom, "K7M4P2", 5, 6, 6)
	if err != nil {
		t.Fatalf("AcceptHandshake: %v", err)
	}

	cliSess, err := ci.Complete(id.PubKey, srvEcdhPub, srvRnd, sig, 6)
	if err != nil {
		t.Fatalf("ClientInitiator.Complete: %v", err)
	}

	// Relay downgrade tamper (client offered [5..6], relay forged v5 [5..5]) must fail signature!
	_, srvEcdhDowngrade, srvRndDowngrade, sigDowngrade, err := AcceptHandshake(id, ci.ClientEcdhPub, ci.ClientRandom, "K7M4P2", 5, 5, 5)
	if err != nil {
		t.Fatalf("AcceptHandshake downgrade sim: %v", err)
	}
	if _, err := ci.Complete(id.PubKey, srvEcdhDowngrade, srvRndDowngrade, sigDowngrade, 5); err == nil {
		t.Fatal("expected Ed25519 verification failure when signed client version range mismatches [5..6] vs [5..5]")
	}

	// Wrong room code must fail signature verification cleanly.
	ciWrong, _ := NewClientInitiator("XXXXXX")
	if _, err := ciWrong.Complete(id.PubKey, srvEcdhPub, srvRnd, sig, 6); err == nil {
		t.Fatal("expected signature verification failure on wrong client transcript")
	}

	// Verify Mojang serverId matches between client and server and binds to transcript.
	if cliSess.MojangServerID() == "" || cliSess.MojangServerID() != srvSess.MojangServerID() {
		t.Fatalf("MojangServerID mismatch: cli=%q srv=%q", cliSess.MojangServerID(), srvSess.MojangServerID())
	}
	ciDiffRoom, _ := NewClientInitiator("XXXXXX")
	srvDiffRoom, _, _, _, _ := AcceptHandshake(id, ciDiffRoom.ClientEcdhPub, ciDiffRoom.ClientRandom, "XXXXXX", 5, 6, 6)
	if srvDiffRoom.MojangServerID() == srvSess.MojangServerID() {
		t.Fatal("expected MojangServerID to differ per handshake/room")
	}

	// Tampering outer header (Flags/ReqID) fails OpenWithHeader authentication.
	seq1, ct1, err := cliSess.Seal([]byte("hello world"))
	if err != nil || seq1 != 1 {
		t.Fatalf("cliSess.Seal: seq=%d err=%v", seq1, err)
	}
	if _, err := srvSess.OpenWithHeader(5, 29, 1, 0, seq1, ct1); err == nil {
		t.Fatal("expected outer header flag tamper to fail AEAD")
	}
	if _, err := srvSess.OpenWithHeader(5, 29, 0, 99, seq1, ct1); err == nil {
		t.Fatal("expected outer header reqID tamper to fail AEAD")
	}
	pt1, err := srvSess.Open(seq1, ct1)
	if err != nil || string(pt1) != "hello world" {
		t.Fatalf("srvSess.Open: pt=%q err=%v", pt1, err)
	}

	// Replay of seq1 must fail
	if _, err := srvSess.Open(seq1, ct1); err == nil {
		t.Fatal("expected replay detection")
	}

	// Server -> Client encrypted exchange
	seq2, ct2, err := srvSess.Seal([]byte("challenge"))
	if err != nil || seq2 != 1 {
		t.Fatalf("srvSess.Seal: seq=%d err=%v", seq2, err)
	}
	// Bit-flip tamper must fail GCM tag
	tampered := append([]byte(nil), ct2...)
	tampered[0] ^= 0xff
	if _, err := cliSess.Open(seq2, tampered); err == nil {
		t.Fatal("expected GCM auth tag failure")
	}
	// Unmodified frame still opens at expected seq2
	pt2, err := cliSess.Open(seq2, ct2)
	if err != nil || string(pt2) != "challenge" {
		t.Fatalf("cliSess.Open: pt=%q err=%v", pt2, err)
	}

	// Sanity check HKDF testability: zeroed EC scalar fails
	if _, err := newSessionFromSharedSecret(true, make([]byte, 32), id.PubKey, ci.ClientEcdhPub, ci.ClientRandom, srvEcdhPub, srvRnd, "", 5, 6, 6); err == nil {
		t.Fatal("expected all-zero shared secret rejection")
	}
}

func TestCrossLanguageDeterministicVectors(t *testing.T) {
	nodePub := make([]byte, 32)
	clientEcdh := make([]byte, 32)
	serverEcdh := make([]byte, 32)
	for i := 0; i < 32; i++ {
		nodePub[i] = byte(0x10 + i)
		clientEcdh[i] = byte(0x30 + i)
		serverEcdh[i] = byte(0x60 + i)
	}
	clientRnd := make([]byte, 16)
	serverRnd := make([]byte, 16)
	for i := 0; i < 16; i++ {
		clientRnd[i] = byte(0x50 + i)
		serverRnd[i] = byte(0x80 + i)
	}

	if got := DeriveNodeID(nodePub); got != "89c7460452eddff119fea041" {
		t.Fatalf("DeriveNodeID = %q", got)
	}
	if fp, err := KeyFingerprint(nodePub); err != nil || fp != "2WRKEZ588GKQCD6XG" {
		t.Fatalf("KeyFingerprint = %q, %v", fp, err)
	}
	if inv, err := FormatInviteCode("K7M4P2", nodePub); err != nil || inv != "K7M4P2-2WRKEZ588GKQCD6XG" {
		t.Fatalf("FormatInviteCode = %q, %v", inv, err)
	}
	transcript := HandshakeTranscript(nodePub, clientEcdh, clientRnd, serverEcdh, serverRnd, "K7M4P2", 5, 6, 6)
	sum := sha256.Sum256(transcript)
	if hex.EncodeToString(sum[:]) != "899f173cfd6eef98ad3da16f45d336c594fda8865950fca625f3dd7deb459a53" {
		t.Fatalf("Transcript SHA-256 = %x", sum[:])
	}
	if got := DeriveMojangServerID(transcript); got != "a385d9e32e2f9a8f5b67770f95f36a65" {
		t.Fatalf("DeriveMojangServerID = %q", got)
	}
}

func TestBuildSQLiteURIDSNAndBackupStaging(t *testing.T) {
	dsn := BuildSQLiteURIDSN("/tmp/dir 100%?#hash/data.db", "mode=ro&_pragma=busy_timeout(5000)")
	if !strings.HasPrefix(dsn, "file:/tmp/dir 100%25%3F%23hash/data.db?mode=ro") {
		t.Fatalf("unexpected escaped SQLite URI DSN: %q", dsn)
	}

	dir := t.TempDir()
	dbPath := filepath.Join(dir, "100%?#src.db")
	db, err := sql.Open("sqlite", BuildSQLiteURIDSN(dbPath, "_pragma=journal_mode(WAL)"))
	if err != nil {
		t.Fatalf("sql.Open: %v", err)
	}
	defer func() { _ = db.Close() }()
	if _, err := db.Exec(`CREATE TABLE t(x TEXT); INSERT INTO t VALUES ('ok');`); err != nil {
		t.Fatalf("seed db: %v", err)
	}

	ro, err := OpenReadOnlySQLite(context.Background(), dbPath)
	if err != nil {
		t.Fatalf("OpenReadOnlySQLite with special chars: %v", err)
	}
	defer func() { _ = ro.Close() }()

	if runtime.GOOS != "windows" {
		secretTarget := filepath.Join(dir, "existing.txt")
		if err := os.WriteFile(secretTarget, []byte("keep"), 0o600); err != nil {
			t.Fatalf("WriteFile: %v", err)
		}
		symlinkDest := filepath.Join(dir, "backups", "link.db")
		if err := os.MkdirAll(filepath.Dir(symlinkDest), 0o700); err != nil {
			t.Fatalf("MkdirAll: %v", err)
		}
		if err := os.Symlink(secretTarget, symlinkDest); err == nil {
			if err := BackupSQLite(context.Background(), db, symlinkDest); err == nil {
				t.Fatal("expected BackupSQLite to refuse symlink destination")
			}
		}
	}

	dest := filepath.Join(dir, "backups", "out.db")
	if err := BackupSQLite(context.Background(), db, dest); err != nil {
		t.Fatalf("BackupSQLite: %v", err)
	}
	if runtime.GOOS != "windows" {
		info, err := os.Stat(dest)
		if err != nil || info.Mode().Perm() != 0o600 {
			t.Fatalf("expected 0600 backup permissions, got %v (err=%v)", info, err)
		}
	}
}

func TestIPRateLimiterBoundedCapacityAndHasBudget(t *testing.T) {
	rl := NewIPRateLimiter(60, 2)
	if !rl.HasBudget("198.51.100.1") {
		t.Fatal("expected initial budget without consuming")
	}
	if !rl.Allow("198.51.100.1") || !rl.Allow("198.51.100.1") {
		t.Fatal("expected burst of 2 to succeed")
	}
	if rl.HasBudget("198.51.100.1") || rl.Allow("198.51.100.1") {
		t.Fatal("expected exhausted bucket")
	}

	// Simulate IP spray beyond DefaultRateLimiterMaxBuckets: map stays bounded O(1).
	for i := 0; i < DefaultRateLimiterMaxBuckets+500; i++ {
		_ = rl.Allow(filepath.Base(t.Name()) + "-" + string(rune('a'+(i%26))) + "-" + hex.EncodeToString([]byte{byte(i >> 8), byte(i)}))
	}
	rl.mu.Lock()
	nBuckets := len(rl.buckets)
	rl.mu.Unlock()
	if nBuckets > DefaultRateLimiterMaxBuckets {
		t.Fatalf("IPRateLimiter exceeded maxBuckets: %d > %d", nBuckets, DefaultRateLimiterMaxBuckets)
	}
}

func TestResolveRemoteAddrMultipleXFFHeadersAndHelpers(t *testing.T) {
	trusted, err := ParseTrustedProxies([]string{"127.0.0.1/32", "172.28.0.10/32"})
	if err != nil {
		t.Fatalf("ParseTrustedProxies: %v", err)
	}
	req := httptest.NewRequest(http.MethodGet, "http://relay.local/ws", nil)
	req.RemoteAddr = "172.28.0.10:54321"
	// Separate X-Forwarded-For headers (e.g., Nginx/HAProxy) must both be considered right-to-left.
	req.Header.Add("X-Forwarded-For", "198.51.100.77, 127.0.0.1")
	req.Header.Add("X-Forwarded-For", "172.28.0.10")
	if got := ResolveRemoteAddr(req, trusted); got != "198.51.100.77" {
		t.Fatalf("ResolveRemoteAddr multi-header XFF = %q, want 198.51.100.77", got)
	}

	untrustedReq := httptest.NewRequest(http.MethodGet, "http://relay.local/ws", nil)
	untrustedReq.RemoteAddr = "172.28.0.12:40000"
	untrustedReq.Header.Add("X-Forwarded-For", "")
	untrustedReq.Header.Add("X-Forwarded-For", "203.0.113.5")
	if peer, bad := UntrustedProxyHeaderPeer(untrustedReq, trusted); !bad || peer != "172.28.0.12" {
		t.Fatalf("UntrustedProxyHeaderPeer = (%q, %v), want (172.28.0.12, true)", peer, bad)
	}
}

func TestTruncateUTF8CloseReasonAndStrictUsername(t *testing.T) {
	longCyr := strings.Repeat("Привет", 30) // 12 bytes * 30 = 360 bytes
	reason := TruncateCloseReason(longCyr)
	if len(reason) > MaxWSCloseReasonBytes {
		t.Fatalf("TruncateCloseReason len=%d > %d", len(reason), MaxWSCloseReasonBytes)
	}
	if !utf8.ValidString(reason) {
		t.Fatalf("TruncateCloseReason broke UTF-8: %x", []byte(reason))
	}
	if TruncateUTF8("абвгд", 5) != "аб" {
		t.Fatalf("TruncateUTF8 split Cyrillic rune: %q", TruncateUTF8("абвгд", 5))
	}
	if !IsStrictMinecraftUsername("Player_01") || IsStrictMinecraftUsername("bad/name") || IsStrictMinecraftUsername("waytoolongusername17") {
		t.Fatal("unexpected IsStrictMinecraftUsername result")
	}
}
