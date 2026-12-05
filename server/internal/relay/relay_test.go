package relay_test

import (
	"context"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/relay"
)

func newTestRelay(t *testing.T, mutateCfg func(*config.Config)) (*relay.Store, *relay.Server, *httptest.Server) {
	t.Helper()
	ctx := context.Background()
	cfg := config.Default()
	cfg.Mode = config.ModeRelay
	cfg.DataDir = t.TempDir()
	cfg.RelayDBPath = filepath.Join(cfg.DataDir, "relay.db")
	cfg.RelaySubmitCooldownSeconds = 0
	if mutateCfg != nil {
		mutateCfg(&cfg)
	}

	store, err := relay.OpenStore(ctx, cfg.RelayDBPath)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	t.Cleanup(func() { _ = store.Close() })

	srv := relay.NewServer(&cfg, logging.NewLogger("error"), store)
	httpSrv := httptest.NewServer(srv.Handler())
	t.Cleanup(httpSrv.Close)
	return store, srv, httpSrv
}

func testReg(name string) config.NodeRegistration {
	return config.NodeRegistration{
		NodeName: name,
		Contact:  "@owner",
		Purpose:  "Friends SMP graffiti hosting",
		Audience: "5 friends on survival server",
	}
}

func TestRelayStoreLifecycleApproveUpdateDiffRejectBan(t *testing.T) {
	ctx := context.Background()
	store, _, _ := newTestRelay(t, func(c *config.Config) {
		c.RelayMaxPendingNodes = 2
	})

	id1, _ := e2e.GenerateEphemeralIdentity()
	id2, _ := e2e.GenerateEphemeralIdentity()
	id3, _ := e2e.GenerateEphemeralIdentity()

	rec1, changed, err := store.SubmitApplication(ctx, id1.PubKey, testReg("Alpha Node"), "203.0.113.1", 2, 64, 0)
	if err != nil || !changed || rec1.Status != relay.StatusPending {
		t.Fatalf("submit id1 = %+v changed=%v err=%v", rec1, changed, err)
	}

	// Idempotent duplicate submit does not fill queue again or error.
	rec1Dup, changed, err := store.SubmitApplication(ctx, id1.PubKey, testReg("Alpha Node"), "203.0.113.1", 2, 64, time.Hour)
	if err != nil || changed || rec1Dup.NodeID != rec1.NodeID {
		t.Fatalf("duplicate submit = %+v changed=%v err=%v", rec1Dup, changed, err)
	}

	if _, _, err := store.SubmitApplication(ctx, id2.PubKey, testReg("Beta Node"), "203.0.113.2", 2, 64, 0); err != nil {
		t.Fatalf("submit id2: %v", err)
	}
	// 3rd pending node hits maxPendingQueue=2.
	if _, _, err := store.SubmitApplication(ctx, id3.PubKey, testReg("Gamma Node"), "203.0.113.3", 2, 64, 0); err != relay.ErrQueueFull {
		t.Fatalf("expected ErrQueueFull, got %v", err)
	}

	// Approve id1 using short unique prefix.
	res, err := store.Approve(ctx, id1.NodeID[:8], "")
	if err != nil || res.WasUpdate || res.Record.Status != relay.StatusApproved || len(res.Record.Code) != 6 {
		t.Fatalf("Approve id1 = %+v, %v", res, err)
	}
	origCode := res.Record.Code

	// Resubmit modified application after approval keeps approved name & code while flagging pending update.
	// Separate update quota guarantees maxPendingQueue=2 full of pending requests doesn't block approved updates!
	updReg := testReg("Renamed Alpha")
	recUpd, changed, err := store.SubmitApplication(ctx, id1.PubKey, updReg, "203.0.113.1", 2, 64, 0)
	if err != nil || !changed || !recUpd.HasPendingUpdate || recUpd.Approved.NodeName != "Alpha Node" || recUpd.Code != origCode {
		t.Fatalf("submit update = %+v changed=%v err=%v", recUpd, changed, err)
	}

	// Rejecting pending update leaves approved node intact.
	rejUpd, wasUpd, err := store.Reject(ctx, origCode, "name sounds misleading")
	if err != nil || !wasUpd || rejUpd.HasPendingUpdate || rejUpd.Approved.NodeName != "Alpha Node" {
		t.Fatalf("Reject update = %+v wasUpd=%v err=%v", rejUpd, wasUpd, err)
	}

	// Re-submit & verify wrong draft hash rejects Approve, while right draft hash approves!
	friendsReg := testReg("Friends Alpha")
	if _, _, err := store.SubmitApplication(ctx, id1.PubKey, friendsReg, "203.0.113.1", 2, 64, 0); err != nil {
		t.Fatalf("re-submit update: %v", err)
	}
	if _, err := store.Approve(ctx, id1.NodeID, "deadbeef"); err != relay.ErrDraftHashMismatch {
		t.Fatalf("expected ErrDraftHashMismatch for stale draft hash, got %v", err)
	}
	resUpd, err := store.Approve(ctx, id1.NodeID, friendsReg.ShortHash())
	if err != nil || !resUpd.WasUpdate || resUpd.Record.Code != origCode || resUpd.Record.Approved.NodeName != "Friends Alpha" {
		t.Fatalf("Approve update = %+v, %v", resUpd, err)
	}

	// Cooldown enforcement on rejected initial node.
	if _, _, err := store.Reject(ctx, id2.NodeID, "incomplete audience"); err != nil {
		t.Fatalf("Reject id2: %v", err)
	}
	if _, _, err := store.SubmitApplication(ctx, id2.PubKey, testReg("Beta Fixed"), "203.0.113.2", 5, 64, time.Minute); err == nil {
		t.Fatal("expected cooldown error right after rejection")
	}

	// Ban blocks subsequent apply.
	if _, err := store.Ban(ctx, id2.NodeID, "spam"); err != nil {
		t.Fatalf("Ban id2: %v", err)
	}
	if _, _, err := store.SubmitApplication(ctx, id2.PubKey, testReg("Beta Again"), "203.0.113.2", 5, 64, 0); err == nil {
		t.Fatal("expected banned error")
	}

	audit, err := store.ListAudit(ctx, id1.NodeID, 10)
	if err != nil || len(audit) < 4 {
		t.Fatalf("expected audit trail >=4 entries, got %d (%v)", len(audit), err)
	}
}

