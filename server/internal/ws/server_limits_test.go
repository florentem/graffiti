package ws

import (
	"bytes"
	"context"
	"encoding/binary"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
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
			name:       "docker private proxy strips downstream proxy hops",
			remoteAddr: "172.18.0.2:55555",
			headers: map[string]string{
				"X-Forwarded-For": "203.0.113.42, 10.0.0.3",
			},
			want: "203.0.113.42",
		},
		{
			name:       "trusted proxy falls back to X-Real-IP",
			remoteAddr: "[::ffff:127.0.0.1]:5000",
			headers: map[string]string{
				"X-Real-IP": "198.51.100.77",
			},
			want: "198.51.100.77",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/ws", nil)
			req.RemoteAddr = tc.remoteAddr
			for k, v := range tc.headers {
				req.Header.Set(k, v)
			}
			got := resolveRemoteAddr(req)
			if got != tc.want {
				t.Fatalf("resolveRemoteAddr() = %q, want %q", got, tc.want)
			}
		})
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
		sess, err := ci.Complete(rf.Payload[0:32], rf.Payload[32:64], rf.Payload[64:80], rf.Payload[80:144])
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
