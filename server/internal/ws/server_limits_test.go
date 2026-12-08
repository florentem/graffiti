package ws

import (
	"bytes"
	"compress/zlib"
	"context"
	"encoding/binary"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/storage"
)

func TestResolveRemoteAddr(t *testing.T) {
	cases := []struct {
		name       string
		remoteAddr string
		headers    map[string]string
		want       string
	}{
		{
			name:       "public peer ignores spoofed headers",
			remoteAddr: "198.51.100.9:43210",
			headers: map[string]string{
				"X-Forwarded-For": "1.2.3.4",
				"X-Real-IP":       "5.6.7.8",
			},
			want: "198.51.100.9",
		},
		{
			name:       "loopback proxy uses rightmost public XFF entry",
			remoteAddr: "127.0.0.1:43210",
			headers: map[string]string{
				"X-Forwarded-For": "1.1.1.1, 203.0.113.5",
			},
			want: "203.0.113.5",
		},
		{
			name:       "docker bridge proxy strips untrusted downstream private IP unless configured",
			remoteAddr: "172.18.0.2:55555",
			headers: map[string]string{
				"X-Forwarded-For": "203.0.113.42, 10.0.0.3",
			},
			want: "10.0.0.3",
		},
		{
			name:       "non-trusted 192.168 private peer cannot spoof XFF by default",
			remoteAddr: "192.168.1.50:55555",
			headers: map[string]string{
				"X-Forwarded-For": "203.0.113.42",
			},
			want: "192.168.1.50",
		},
		{
			name:       "trusted proxy falls back to X-Real-IP",
			remoteAddr: "[::ffff:127.0.0.1]:5000",
			headers: map[string]string{
				"X-Real-IP": "198.51.100.77",
			},
			want: "198.51.100.77",
		},
		{
			name:       "podman 10.88 proxy subnet trusts X-Forwarded-For by default",
			remoteAddr: "10.88.0.5:5000",
			headers: map[string]string{
				"X-Forwarded-For": "203.0.113.88, 10.88.0.1",
			},
			want: "203.0.113.88",
		},
		{
			name:       "podman 10.89 proxy subnet trusts X-Real-IP by default",
			remoteAddr: "10.89.0.12:5000",
			headers: map[string]string{
				"X-Real-IP": "198.51.100.99",
			},
			want: "198.51.100.99",
		},
	}

	trusted, err := e2e.ParseTrustedProxies(e2e.DefaultTrustedProxies())
	if err != nil {
		t.Fatalf("ParseTrustedProxies: %v", err)
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/ws", nil)
			req.RemoteAddr = tc.remoteAddr
			for k, v := range tc.headers {
				req.Header.Set(k, v)
			}
			got := e2e.ResolveRemoteAddr(req, trusted)
			if got != tc.want {
				t.Fatalf("ResolveRemoteAddr() = %q, want %q", got, tc.want)
			}
		})
	}

	untrustedReq := httptest.NewRequest(http.MethodGet, "/ws", nil)
	untrustedReq.RemoteAddr = "203.0.113.5:55555"
	untrustedReq.Header.Set("X-Forwarded-For", "198.51.100.1")
	if peer, bad := e2e.UntrustedProxyHeaderPeer(untrustedReq, trusted); !bad || peer != "203.0.113.5" {
		t.Fatalf("UntrustedProxyHeaderPeer() = (%q, %v), want (203.0.113.5, true)", peer, bad)
	}
	trustedReq := httptest.NewRequest(http.MethodGet, "/ws", nil)
	trustedReq.RemoteAddr = "10.88.0.5:55555"
	trustedReq.Header.Set("X-Forwarded-For", "198.51.100.1")
	if peer, bad := e2e.UntrustedProxyHeaderPeer(trustedReq, trusted); bad {
		t.Fatalf("expected podman 10.88.0.5 to be trusted, got untrusted (%q, %v)", peer, bad)
	}

	// Custom CIDR allows stripping 10.0.0.0/8 downstream hops too; nil trusted ignores all headers.
	customTrusted, err := e2e.ParseTrustedProxies([]string{"172.16.0.0/12", "10.0.0.0/8"})
	if err != nil {
		t.Fatalf("ParseTrustedProxies custom: %v", err)
	}
	reqCustom := httptest.NewRequest(http.MethodGet, "/ws", nil)
	reqCustom.RemoteAddr = "172.18.0.2:55555"
	reqCustom.Header.Set("X-Forwarded-For", "203.0.113.42, 10.0.0.3")
	if got := e2e.ResolveRemoteAddr(reqCustom, customTrusted); got != "203.0.113.42" {
		t.Fatalf("custom trusted ResolveRemoteAddr = %q, want 203.0.113.42", got)
	}
	if got := e2e.ResolveRemoteAddr(reqCustom, nil); got != "172.18.0.2" {
		t.Fatalf("nil trusted ResolveRemoteAddr = %q, want 172.18.0.2", got)
	}
}

