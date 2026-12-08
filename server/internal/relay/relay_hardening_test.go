package relay

import (
	"context"
	"encoding/binary"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/coder/websocket"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/protocol"
)

func newWhiteboxRelay(t *testing.T, mutateCfg func(*config.Config)) (*Store, *Server, *httptest.Server) {
	t.Helper()
	cfg := config.Default()
	cfg.Mode = config.ModeRelay
	cfg.ListenAddr = "127.0.0.1:0"
	cfg.TrustedProxies = []string{"127.0.0.1/32"}
	cfg.DataDir = t.TempDir()
	cfg.RelayDBPath = filepath.Join(cfg.DataDir, "relay.db")
	if mutateCfg != nil {
		mutateCfg(&cfg)
	}
	st, err := OpenStore(context.Background(), cfg.RelayDBPath)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })

	srv := NewServer(&cfg, logging.NewLogger("error"), st)
	httpSrv := httptest.NewServer(srv.Handler())
	t.Cleanup(httpSrv.Close)
	return st, srv, httpSrv
}

func TestRelayWireUTF8AndCloseReasonCap(t *testing.T) {
	longUTF8 := strings.Repeat("ТестПричиныЗакрытия", 15)
	frame := EncodeCloseStream(7, uint16(websocket.StatusPolicyViolation), longUTF8)
	parsed, err := DecodeTunnelFrame(frame)
	if err != nil {
		t.Fatalf("DecodeTunnelFrame: %v", err)
	}
	code, reason, err := DecodeCloseStream(parsed.Payload)
	if err != nil || code != uint16(websocket.StatusPolicyViolation) {
		t.Fatalf("DecodeCloseStream = (%d, %q, %v)", code, reason, err)
	}
	if len(reason) > 123 || !utf8.ValidString(reason) {
		t.Fatalf("invalid close reason: len=%d validUTF8=%v", len(reason), utf8.ValidString(reason))
	}

	openParsed, err := DecodeTunnelFrame(EncodeOpenStream(9, strings.Repeat("Игрок", 150)))
	if err != nil {
		t.Fatalf("DecodeTunnelFrame open: %v", err)
	}
	addr, err := DecodeOpenStream(openParsed.Payload)
	if err != nil || len(addr) > 512 || !utf8.ValidString(addr) {
		t.Fatalf("invalid open addr: len=%d validUTF8=%v err=%v", len(addr), utf8.ValidString(addr), err)
	}

	metaParsed, err := DecodeTunnelFrame(EncodeMetaUpdate(10, strings.Repeat("Узел", 100)))
	if err != nil {
		t.Fatalf("DecodeTunnelFrame meta: %v", err)
	}
	_, nodeName, err := DecodeMetaUpdate(metaParsed.Payload)
	if err != nil || len(nodeName) > 256 || !utf8.ValidString(nodeName) {
		t.Fatalf("invalid meta nodeName: len=%d validUTF8=%v err=%v", len(nodeName), utf8.ValidString(nodeName), err)
	}
}

func TestSlowBlackholeClientDropAndShutdownAreNonBlocking(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	// Upgrade a real WebSocket where the peer NEVER reads or replies to close handshake (blackhole!).
	acceptedCh := make(chan *websocket.Conn, 1)
	wsSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		acceptedCh <- c
	}))
	defer wsSrv.Close()

	peerConn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(wsSrv.URL, "http"), nil)
	if err != nil {
		t.Fatalf("websocket.Dial: %v", err)
	}
	defer func() { _ = peerConn.CloseNow() }()

	srvConn := <-acceptedCh
	defer func() { _ = srvConn.CloseNow() }()

	_, srv, _ := newWhiteboxRelay(t, nil)
	ts := newTunnelSession(srv, srvConn, NodeRecord{NodeID: "n1", Code: "ABCDEF"}, func() {})
	srv.mu.Lock()
	srv.tunnelsByNode["n1"] = ts
	srv.mu.Unlock()

	rs := newRoomStream(srv, ts, 42)
	_, _ = ts.attachStream(rs, "198.51.100.1", 4)
	rs.setConn(srvConn)

	// Fill rs.sendCh so next enqueueData hits "slow client dropped" and invokes rs.closeNow().
	rs.outMu.Lock()
	rs.nodeCredits = clientSendQueueSize + 5
	rs.outMu.Unlock()
	for i := 0; i < clientSendQueueSize; i++ {
		rs.enqueueData([]byte{1, 2, 3})
	}

	start := time.Now()
	rs.enqueueData([]byte{4, 5, 6})
	elapsed := time.Since(start)
	if elapsed > 300*time.Millisecond {
		t.Fatalf("enqueueData slow-client drop blocked for %v (expected non-blocking CloseNow)", elapsed)
	}
	if !rs.closeReported.Load() {
		t.Fatal("expected closeReported=true after slow drop enqueue")
	}

	// Shutdown with active tunnel & blackholed peer must complete well below 500ms too.
	shutStart := time.Now()
	sCtx, sCancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer sCancel()
	if err := srv.Shutdown(sCtx); err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	if time.Since(shutStart) > 500*time.Millisecond {
		t.Fatalf("Server.Shutdown blocked for %v on blackholed socket", time.Since(shutStart))
	}
}

