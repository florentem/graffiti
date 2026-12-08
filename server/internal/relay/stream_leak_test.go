package relay

import (
	"fmt"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/config"
	"graffiti-server/internal/logging"
)

func TestRoomStreamClosePreventsTotalOutBytesLeak(t *testing.T) {
	srv := &Server{
		log:           logging.NewLogger("error"),
		tunnelsByNode: make(map[string]*tunnelSession),
		ipClients:     make(map[string]int),
	}
	ts := &tunnelSession{
		server:  srv,
		nodeID:  "test-node",
		streams: make(map[uint64]*roomStream),
		ctrlCh:  make(chan []byte, tunnelCtrlQueueSize),
	}

	// 1. Late enqueueData after rs.close()/releaseAllOutBytes must NEVER add to totalOutBytes or sendCh.
	rs1 := newRoomStream(srv, ts, 1)
	rs1.outMu.Lock()
	rs1.nodeCredits = 16
	rs1.outMu.Unlock()
	payload := make([]byte, 4096)
	rs1.enqueueData(payload)
	if got := srv.totalOutBytes.Load(); got != int64(len(payload)) {
		t.Fatalf("totalOutBytes after enqueue = %d, want %d", got, len(payload))
	}
	rs1.close(websocket.StatusGoingAway, "closed before enqueue")
	if got := srv.totalOutBytes.Load(); got != 0 {
		t.Fatalf("totalOutBytes after close = %d, want 0", got)
	}
	for i := 0; i < 20; i++ {
		rs1.enqueueData(payload)
	}
	if got := srv.totalOutBytes.Load(); got != 0 {
		t.Fatalf("totalOutBytes leaked after closed enqueueData: got %d, want 0", got)
	}
	if got := rs1.currentOutBytes(); got != 0 {
		t.Fatalf("rs1.outBytes leaked after close: got %d, want 0", got)
	}

	// 2. When dropHeaviestSlowStream drops the exact stream calling enqueueData, outClosed stops double-accounting.
	rs2 := newRoomStream(srv, ts, 2)
	ts.mu.Lock()
	ts.streams[2] = rs2
	ts.mu.Unlock()
	srv.mu.Lock()
	srv.tunnelsByNode[ts.nodeID] = ts
	srv.mu.Unlock()

	preloaded := maxGlobalOutboundBytes - 10
	rs2.outMu.Lock()
	rs2.nodeCredits = 16
	rs2.outBytes = preloaded
	rs2.outMu.Unlock()
	srv.totalOutBytes.Store(int64(preloaded))

	rs2.enqueueData(make([]byte, 1024))
	if got := srv.totalOutBytes.Load(); got != 0 {
		t.Fatalf("totalOutBytes leaked when dropHeaviestSlowStream dropped self: got %d, want 0", got)
	}
	if !rs2.outClosed {
		t.Fatal("expected rs2.outClosed = true after self-drop")
	}

	// 3. Saturated ctrlCh leaves tunnel open on non-fatal control frames (Ping/unknown stream).
	ts.ctrlCh = make(chan []byte, 1)
	ts.ctrlCh <- []byte("busy")
	if ok := ts.tryEnqueueCtrlNonFatal(EncodeTunnelFrame(0, TunnelKindPong, []byte("p"))); ok {
		t.Fatal("expected tryEnqueueCtrlNonFatal to report false when ctrlCh full")
	}
	ts.mu.RLock()
	tunnelClosed := ts.closed
	ts.mu.RUnlock()
	if tunnelClosed {
		t.Fatal("tryEnqueueCtrlNonFatal must not close the whole tunnel when ctrlCh is saturated")
	}
}

func TestRelayUploadCapNonceFailClosedAndRelayTarget(t *testing.T) {
	srv := &Server{
		log:           logging.NewLogger("error"),
		tunnelsByNode: make(map[string]*tunnelSession),
		ipClients:     make(map[string]int),
	}
	ts := &tunnelSession{
		server:     srv,
		nodeID:     "up-node",
		streams:    make(map[uint64]*roomStream),
		ctrlCh:     make(chan []byte, tunnelCtrlQueueSize),
		dataWakeCh: make(chan struct{}, 1),
		rrInQueue:  make(map[uint64]struct{}),
	}
	rs := newRoomStream(srv, ts, 9)
	srv.totalUpBytes.Store(maxGlobalUploadBytes - 64)
	if rs.enqueueUpload(make([]byte, 128)) {
		t.Fatal("expected enqueueUpload exceeding maxGlobalUploadBytes to be rejected")
	}
	if !rs.enqueueUpload(make([]byte, 32)) {
		t.Fatal("expected enqueueUpload fitting inside remaining global upload budget to succeed")
	}
	if got := srv.totalUpBytes.Load(); got != maxGlobalUploadBytes-32 {
		t.Fatalf("totalUpBytes after enqueue = %d, want %d", got, maxGlobalUploadBytes-32)
	}
	rs.clearUpload()
	if got := srv.totalUpBytes.Load(); got != maxGlobalUploadBytes-64 {
		t.Fatalf("clearUpload failed to release upload bytes: got %d", got)
	}
	if rs.enqueueUpload(make([]byte, 16)) {
		t.Fatal("expected late enqueueUpload after clearUpload to fail without leaking")
	}

	// Nonce store must fail closed when non-expired capacity maxUsedNonces is reached.
	ns := newNonceStore()
	futureExp := time.Now().Add(time.Minute)
	ns.mu.Lock()
	for i := 0; i < maxUsedNonces; i++ {
		ns.used[fmt.Sprintf("n-%d", i)] = futureExp
	}
	ns.mu.Unlock()
	freshNonce, _, err := ns.issue()
	if err != nil {
		t.Fatalf("issue: %v", err)
	}
	if ns.consumeVerified(freshNonce) {
		t.Fatal("expected consumeVerified to fail closed when full of unexpired nonces")
	}

	// RelayTarget override on NodeClient overrides internal Docker service URL cleanly.
	if got := NormalizeRelayTarget("grfft.mooo.com:8443/"); got != "grfft.mooo.com:8443" {
		t.Fatalf("NormalizeRelayTarget(bare) = %q", got)
	}
	if got := NormalizeRelayTarget("wss://grfft.mooo.com:443"); got != "grfft.mooo.com" {
		t.Fatalf("NormalizeRelayTarget(wss:443) = %q", got)
	}
	nc := &NodeClient{cfg: &config.Config{
		RelayURL:    "ws://graffiti-relay:8080",
		RelayTarget: "grfft.mooo.com:8443",
	}}
	if got := nc.relayTargetHost(); got != "grfft.mooo.com:8443" {
		t.Fatalf("NodeClient.relayTargetHost() = %q, want %q", got, "grfft.mooo.com:8443")
	}
}