func TestPreAuthSlotCapDoesNotBlockAuthenticatedSlots(t *testing.T) {
	cfg := config.Default()
	cfg.Mode = config.ModeStandalone
	cfg.MaxPreAuthConns = 2
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, nil, nil, nil, nil, nil)
	hub.maxClients = 10
	hub.maxClientsPerIP = 4

	if st, _ := hub.reserveConnSlot("203.0.113.1"); st != 0 {
		t.Fatalf("preauth 1 failed: %d", st)
	}
	cAuthed := newClient(hub, nil, "203.0.113.1", nil)
	cAuthed.setAuthenticated(auth.Session{UUID: "u1", Name: "Alex"}) // releases pre-auth slot!

	if st, _ := hub.reserveConnSlot("203.0.113.2"); st != 0 {
		t.Fatalf("preauth 2 failed: %d", st)
	}
	if st, _ := hub.reserveConnSlot("203.0.113.3"); st != 0 {
		t.Fatalf("preauth 3 failed: %d", st)
	}
	// 3rd simultaneous unauthenticated handshake must be rejected at cap=2 while total activeConns=3 < maxClients=10!
	if st, _ := hub.reserveConnSlot("203.0.113.4"); st != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 for 3rd concurrent unauthenticated handshake, got %d", st)
	}

	// Single IP is also capped to maxPreAuthPerIP=3 simultaneous pre-auth handshakes even when maxPreAuthConns & maxClientsPerIP are higher!
	cfg2 := config.Default()
	cfg2.Mode = config.ModeStandalone
	cfg2.MaxPreAuthConns = 32
	hub2 := NewHub(&cfg2, logging.NewLogger("error"), nil, nil, nil, nil, nil, nil)
	hub2.maxClientsPerIP = 16
	for i := 0; i < 3; i++ {
		if st, _ := hub2.reserveConnSlot("198.51.100.77"); st != 0 {
			t.Fatalf("same-IP preauth %d failed: %d", i+1, st)
		}
	}
	if st, _ := hub2.reserveConnSlot("198.51.100.77"); st != http.StatusTooManyRequests {
		t.Fatalf("expected 429 on 4th concurrent pre-auth connection from same IP, got %d", st)
	}
}

