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

	// 1. Duplicate Hello must be rejected and close the socket.
	c1, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.CloseNow()

	if err := c1.Write(ctx, websocket.MessageBinary, helloFrame); err != nil {
		t.Fatalf("write hello 1: %v", err)
	}
	_, chBytes, err := c1.Read(ctx)
	if err != nil {
		t.Fatalf("read challenge: %v", err)
	}
	if f, err := protocol.DecodeFrame(chBytes); err != nil || f.Type != protocol.MsgAuthChallenge {
		t.Fatalf("expected MsgAuthChallenge, got %+v err=%v", f, err)
	}

	if err := c1.Write(ctx, websocket.MessageBinary, helloFrame); err != nil {
		t.Fatalf("write hello 2: %v", err)
	}
	_, errBytes, err := c1.Read(ctx)
	if err != nil {
		t.Fatalf("read dup hello error: %v", err)
	}
	if f, err := protocol.DecodeFrame(errBytes); err != nil || f.Type != protocol.MsgError {
		t.Fatalf("expected MsgError on duplicate Hello, got %+v err=%v", f, err)
	}
	if _, _, readErr := c1.Read(ctx); readErr == nil {
		t.Fatal("expected connection to close after duplicate Hello")
	}

	// 2. Repeated invalid token auth attempts must close after maxAuthAttemptsPerConn.
	c2, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.CloseNow()

	if err := c2.Write(ctx, websocket.MessageBinary, helloFrame); err != nil {
		t.Fatalf("write hello c2: %v", err)
	}
	if _, _, err := c2.Read(ctx); err != nil {
		t.Fatalf("read challenge c2: %v", err)
	}

	var badAuth bytes.Buffer
	badAuth.WriteByte(protocol.AuthModeToken)
	badAuth.Write(make([]byte, 16)) // zero UUID (not in whitelist)
	_ = binary.Write(&badAuth, binary.BigEndian, uint16(3))
	badAuth.WriteString("tok")
	authFrame := protocol.EncodeFrame(protocol.MsgAuth, 2, badAuth.Bytes())

	for i := 0; i <= maxAuthAttemptsPerConn; i++ {
		if err := c2.Write(ctx, websocket.MessageBinary, authFrame); err != nil {
			break
		}
		_, resp, err := c2.Read(ctx)
		if err != nil {
			break
		}
		if f, decErr := protocol.DecodeFrame(resp); decErr != nil || f.Type != protocol.MsgError {
			t.Fatalf("expected MsgError on bad auth attempt %d, got %+v err=%v", i, f, decErr)
		}
	}
	if _, _, err := c2.Read(ctx); err == nil {
		t.Fatal("expected connection to close after excessive failed auth attempts")
	}
}