func TestRelayEndToEndTunnelRoutingIPAnonymizationAndErrors(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	store, srv, httpSrv := newTestRelay(t, nil)
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	// 1. Legacy /ws returns clear upgrade error frame.
	cLegacy, _, err := websocket.Dial(ctx, wsURL+"/ws", &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial legacy /ws: %v", err)
	}
	_, legacyBytes, err := cLegacy.Read(ctx)
	_ = cLegacy.CloseNow()
	if err != nil {
		t.Fatalf("read legacy error frame: %v", err)
	}
	lf, _ := protocol.DecodeFrame(legacyBytes)
	if lf.Version != protocol.ProtocolVersion || lf.Type != protocol.MsgError {
		t.Fatalf("expected protocol v4 MsgError on /ws, got ver=%d type=%d", lf.Version, lf.Type)
	}

	// 2. Unknown room code returns ErrUnknownRoomCode.
	cUnknown, _, err := websocket.Dial(ctx, wsURL+"/ws/room/AAAAAA", &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial unknown room: %v", err)
	}
	_, unkBytes, _ := cUnknown.Read(ctx)
	_ = cUnknown.CloseNow()
	uf, _ := protocol.DecodeFrame(unkBytes)
	if uf.Type != protocol.MsgError {
		t.Fatalf("expected MsgError on unknown room, got %d", uf.Type)
	}

	// 3. Spin up NodeClient in config.
	nodeDir := t.TempDir()
	nodeCfg := config.Default()
	nodeCfg.Mode = config.ModeNode
	nodeCfg.DataDir = nodeDir
	nodeCfg.RelayURL = wsURL
	nodeCfg.RelayPollIntervalSeconds = 1
	nodeCfg.NodeStatePath = filepath.Join(nodeDir, "node_state.json")
	nodeCfg.Registration = testReg("Pepeland Test")
	nodeCfgPath := filepath.Join(nodeDir, "config.json")

	nodeID, err := e2e.LoadOrCreateIdentity(filepath.Join(nodeDir, "node.key"))
	if err != nil {
		t.Fatalf("node identity: %v", err)
	}

	var mu sync.Mutex
	var observedClientToken string
	var metaUpdates []relay.NodeMetadataUpdate

	nodeClient := relay.NewNodeClient(&nodeCfg, nodeCfgPath, nodeID, logging.NewLogger("error"),
		func(streamCtx context.Context, stream *relay.VirtualStream) {
			mu.Lock()
			observedClientToken = stream.ClientAddr
			mu.Unlock()
			// Простой эхо-сервер поверх виртуального потока для проверки двунаправленной пересылки.
			for {
				data, err := stream.ReadFrame(streamCtx)
				if err != nil {
					return
				}
				if err := stream.WriteFrame(streamCtx, append([]byte("ECHO:"), data...)); err != nil {
					return
				}
			}
		},
		func(meta relay.NodeMetadataUpdate) {
			mu.Lock()
			metaUpdates = append(metaUpdates, meta)
			mu.Unlock()
		},
	)

	// Submit application via HTTP API.
	msg, err := nodeClient.SubmitOrUpdate(ctx, false)
	if err != nil {
		t.Fatalf("SubmitOrUpdate initial: %v", err)
	}
	if !strings.Contains(msg, "waiting") {
		t.Fatalf("unexpected pending msg: %s", msg)
	}

	// Approve on relay and immediately connect player before tunnel comes up -> ErrHostOffline!
	approveRes, err := store.Approve(ctx, nodeID.NodeID, "")
	if err != nil {
		t.Fatalf("store.Approve: %v", err)
	}
	code := approveRes.Record.Code
	if _, err := store.SetMaxClients(ctx, code, 1); err != nil {
		t.Fatalf("SetMaxClients: %v", err)
	}

	cOffline, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial offline node: %v", err)
	}
	_, offBytes, _ := cOffline.Read(ctx)
	_ = cOffline.CloseNow()
	if len(offBytes) < protocol.HeaderSize+2 || offBytes[protocol.HeaderSize+1] != byte(protocol.ErrHostOffline) {
		t.Fatalf("expected ErrHostOffline (13), got %x", offBytes)
	}

	// Start node client loop -> connects WSS tunnel!
	nodeCtx, nodeCancel := context.WithCancel(ctx)
	defer nodeCancel()
	go nodeClient.Run(nodeCtx)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if len(srv.OnlineStats()) == 1 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if len(srv.OnlineStats()) != 1 {
		t.Fatal("node tunnel did not register online in time")
	}

	// Connect Player 1 via relay -> verifies HMAC IP token and binary framing!
	c1, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial player 1: %v", err)
	}
	defer c1.CloseNow()

	if err := c1.Write(ctx, websocket.MessageBinary, []byte("opaque-e2e-payload")); err != nil {
		t.Fatalf("write player 1: %v", err)
	}
	_, gotEcho, err := c1.Read(ctx)
	if err != nil || string(gotEcho) != "ECHO:opaque-e2e-payload" {
		t.Fatalf("echo = %q, %v", gotEcho, err)
	}

	mu.Lock()
	tok := observedClientToken
	mu.Unlock()
	if !strings.HasPrefix(tok, "iphash:") || strings.Contains(tok, "127.0.0.1") {
		t.Fatalf("expected anonymized iphash token, got %q", tok)
	}

	// MaxClients=1 -> Player 2 gets ErrNodeBusy cleanly.
	c2, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial player 2: %v", err)
	}
	_, busyBytes, _ := c2.Read(ctx)
	_ = c2.CloseNow()
	if len(busyBytes) < protocol.HeaderSize+2 || busyBytes[protocol.HeaderSize+1] != byte(protocol.ErrNodeBusy) {
		t.Fatalf("expected ErrNodeBusy (14), got %x", busyBytes)
	}

	// Unchanged manual resubmit refuses duplicate submission cleanly.
	resubMsg, err := nodeClient.SubmitOrUpdate(ctx, true)
	if err != nil || !strings.Contains(strings.ToLower(resubMsg), "not changed") {
		t.Fatalf("expected no-op resubmit message, got %q (%v)", resubMsg, err)
	}

	// Updating registration + manual resubmit keeps Player 1 stream uninterrupted!
	nodeCfg.Registration.NodeName = "Pepeland v2"
	msgUpd, err := nodeClient.SubmitOrUpdate(ctx, true)
	if err != nil || !strings.Contains(msgUpd, code) {
		t.Fatalf("manual update submit = %q (%v)", msgUpd, err)
	}
	if err := c1.Write(ctx, websocket.MessageBinary, []byte("still-alive")); err != nil {
		t.Fatalf("write player 1 during pending update: %v", err)
	}
	_, gotEcho2, err := c1.Read(ctx)
	if err != nil || string(gotEcho2) != "ECHO:still-alive" {
		t.Fatalf("echo during pending update = %q, %v", gotEcho2, err)
	}

	// Admin approves update -> relay pushes live meta update to tunnel!
	appUpd, err := store.Approve(ctx, code, "")
	if err != nil || !appUpd.WasUpdate {
		t.Fatalf("approve update: %+v (%v)", appUpd, err)
	}
	srv.PushMetaUpdate(appUpd.Record)

	metaDeadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(metaDeadline) {
		if nodeClient.SnapshotMeta().NodeName == "Pepeland v2" {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if nodeClient.SnapshotMeta().NodeName != "Pepeland v2" {
		t.Fatalf("expected live metadata update to 'Pepeland v2', got %+v", nodeClient.SnapshotMeta())
	}

	// Revoke kicks tunnel immediately!
	if _, err := store.Revoke(ctx, nodeID.NodeID, "test revoke"); err != nil {
		t.Fatalf("Revoke: %v", err)
	}
	if !srv.KickNode(nodeID.NodeID, "revoked") {
		t.Fatal("expected KickNode to disconnect live tunnel")
	}
}