func TestHubConnectionLimitsAndPreAuthTimeout(t *testing.T) {
	cfg := config.Default()
	cfg.Mode = config.ModeStandalone
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, nil, nil, nil, nil, nil)
	hub.maxClients = 3
	hub.maxClientsPerIP = 2
	hub.preAuthTimeout = 80 * time.Millisecond

	srv := httptest.NewServer(hub.httpServer.Handler)
	defer srv.Close()
	wsURL := "ws" + srv.URL[len("http"):] + "/ws"

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	// Connect 2 idle clients from same IP (loopback) -> reaches maxClientsPerIP=2.
	c1, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.CloseNow()

	c2, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.CloseNow()

	// 3rd from same IP must fail handshake with HTTP 429.
	_, resp3, err3 := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err3 == nil {
		t.Fatal("expected 3rd connection from same IP to fail")
	}
	if resp3 == nil || resp3.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("expected HTTP 429, got resp=%v err=%v", resp3, err3)
	}

	// Distinct X-Forwarded-For bypasses per-IP limit and takes the 3rd global slot.
	c3, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   http.Header{"X-Forwarded-For": []string{"203.0.113.10"}},
	})
	if err != nil {
		t.Fatalf("dial c3 distinct IP: %v", err)
	}
	defer c3.CloseNow()

	// 4th connection with another IP hits global maxClients=3 -> HTTP 503.
	_, resp4, err4 := websocket.Dial(ctx, wsURL, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   http.Header{"X-Forwarded-For": []string{"203.0.113.11"}},
	})
	if err4 == nil {
		t.Fatal("expected 4th connection to hit global limit")
	}
	if resp4 == nil || resp4.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("expected HTTP 503, got resp=%v err=%v", resp4, err4)
	}

	// Wait for preAuthTimeout (80ms) to evict idle unauthenticated c1..c3 and release slots.
	_, _, readErr := c1.Read(ctx)
	if readErr == nil {
		t.Fatal("expected c1 to be closed after preAuthTimeout")
	}

	// Once evicted, slot should be freed cleanly (poll briefly until releaseConnSlot finishes).
	deadline := time.Now().Add(time.Second)
	for {
		c4, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
		if err == nil {
			_ = c4.Close(websocket.StatusNormalClosure, "done")
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("expected connection slot to be freed after pre-auth eviction: %v", err)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func TestBuildSnapshotBatchesRespectsByteAndCountLimits(t *testing.T) {
	empty := buildSnapshotBatches(nil, 512, 512*1024)
	if len(empty) != 1 || len(empty[0]) != 0 {
		t.Fatalf("expected single empty batch, got %+v", empty)
	}

	const validUUID = "11111111-1111-1111-1111-111111111111"
	layers := make([]storage.StoredLayer, 5)
	for i := range layers {
		layers[i] = storage.StoredLayer{
			DrawingID:  int64(i + 1),
			Seq:        int64(i + 1),
			AuthorUUID: validUUID,
			AuthorName: "Alex",
			Width:      16,
			Height:     16,
			Texels:     make([]byte, 200),
		}
	}

	// Each layer est = 96 + 200 = 296 bytes. With maxBytes=650, max 2 layers fit per batch -> 3 batches (2, 2, 1).
	batches := buildSnapshotBatches(layers, 100, 650)
	if len(batches) != 3 {
		t.Fatalf("expected 3 byte-capped batches, got %d", len(batches))
	}
	if len(batches[0]) != 2 || len(batches[1]) != 2 || len(batches[2]) != 1 {
		t.Fatalf("unexpected batch sizes: %d, %d, %d", len(batches[0]), len(batches[1]), len(batches[2]))
	}

	// Huge single layer exceeding maxBytes still emits without hanging or splitting.
	huge := []storage.StoredLayer{
		{
			DrawingID:  99,
			Seq:        99,
			AuthorUUID: validUUID,
			Texels:     make([]byte, 4096),
		},
		{
			DrawingID:  100,
			Seq:        100,
			AuthorUUID: validUUID,
			Texels:     make([]byte, 4096),
		},
	}
	hugeBatches := buildSnapshotBatches(huge, 10, 500)
	if len(hugeBatches) != 2 || len(hugeBatches[0]) != 1 || len(hugeBatches[1]) != 1 {
		t.Fatalf("expected 2 single-layer batches for oversized entries, got %+v", hugeBatches)
	}
	_ = protocol.WireLayer{}
}

func TestHandshakeGuardsDuplicateHelloAndAuthAttempts(t *testing.T) {
	cfg := config.Default()
	cfg.Mode = config.ModeStandalone
	tmp := t.TempDir()
	wl, err := auth.NewWhitelistStore(filepath.Join(tmp, "whitelist.json"))
	if err != nil {
		t.Fatalf("NewWhitelistStore: %v", err)
	}
	sessions := auth.NewSessionStore(time.Minute, time.Hour)
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, wl, nil, sessions, nil, nil)

	srv := httptest.NewServer(hub.httpServer.Handler)
	defer srv.Close()
	wsURL := "ws" + srv.URL[len("http"):] + "/ws"

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	var helloBuf bytes.Buffer
	_ = binary.Write(&helloBuf, binary.BigEndian, uint16(len("0.1.0")))
	helloBuf.WriteString("0.1.0")
	_ = binary.Write(&helloBuf, binary.BigEndian, protocol.ProtocolMinVersion)
	_ = binary.Write(&helloBuf, binary.BigEndian, protocol.ProtocolVersion)
	helloFrame := protocol.EncodeFrame(protocol.MsgHello, 1, helloBuf.Bytes())

	// 0. Plaintext Hello before E2EInit must be rejected immediately.
	cPlain, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial cPlain: %v", err)
	}
	if err := cPlain.Write(ctx, websocket.MessageBinary, helloFrame); err != nil {
		t.Fatalf("write plain hello: %v", err)
	}
	_, pErrBytes, err := cPlain.Read(ctx)
	if err != nil {
		t.Fatalf("read plain hello error: %v", err)
	}
	if f, err := protocol.DecodeFrame(pErrBytes); err != nil || f.Type != protocol.MsgError {
		t.Fatalf("expected MsgError on plaintext Hello before E2E, got %+v err=%v", f, err)
	}
	_ = cPlain.CloseNow()

	handshakeE2E := func(conn *websocket.Conn) *e2e.Session {
		ci, _ := e2e.NewClientInitiator("")
		var initBuf bytes.Buffer
		initBuf.Write(ci.ClientEcdhPub)
		initBuf.Write(ci.ClientRandom)
		_ = binary.Write(&initBuf, binary.BigEndian, uint16(0))
		_ = binary.Write(&initBuf, binary.BigEndian, protocol.ProtocolMinVersion)
		_ = binary.Write(&initBuf, binary.BigEndian, protocol.ProtocolVersion)
		if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeFrame(protocol.MsgE2EInit, 1, initBuf.Bytes())); err != nil {
			t.Fatalf("write E2EInit: %v", err)
		}
		_, respBytes, err := conn.Read(ctx)
		if err != nil {
			t.Fatalf("read E2EResponse: %v", err)
		}
		rf, err := protocol.DecodeFrame(respBytes)
		if err != nil || rf.Type != protocol.MsgE2EResponse {
			t.Fatalf("expected MsgE2EResponse, got %+v err=%v", rf, err)
		}
		sess, err := ci.Complete(rf.Payload[0:32], rf.Payload[32:64], rf.Payload[64:80], rf.Payload[80:144], rf.Version)
		if err != nil {
			t.Fatalf("ci.Complete: %v", err)
		}
		return sess
	}
	writeEnc := func(conn *websocket.Conn, sess *e2e.Session, frame []byte) {
		seq, ct, err := sess.Seal(frame)
		if err != nil {
			t.Fatalf("sess.Seal: %v", err)
		}
		if err := conn.Write(ctx, websocket.MessageBinary, protocol.EncodeEncrypted(0, seq, ct)); err != nil {
			t.Fatalf("write encrypted: %v", err)
		}
	}
	readEnc := func(conn *websocket.Conn, sess *e2e.Session) protocol.Frame {
		_, data, err := conn.Read(ctx)
		if err != nil {
			t.Fatalf("read encrypted: %v", err)
		}
		outer, err := protocol.DecodeFrame(data)
		if err != nil || outer.Type != protocol.MsgEncrypted {
			t.Fatalf("expected MsgEncrypted, got %+v err=%v", outer, err)
		}
		enc, err := protocol.DecodeEncrypted(outer.Payload)
		if err != nil {
			t.Fatalf("DecodeEncrypted: %v", err)
		}
		pt, err := sess.Open(enc.Seq, enc.Ciphertext)
		if err != nil {
			t.Fatalf("sess.Open: %v", err)
		}
		f, err := protocol.DecodeFrame(pt)
		if err != nil {
			t.Fatalf("DecodeFrame inner: %v", err)
		}
		return f
	}

	// 1. Duplicate Hello must be rejected and close the socket.
	c1, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.CloseNow()
	s1 := handshakeE2E(c1)

	writeEnc(c1, s1, helloFrame)
	if f := readEnc(c1, s1); f.Type != protocol.MsgAuthChallenge {
		t.Fatalf("expected MsgAuthChallenge, got %+v", f)
	}
	writeEnc(c1, s1, helloFrame)
	if f := readEnc(c1, s1); f.Type != protocol.MsgError {
		t.Fatalf("expected MsgError on duplicate Hello, got %+v", f)
	}
	if _, _, readErr := c1.Read(ctx); readErr == nil {
		t.Fatal("expected connection to close after duplicate Hello")
	}

	// 1b. Plaintext frame injected after E2E handshake must be rejected (downgrade protection).
	cDown, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial cDown: %v", err)
	}
	defer cDown.CloseNow()
	sDown := handshakeE2E(cDown)
	_ = cDown.Write(ctx, websocket.MessageBinary, helloFrame)
	if f := readEnc(cDown, sDown); f.Type != protocol.MsgError {
		t.Fatalf("expected encrypted MsgError on plaintext injection, got %+v", f)
	}
	if _, _, readErr := cDown.Read(ctx); readErr == nil {
		t.Fatal("expected connection to close on plaintext injection after E2E")
	}

	// 2. Repeated invalid token auth attempts must close after maxAuthAttemptsPerConn.
	c2, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.CloseNow()
	s2 := handshakeE2E(c2)

	writeEnc(c2, s2, helloFrame)
	_ = readEnc(c2, s2)

	var badAuth bytes.Buffer
	badAuth.WriteByte(protocol.AuthModeToken)
	badAuth.Write(make([]byte, 16)) // zero UUID (not in whitelist)
	_ = binary.Write(&badAuth, binary.BigEndian, uint16(3))
	badAuth.WriteString("tok")
	authFrame := protocol.EncodeFrame(protocol.MsgAuth, 2, badAuth.Bytes())

	for i := 0; i <= maxAuthAttemptsPerConn; i++ {
		seq, ct, err := s2.Seal(authFrame)
		if err != nil {
			t.Fatalf("seal bad auth: %v", err)
		}
		if err := c2.Write(ctx, websocket.MessageBinary, protocol.EncodeEncrypted(0, seq, ct)); err != nil {
			break
		}
		_, resp, err := c2.Read(ctx)
		if err != nil {
			break
		}
		outer, err := protocol.DecodeFrame(resp)
		if err != nil || outer.Type != protocol.MsgEncrypted {
			t.Fatalf("expected MsgEncrypted error attempt %d, got %+v err=%v", i, outer, err)
		}
		enc, _ := protocol.DecodeEncrypted(outer.Payload)
		pt, err := s2.Open(enc.Seq, enc.Ciphertext)
		if err != nil {
			t.Fatalf("open error attempt %d: %v", i, err)
		}
		if f, decErr := protocol.DecodeFrame(pt); decErr != nil || f.Type != protocol.MsgError {
			t.Fatalf("expected MsgError on bad auth attempt %d, got %+v err=%v", i, f, decErr)
		}
	}
	if _, _, err := c2.Read(ctx); err == nil {
		t.Fatal("expected connection to close after excessive failed auth attempts")
	}

	// 3. Outer MsgEncrypted header tampering (non-zero Flags/ReqID) must disconnect cleanly & Transcript serverId binds handshake.
	cHdr, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial cHdr: %v", err)
	}
	defer cHdr.CloseNow()
	sHdr := handshakeE2E(cHdr)

	writeEnc(cHdr, sHdr, helloFrame)
	chResp := readEnc(cHdr, sHdr)
	if chResp.Type != protocol.MsgAuthChallenge {
		t.Fatalf("expected MsgAuthChallenge, got %+v", chResp)
	}
	// Challenge ServerID matches locally derived MojangServerID from E2E transcript!
	rd := bytes.NewReader(chResp.Payload)
	var sidLen uint16
	_ = binary.Read(rd, binary.BigEndian, &sidLen)
	sidBytes := make([]byte, sidLen)
	_, _ = rd.Read(sidBytes)
	if string(sidBytes) != sHdr.MojangServerID() {
		t.Fatalf("challenge ServerID %q != transcript MojangServerID %q", string(sidBytes), sHdr.MojangServerID())
	}

	seqBad, ctBad, _ := sHdr.Seal(helloFrame)
	encBad := protocol.EncodeEncrypted(77, seqBad, ctBad) // Non-zero RequestID in outer wrapper
	_ = cHdr.Write(ctx, websocket.MessageBinary, encBad)
	if f := readEnc(cHdr, sHdr); f.Type != protocol.MsgError {
		t.Fatalf("expected MsgError on tampered outer Encrypted header, got %+v", f)
	}
	if _, _, err := cHdr.Read(ctx); err == nil {
		t.Fatal("expected socket close on tampered outer Encrypted header")
	}
}