func TestRejectSemNotStalledByBlackholedPeers(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	_, _, httpSrv := newWhiteboxRelay(t, nil)
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	// Saturate 32 blackholed WS connections simultaneously (each triggers rejectWithProtocolError and stops reading!).
	conns := make([]*websocket.Conn, 0, 32)
	var wg sync.WaitGroup
	var mu sync.Mutex
	for i := 0; i < 32; i++ {
		idx := i
		wg.Add(1)
		go func() {
			defer wg.Done()
			hdr := http.Header{}
			hdr.Set("X-Forwarded-For", "198.51.100."+string(rune('1'+idx%9))+string(rune('0'+idx/9)))
			c, _, err := websocket.Dial(ctx, wsURL+"/ws/room/ZZZZZZ", &websocket.DialOptions{
				Subprotocols: []string{"graffiti.v1"},
				HTTPHeader:   hdr,
			})
			if err == nil {
				mu.Lock()
				conns = append(conns, c)
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	defer func() {
		for _, c := range conns {
			_ = c.CloseNow()
		}
	}()

	// A 33rd honest user hitting an unknown room code must NOT wait 5-10s or receive 503 relay busy!
	start := time.Now()
	hdr := http.Header{}
	hdr.Set("X-Forwarded-For", "203.0.113.99")
	honest, resp, err := websocket.Dial(ctx, wsURL+"/ws/room/YYYYYY", &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   hdr,
	})
	if err != nil {
		t.Fatalf("33rd client rejected instead of graceful protocol error (resp=%v err=%v)", resp, err)
	}
	defer func() { _ = honest.CloseNow() }()
	_, msgBytes, rErr := honest.Read(ctx)
	if rErr != nil || len(msgBytes) < protocol.HeaderSize+2 {
		t.Fatalf("failed reading protocol error from 33rd client: len=%d err=%v", len(msgBytes), rErr)
	}
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("33rd honest client stalled for %v behind blackholed rejects", elapsed)
	}
}

func TestHandleRoomNonUpgradePreAuthAndDuplicateCloseSuppressed(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	st, srv, httpSrv := newWhiteboxRelay(t, func(c *config.Config) {
		c.MaxPreAuthConns = 1
	})
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	id, _ := e2e.GenerateEphemeralIdentity()
	reg := config.NodeRegistration{NodeName: "HardeningNode", Contact: "@h", Purpose: "Hardening test", Audience: "Testers"}
	_, _, err := st.SubmitApplication(ctx, id.PubKey, reg, "198.51.100.2", 10, 1, 0)
	if err != nil {
		t.Fatalf("SubmitApplication: %v", err)
	}
	app, err := st.Approve(ctx, id.NodeID, "")
	if err != nil {
		t.Fatalf("Approve: %v", err)
	}
	code := app.Record.Code

	// 1. Plain HTTP GET to valid /ws/room/{code} returns 426 without reserving client slot!
	plainResp, err := http.Get(httpSrv.URL + "/ws/room/" + code)
	if err != nil {
		t.Fatalf("GET /ws/room: %v", err)
	}
	_ = plainResp.Body.Close()
	if plainResp.StatusCode != http.StatusUpgradeRequired {
		t.Fatalf("GET /ws/room status = %d, want 426 Upgrade Required", plainResp.StatusCode)
	}
	srv.mu.RLock()
	clientsAfterPlain := srv.totalClients
	srv.mu.RUnlock()
	if clientsAfterPlain != 0 {
		t.Fatalf("plain HTTP GET leaked totalClients=%d", clientsAfterPlain)
	}

	// 2. /relay/v1/tunnel pre-auth cap (=1) rejects 2nd unauthenticated tunnel handshake.
	unauth1, _, err := websocket.Dial(ctx, wsURL+"/relay/v1/tunnel", &websocket.DialOptions{
		Subprotocols: []string{TunnelSubprotocol},
	})
	if err != nil {
		t.Fatalf("dial unauth1: %v", err)
	}
	defer func() { _ = unauth1.CloseNow() }()

	_, resp2, err2 := websocket.Dial(ctx, wsURL+"/relay/v1/tunnel", &websocket.DialOptions{
		Subprotocols: []string{TunnelSubprotocol},
		HTTPHeader:   http.Header{"X-Forwarded-For": {"203.0.113.55"}},
	})
	if err2 == nil || resp2 == nil || resp2.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("2nd unauthenticated tunnel expected 503, got resp=%v err=%v", resp2, err2)
	}

	// 3. Oversized pre-auth payload (>8 KiB) before auth triggers connection close immediately.
	_, _, _ = unauth1.Read(ctx) // challenge
	bigPayload := make([]byte, 12*1024)
	_ = unauth1.Write(ctx, websocket.MessageText, bigPayload)
	if _, _, readErr := unauth1.Read(ctx); readErr == nil {
		t.Fatal("expected relay to close unauthenticated tunnel sending >8 KiB payload")
	}

	// 4. Node-initiated TunnelKindClose suppresses duplicate EncodeCloseStream("client disconnected") from pump.
	fakeSrvCh := make(chan *websocket.Conn, 1)
	echoSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, aErr := websocket.Accept(w, r, nil)
		if aErr == nil {
			fakeSrvCh <- c
		}
	}))
	defer echoSrv.Close()
	pConn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(echoSrv.URL, "http"), nil)
	if err != nil {
		t.Fatalf("Dial echoSrv: %v", err)
	}
	defer func() { _ = pConn.CloseNow() }()
	sConn := <-fakeSrvCh

	ts := newTunnelSession(srv, nil, app.Record, func() {})
	rs := newRoomStream(srv, ts, 99)
	rs.setConn(sConn)
	// Node closes stream 99 first -> sets closeReported & enqueues closeAfter.
	rs.closeReported.Store(true)
	rs.enqueueClose(websocket.StatusGoingAway, "node closed")
	rs.pump(ctx)

	if gotCtrl := len(ts.ctrlCh); gotCtrl != 0 {
		pkt := <-ts.ctrlCh
		f, _ := DecodeTunnelFrame(pkt)
		t.Fatalf("expected zero duplicate TunnelKindClose upstream after node close, got kind=%d payloadLen=%d (queue=%d)",
			f.Kind, len(f.Payload), gotCtrl)
	}

	// 5. PurgeMaintenance cleans old node_audit (>90d) cleanly.
	oldMs := time.Now().Add(-100 * 24 * time.Hour).UnixMilli()
	if _, err := st.db.ExecContext(ctx, `
		INSERT INTO node_audit(node_id, action, actor, details_json, remote_ip, created_at_ms)
		VALUES (?, 'approve', 'test', '{}', '127.0.0.1', ?)`, id.NodeID, oldMs); err != nil {
		t.Fatalf("seed old audit: %v", err)
	}
	if err := st.PurgeMaintenance(ctx); err != nil {
		t.Fatalf("PurgeMaintenance: %v", err)
	}
	var oldLeft int
	if err := st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM node_audit WHERE created_at_ms = ?`, oldMs).Scan(&oldLeft); err != nil {
		t.Fatalf("count audit: %v", err)
	}
	if oldLeft != 0 {
		t.Fatalf("expected old audit rows purged by PurgeMaintenance, got %d", oldLeft)
	}
	// Dummy check that binary package import is used cleanly.
	_ = binary.BigEndian
}