func TestHubIPv6Slash64PerIPLimit(t *testing.T) {
	cfg := config.Default()
	cfg.Mode = config.ModeStandalone
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, nil, nil, nil, nil, nil)
	hub.maxClients = 10
	hub.maxClientsPerIP = 2
	if st, _ := hub.reserveConnSlot("2001:db8:aaaa:bbbb::1"); st != 0 {
		t.Fatalf("slot 1 failed: %d", st)
	}
	if st, _ := hub.reserveConnSlot("2001:db8:aaaa:bbbb::2"); st != 0 {
		t.Fatalf("slot 2 failed: %d", st)
	}
	if st, _ := hub.reserveConnSlot("2001:db8:aaaa:bbbb:1234::9"); st != http.StatusTooManyRequests {
		t.Fatalf("expected 429 for 3rd conn from same IPv6 /64 prefix, got %d", st)
	}
}

func TestProtocolVersionNegotiationV5V6V7AndDowngradeReject(t *testing.T) {
	cfg := config.Default()
	cfg.Mode = config.ModeStandalone
	cfg.DataDir = t.TempDir()
	cfg.WhitelistPath = filepath.Join(cfg.DataDir, "whitelist.json")
	cfg.AdminsPath = filepath.Join(cfg.DataDir, "admins.json")
	cfg.MirrorsPath = filepath.Join(cfg.DataDir, "mirrors.json")

	id, _ := e2e.GenerateEphemeralIdentity()
	wl, _ := auth.NewWhitelistStore(cfg.WhitelistPath)
	sessions := auth.NewSessionStore(time.Minute, time.Hour)
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, wl, nil, sessions, nil, nil)
	hub.SetIdentity(id)
	srv := httptest.NewServer(hub.httpServer.Handler)
	defer srv.Close()
	wsURL := "ws" + srv.URL[len("http"):] + "/ws"

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	// 1. Legacy v5 client connects to [5..6] server -> negotiates v5 cleanly!
	c5, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial v5: %v", err)
	}
	ci5, _ := e2e.NewClientInitiatorWithVersions("", 5, 5)
	var init5 bytes.Buffer
	init5.Write(ci5.ClientEcdhPub)
	init5.Write(ci5.ClientRandom)
	_ = binary.Write(&init5, binary.BigEndian, uint16(0))
	_ = c5.Write(ctx, websocket.MessageBinary, protocol.EncodeFrameVersion(5, protocol.MsgE2EInit, 1, init5.Bytes()))
	_, rawResp5, err := c5.Read(ctx)
	if err != nil {
		t.Fatalf("read v5 E2EResponse: %v", err)
	}
	rf5, _ := protocol.DecodeFrame(rawResp5)
	if rf5.Version != 5 || len(rf5.Payload) != 32+32+16+64 {
		t.Fatalf("expected v5 144-byte E2EResponse, got ver=%d len=%d", rf5.Version, len(rf5.Payload))
	}
	sess5, err := ci5.Complete(rf5.Payload[0:32], rf5.Payload[32:64], rf5.Payload[64:80], rf5.Payload[80:144], rf5.Version)
	if err != nil {
		t.Fatalf("ci5.Complete: %v", err)
	}
	sess5.SetOuterProtoVersion(5)
	var h5 bytes.Buffer
	_ = binary.Write(&h5, binary.BigEndian, uint16(5))
	h5.WriteString("0.4.0")
	seq5, ct5, _ := sess5.Seal(protocol.EncodeFrameVersion(5, protocol.MsgHello, 1, h5.Bytes()))
	_ = c5.Write(ctx, websocket.MessageBinary, protocol.EncodeEncryptedVersion(5, 0, seq5, ct5))
	_, encCh5, err := c5.Read(ctx)
	if err != nil {
		t.Fatalf("read v5 AuthChallenge: %v", err)
	}
	fOut5, _ := protocol.DecodeFrame(encCh5)
	eOut5, _ := protocol.DecodeEncrypted(fOut5.Payload)
	ptCh5, err := sess5.OpenWithHeader(fOut5.Version, fOut5.Type, fOut5.Flags, fOut5.RequestID, eOut5.Seq, eOut5.Ciphertext)
	if err != nil {
		t.Fatalf("open v5 AuthChallenge: %v", err)
	}
	ch5, _ := protocol.DecodeFrame(ptCh5)
	if fOut5.Version != 5 || ch5.Version != 5 || ch5.Type != protocol.MsgAuthChallenge {
		t.Fatalf("expected negotiated v5 AuthChallenge, outer=%d inner=%+v", fOut5.Version, ch5)
	}
	_ = c5.CloseNow()

	// 2. Simulated future v7 client (range [6..7] + extension trailing bytes) -> negotiates down to v6!
	c7, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial v7: %v", err)
	}
	ci7, _ := e2e.NewClientInitiator("")
	var init7 bytes.Buffer
	init7.Write(ci7.ClientEcdhPub)
	init7.Write(ci7.ClientRandom)
	_ = binary.Write(&init7, binary.BigEndian, uint16(0))
	_ = binary.Write(&init7, binary.BigEndian, uint16(6))
	_ = binary.Write(&init7, binary.BigEndian, uint16(7))
	init7.Write([]byte{0xDE, 0xAD}) // future extension bytes
	_ = c7.Write(ctx, websocket.MessageBinary, protocol.EncodeFrameVersion(7, protocol.MsgE2EInit, 1, init7.Bytes()))
	_, rawResp7, err := c7.Read(ctx)
	if err != nil {
		t.Fatalf("read v7 E2EResponse: %v", err)
	}
	rf7, _ := protocol.DecodeFrame(rawResp7)
	if rf7.Version != 6 || len(rf7.Payload) != 32+32+16+64+6 {
		t.Fatalf("expected v6 negotiated E2EResponse for [6..7], got ver=%d len=%d", rf7.Version, len(rf7.Payload))
	}
	sel7 := binary.BigEndian.Uint16(rf7.Payload[144:146])
	if sel7 != 6 {
		t.Fatalf("expected selectedVersion=6, got %d", sel7)
	}
	_ = c7.CloseNow()

	// 3. Disjoint future range [7..8] rejected cleanly.
	cBad, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial cBad: %v", err)
	}
	var initBad bytes.Buffer
	initBad.Write(ci7.ClientEcdhPub)
	initBad.Write(ci7.ClientRandom)
	_ = binary.Write(&initBad, binary.BigEndian, uint16(0))
	_ = binary.Write(&initBad, binary.BigEndian, uint16(7))
	_ = binary.Write(&initBad, binary.BigEndian, uint16(8))
	_ = cBad.Write(ctx, websocket.MessageBinary, protocol.EncodeFrameVersion(8, protocol.MsgE2EInit, 1, initBad.Bytes()))
	_, rawErrBad, err := cBad.Read(ctx)
	if err != nil {
		t.Fatalf("read disjoint error: %v", err)
	}
	fErrBad, _ := protocol.DecodeFrame(rawErrBad)
	if fErrBad.Type != protocol.MsgError || !strings.Contains(string(fErrBad.Payload), "unsupported protocol range") {
		t.Fatalf("expected ErrBadProtocol on disjoint range, got %+v (%q)", fErrBad, string(fErrBad.Payload))
	}
	_ = cBad.CloseNow()

	// 4. Downgrade mismatch between E2EInit [5..6] and encrypted Hello [5..5] rejected cleanly.
	cDowngrade, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial cDowngrade: %v", err)
	}
	defer cDowngrade.CloseNow()
	ciD, _ := e2e.NewClientInitiator("")
	_ = cDowngrade.Write(ctx, websocket.MessageBinary, protocol.EncodeE2EInit(1, protocol.E2EInitMsg{
		ClientEcdhPub: [32]byte(ciD.ClientEcdhPub), ClientRandom: [16]byte(ciD.ClientRandom),
		MinVersion: 5, MaxVersion: 6,
	}))
	_, rawRespD, _ := cDowngrade.Read(ctx)
	rfD, _ := protocol.DecodeFrame(rawRespD)
	sessD, _ := ciD.Complete(rfD.Payload[0:32], rfD.Payload[32:64], rfD.Payload[64:80], rfD.Payload[80:144], rfD.Version)
	var badHello bytes.Buffer
	_ = binary.Write(&badHello, binary.BigEndian, uint16(5))
	badHello.WriteString("0.4.1")
	_ = binary.Write(&badHello, binary.BigEndian, uint16(5))
	_ = binary.Write(&badHello, binary.BigEndian, uint16(5)) // mismatched vs [5..6]!
	seqD, ctD, _ := sessD.SealWithHeader(6, protocol.MsgEncrypted, 0, 0, protocol.EncodeFrameVersion(6, protocol.MsgHello, 1, badHello.Bytes()))
	_ = cDowngrade.Write(ctx, websocket.MessageBinary, protocol.EncodeEncryptedVersion(6, 0, seqD, ctD))
	_, encErrD, err := cDowngrade.Read(ctx)
	if err != nil {
		t.Fatalf("read downgrade error: %v", err)
	}
	fOutD, _ := protocol.DecodeFrame(encErrD)
	eOutD, _ := protocol.DecodeEncrypted(fOutD.Payload)
	ptErrD, _ := sessD.OpenWithHeader(fOutD.Version, fOutD.Type, fOutD.Flags, fOutD.RequestID, eOutD.Seq, eOutD.Ciphertext)
	fInD, _ := protocol.DecodeFrame(ptErrD)
	if fInD.Type != protocol.MsgError || !strings.Contains(string(fInD.Payload), "protocol range mismatch") {
		t.Fatalf("expected downgrade range mismatch error, got %+v (%q)", fInD, string(fInD.Payload))
	}

	// 5. Simulated MITM relay stripping E2EInit v6 [5..6] -> v5 [5..5]:
	// server signs (5,5,5) while genuine client verifies (5,6,5) -> Ed25519 signature check MUST fail!
	cStrip, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial cStrip: %v", err)
	}
	defer cStrip.CloseNow()
	ciReal, _ := e2e.NewClientInitiator("") // supports [5..6]
	var strippedInit bytes.Buffer
	strippedInit.Write(ciReal.ClientEcdhPub)
	strippedInit.Write(ciReal.ClientRandom)
	_ = binary.Write(&strippedInit, binary.BigEndian, uint16(0))
	if err := cStrip.Write(ctx, websocket.MessageBinary, protocol.EncodeFrameVersion(5, protocol.MsgE2EInit, 1, strippedInit.Bytes())); err != nil {
		t.Fatalf("write stripped E2EInit: %v", err)
	}
	_, rawStripResp, err := cStrip.Read(ctx)
	if err != nil {
		t.Fatalf("read stripped E2EResponse: %v", err)
	}
	rfStrip, _ := protocol.DecodeFrame(rawStripResp)
	if _, err := ciReal.Complete(rfStrip.Payload[0:32], rfStrip.Payload[32:64], rfStrip.Payload[64:80], rfStrip.Payload[80:144], rfStrip.Version); err == nil {
		t.Fatal("expected relay v6->v5 downgrade strip to fail Ed25519 signature verification")
	}
}

func TestSnapshotByteCapAndBroadcastUpdatePushSplit(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	cfg := config.Default()
	cfg.MaxMessageBytes = 8192
	cfg.MaxSnapshotsPerMessage = 512
	cfg.MaxSnapshotBytesPerSubscribe = 350 // cap strictly after 1-2 layers

	st, err := storage.Open(ctx, filepath.Join(t.TempDir(), "snapcap.db"))
	if err != nil {
		t.Fatalf("storage.Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, storage.WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 1,
		MatchThreshold: 10, MismatchThreshold: 100, TrustedWriter: true,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	raw := make([]byte, 16*16*4)
	for i := 0; i < len(raw); i += 4 {
		raw[i], raw[i+3] = 255, 255
	}
	var zb bytes.Buffer
	zw := zlib.NewWriter(&zb)
	_, _ = zw.Write(raw)
	_ = zw.Close()

	// Save 40 layers (chunk (0,0)), so wire size > 40*120 = 4800 bytes >> 350 byte area cap!
	layers := make([]storage.LayerInput, 0, 40)
	for i := 0; i < 40; i++ {
		layers = append(layers, storage.LayerInput{
			BlockX: int32(i), BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: storage.MakeUnitFaceQuadVerts(2), TexelFormat: storage.TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: zb.Bytes(),
		})
	}
	cRes, err := st.CreateDrawing(ctx, storage.CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 64, MaxTexelsPerDrawing: 100000, MaxDrawingsPerPlayer: 10, MaxTexelsPerPlayer: 200000,
		MaxLayersPerFace: 8, MaxLayersPerBlock: 24, MinResolution: 1, MaxResolution: 64,
		Layers: layers,
	})
	if err != nil {
		t.Fatalf("CreateDrawing: %v", err)
	}

	hub := NewHub(&cfg, logging.NewLogger("error"), st, nil, nil, nil, nil, nil)
	cl := newClient(hub, nil, "127.0.0.1", nil)
	cl.world = worldCtxState{active: true, serverID: wctx.ServerID, backendID: wctx.BackendID, dimensionID: wctx.DimensionID}
	cl.sub = chunkSub{active: true, minX: -2, maxX: 5, minZ: -2, maxZ: 2}
	hub.addClient(cl)

	// 1. BroadcastDrawing must split 40 layers into multiple frames each <= MaxMessageBytes - 1024!
	hub.BroadcastDrawing(wctx.ServerID, wctx.BackendID, wctx.DimensionID, cRes.StoredLayers)
	var pushedFrames int
	var pushedLayersTotal int
drainBroadcast:
	for {
		select {
		case item := <-cl.sendCh:
			pushedFrames++
			if len(item.frame) > int(cfg.MaxMessageBytes)-1024 {
				t.Fatalf("UpdatePush frame exceeded safe limit: %d > %d", len(item.frame), int(cfg.MaxMessageBytes)-1024)
			}
			f, _ := protocol.DecodeFrame(item.frame)
			if f.Type == protocol.MsgUpdatePush {
				cnt := binary.BigEndian.Uint32(f.Payload[0:4])
				pushedLayersTotal += int(cnt)
			}
		default:
			break drainBroadcast
		}
	}
	if pushedFrames < 2 || pushedLayersTotal != 40 {
		t.Fatalf("expected split UpdatePush (>=2 frames, 40 layers), got frames=%d layers=%d", pushedFrames, pushedLayersTotal)
	}

	// 2. sendSnapshotBatches truncates cleanly at MaxSnapshotBytesPerSubscribe + appends ErrLimitExceeded.
	cl.sendSnapshotBatches(ctx, 99, cRes.StoredLayers, false)
	var snapCount, snapLayers, errCount int
drainSnap:
	for {
		select {
		case item := <-cl.sendCh:
			f, _ := protocol.DecodeFrame(item.frame)
			switch f.Type {
			case protocol.MsgSnapshot:
				snapCount++
				snapLayers += int(binary.BigEndian.Uint32(f.Payload[4:8]))
			case protocol.MsgError:
				errCount++
			}
		default:
			break drainSnap
		}
	}
	if snapCount == 0 || snapLayers >= 40 || errCount != 1 {
		t.Fatalf("expected truncated snapshot (<40 layers) + 1 ErrLimitExceeded, got batches=%d layers=%d errs=%d",
			snapCount, snapLayers, errCount)
	}
}

func TestBroadcastAlignmentBoundedAckAndFrameGuards(t *testing.T) {
	dir := t.TempDir()
	cfg := config.Default()
	cfg.MaxMessageBytes = 4096 // safe outbound ack cap = 2048

	mr, err := mirrors.NewStore(filepath.Join(dir, "mirrors.json"))
	if err != nil {
		t.Fatalf("mirrors.NewStore: %v", err)
	}
	if _, err := mr.Add("pepeland", []string{"mc.pepeland.net:25565"}); err != nil {
		t.Fatalf("mirrors.Add: %v", err)
	}
	wl, err := auth.NewWhitelistStore(filepath.Join(dir, "whitelist.json"))
	if err != nil {
		t.Fatalf("whitelist.NewStore: %v", err)
	}
	sess := auth.NewSessionStore(30*time.Minute, 12*time.Hour)
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, wl, nil, sess, mr, nil)

	cl := newClient(hub, nil, "127.0.0.1", nil)
	cl.world = worldCtxState{
		active: true, serverID: 1, backendID: 1, dimensionID: "minecraft:overworld",
		normalizedAddr: "mc.pepeland.net:25565",
	}
	cl.sub = chunkSub{active: true, minX: 0, maxX: 0, minZ: 0, maxZ: 0}
	hub.addClient(cl)

	// 1. BroadcastDrawing & BroadcastEdit stay index-aligned if leading stored layer fails toWireLayer.
	mixed := []storage.StoredLayer{
		{DrawingID: 10, AuthorUUID: "not-a-uuid", BlockX: 0, BlockZ: 0, ChunkX: 0, ChunkZ: 0, Width: 16, Height: 16},
		{DrawingID: 10, AuthorUUID: "11111111-1111-1111-1111-111111111111", BlockX: 1, BlockZ: 1, ChunkX: 0, ChunkZ: 0, Width: 16, Height: 16},
	}
	hub.BroadcastDrawing(1, 1, "minecraft:overworld", mixed)
	select {
	case item := <-cl.sendCh:
		f, _ := protocol.DecodeFrame(item.frame)
		if f.Type != protocol.MsgUpdatePush || binary.BigEndian.Uint32(f.Payload[0:4]) != 1 {
			t.Fatalf("expected 1 UpdatePush layer after skipped malformed UUID layer, got %+v", f)
		}
	default:
		t.Fatal("expected UpdatePush in sendCh after BroadcastDrawing")
	}

	hub.BroadcastEdit(1, 1, "minecraft:overworld", 10, mixed)
	var gotDelete, gotUpdate bool
	for i := 0; i < 2; i++ {
		select {
		case item := <-cl.sendCh:
			f, _ := protocol.DecodeFrame(item.frame)
			if f.Type == protocol.MsgDeletePush {
				gotDelete = true
			} else if f.Type == protocol.MsgUpdatePush {
				gotUpdate = true
			}
		default:
		}
	}
	if !gotDelete || !gotUpdate {
		t.Fatalf("expected DeletePush + aligned UpdatePush from BroadcastEdit (del=%v upd=%v)", gotDelete, gotUpdate)
	}

	// 2. Oversized admin ack returns ErrLimitExceeded cleanly instead of enqueuing > safe tunnel frame.
	cl.enqueueBoundedAck(77, "mirror list", make([]byte, 3000))
	select {
	case item := <-cl.sendCh:
		f, _ := protocol.DecodeFrame(item.frame)
		if f.Type != protocol.MsgError || binary.BigEndian.Uint16(f.Payload[0:2]) != protocol.ErrLimitExceeded {
			t.Fatalf("expected ErrLimitExceeded for oversized ack frame, got %+v", f)
		}
	default:
		t.Fatal("expected ErrLimitExceeded in sendCh")
	}

	// 3. handleRestore resets context cleanly if the player's mirror was removed.
	if _, err := mr.Remove("pepeland", nil, true); err != nil {
		t.Fatalf("mirrors.Remove: %v", err)
	}
	cl.handleRestore(context.Background(), protocol.Frame{
		Version:   protocol.ProtocolVersion,
		Type:      protocol.MsgRestore,
		RequestID: 88,
		Payload:   []byte{protocol.RestoreActionList, 0, 0, 0, 0, 0, 0, 0, 0},
	})
	select {
	case item := <-cl.sendCh:
		f, _ := protocol.DecodeFrame(item.frame)
		if f.Type != protocol.MsgError || binary.BigEndian.Uint16(f.Payload[0:2]) != protocol.ErrUnknownServer {
			t.Fatalf("expected ErrUnknownServer in handleRestore after mirror removal, got %+v", f)
		}
	default:
		t.Fatal("expected ErrUnknownServer from handleRestore")
	}

	// 4. handleFrame stops immediately (returns false) on strict username violation in MsgAuth.
	authClient := newClient(hub, nil, "127.0.0.1", nil)
	authClient.helloDone = true
	authPayload := bytes.NewBuffer(nil)
	authPayload.WriteByte(protocol.AuthModeMojang)
	_ = binary.Write(authPayload, binary.BigEndian, uint16(len("bad user!")))
	authPayload.WriteString("bad user!")
	if cont := authClient.handleFrame(context.Background(), protocol.Frame{
		Version: protocol.ProtocolVersion, Type: protocol.MsgAuth, RequestID: 99, Payload: authPayload.Bytes(),
	}); cont {
		t.Fatal("expected handleFrame to return false and close connection on invalid Mojang username")
	}
	select {
	case item := <-authClient.sendCh:
		f, _ := protocol.DecodeFrame(item.frame)
		if f.Type != protocol.MsgError || binary.BigEndian.Uint16(f.Payload[0:2]) != protocol.ErrBadProtocol {
			t.Fatalf("expected ErrBadProtocol close frame, got %+v", f)
		}
	default:
		t.Fatal("expected close error frame on invalid username")
	}
}

type shutdownDummyConn struct{}

func (shutdownDummyConn) ReadFrame(ctx context.Context) ([]byte, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func (shutdownDummyConn) WriteFrame(context.Context, []byte) error { return nil }

func (shutdownDummyConn) Close(websocket.StatusCode, string) error { return nil }

func (shutdownDummyConn) CloseNow() error { return nil }

func TestHubShutdownRejectsLateWorkerWithoutWaitGroupRace(t *testing.T) {
	cfg := config.Default()
	hub := NewHub(&cfg, logging.NewLogger("error"), nil, nil, nil, nil, nil, nil)

	if err := hub.Shutdown(context.Background()); err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	if status, _ := hub.reserveConnSlot("127.0.0.1"); status == 0 {
		t.Fatal("expected reserveConnSlot to reject new connection after Shutdown")
	}
	// Even calling registerClientWorker directly after Shutdown must return false cleanly without WaitGroup panic.
	cl := newClient(hub, shutdownDummyConn{}, "127.0.0.1", nil)
	if hub.registerClientWorker(cl) {
		hub.clientWG.Done()
		hub.removeClient(cl)
		t.Fatal("expected registerClientWorker to return false after Shutdown")
	}
}
