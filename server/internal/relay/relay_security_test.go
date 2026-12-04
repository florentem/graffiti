package relay_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/relay"
)

func TestRelaySecurityNonceReplaySignatureTamperAndRateLimits(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	_, _, httpSrv := newTestRelay(t, nil)

	// 1. Fetch challenge nonce and craft valid signed apply.
	chalResp, err := http.Get(httpSrv.URL + "/relay/v1/challenge")
	if err != nil || chalResp.StatusCode != http.StatusOK {
		t.Fatalf("GET challenge failed: %v %+v", err, chalResp)
	}
	var ch relay.ChallengeResponse
	if err := json.NewDecoder(chalResp.Body).Decode(&ch); err != nil {
		t.Fatalf("decode challenge: %v", err)
	}
	_ = chalResp.Body.Close()

	id, _ := e2e.GenerateEphemeralIdentity()
	reg := testReg("Sec Node")

	// Tampered signature must fail 401.
	badBody, _ := json.Marshal(relay.ApplyRequest{
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(make([]byte, 64)),
	})
	respBadSig, err := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(badBody))
	if err != nil {
		t.Fatalf("POST apply bad sig: %v", err)
	}
	_ = respBadSig.Body.Close()
	if respBadSig.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on invalid Ed25519 signature, got %d", respBadSig.StatusCode)
	}

	// Single-use nonce was consumed on previous invalid attempt -> reusing the same nonce must fail 401 even with valid signature!
	goodSig := base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(ch.Nonce, id.NodeID, reg.Hash())))
	replayBody, _ := json.Marshal(relay.ApplyRequest{
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch.Nonce,
		Registration:    reg,
		SignatureBase64: goodSig,
	})
	respReplay, err := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(replayBody))
	if err != nil {
		t.Fatalf("POST apply replay nonce: %v", err)
	}
	_ = respReplay.Body.Close()
	if respReplay.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on replayed nonce, got %d", respReplay.StatusCode)
	}

	// 2. Spoofed node_id not matching public_key must fail 400.
	chalResp2, _ := http.Get(httpSrv.URL + "/relay/v1/challenge")
	var ch2 relay.ChallengeResponse
	_ = json.NewDecoder(chalResp2.Body).Decode(&ch2)
	_ = chalResp2.Body.Close()
	spoofBody, _ := json.Marshal(relay.ApplyRequest{
		NodeID:          "000000000000000000000000",
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch2.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(ch2.Nonce, id.NodeID, reg.Hash()))),
	})
	respSpoof, _ := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(spoofBody))
	_ = respSpoof.Body.Close()
	if respSpoof.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on node_id spoof, got %d", respSpoof.StatusCode)
	}

	// 3. Control characters in registration must be rejected cleanly.
	chalResp3, _ := http.Get(httpSrv.URL + "/relay/v1/challenge")
	var ch3 relay.ChallengeResponse
	_ = json.NewDecoder(chalResp3.Body).Decode(&ch3)
	_ = chalResp3.Body.Close()
	ctrlReg := testReg("Bad\nName")
	ctrlBody, _ := json.Marshal(relay.ApplyRequest{
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch3.Nonce,
		Registration:    ctrlReg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(ch3.Nonce, id.NodeID, ctrlReg.Hash()))),
	})
	respCtrl, _ := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(ctrlBody))
	_ = respCtrl.Body.Close()
	if respCtrl.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on newline in node_name, got %d", respCtrl.StatusCode)
	}

	// 4. Unknown room code probing triggers per-IP rate limit (HTTP 429).
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")
	hitRateLimit := false
	for i := 0; i < 20; i++ {
		c, resp, err := websocket.Dial(ctx, wsURL+"/ws/room/ZZZZZZ", &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
		if err == nil {
			_ = c.CloseNow()
			continue
		}
		if resp != nil && resp.StatusCode == http.StatusTooManyRequests {
			hitRateLimit = true
			break
		}
	}
	if !hitRateLimit {
		t.Fatal("expected HTTP 429 after burst of unknown room code probes")
	}
}

func TestRelaySlowClientIsolationAndTunnelReplacement(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	store, srv, httpSrv := newTestRelay(t, nil)
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	nodeCfg := config.Default()
	nodeCfg.Mode = config.ModeNode
	nodeCfg.DataDir = t.TempDir()
	nodeCfg.RelayURL = wsURL
	nodeCfg.RelayPollIntervalSeconds = 1
	nodeCfg.NodeStatePath = nodeCfg.DataDir + "/node_state.json"
	nodeCfg.Registration = testReg("Isolation Test")
	id, _ := e2e.GenerateEphemeralIdentity()

	if _, _, err := store.SubmitApplication(ctx, id.PubKey, nodeCfg.Registration, "127.0.0.1", 10, 64, 0); err != nil {
		t.Fatalf("submit: %v", err)
	}
	appRes, err := store.Approve(ctx, id.NodeID)
	if err != nil {
		t.Fatalf("approve: %v", err)
	}
	code := appRes.Record.Code

	nc := relay.NewNodeClient(&nodeCfg, "", id, logging.NewLogger("error"),
		func(sCtx context.Context, vs *relay.VirtualStream) {
			// На любое входящее сообщение шлёт 120 ответов (превышает 64-буфер у ленивого клиента).
			for {
				data, err := vs.ReadFrame(sCtx)
				if err != nil {
					return
				}
				if string(data) == "BURST" {
					for i := 0; i < 120; i++ {
						if err := vs.WriteFrame(sCtx, make([]byte, 128)); err != nil {
							return
						}
					}
				} else {
					if err := vs.WriteFrame(sCtx, append([]byte("OK:"), data...)); err != nil {
						return
					}
				}
			}
		}, nil)

	ncCtx, ncCancel := context.WithCancel(ctx)
	defer ncCancel()
	go nc.Run(ncCtx)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) && len(srv.OnlineStats()) == 0 {
		time.Sleep(20 * time.Millisecond)
	}

	// Fast client + slow client on same tunnel.
	fast, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial fast: %v", err)
	}
	defer fast.CloseNow()

	slow, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial slow: %v", err)
	}
	defer slow.CloseNow()

	// Slow client triggers 120-frame burst and NEVER reads from socket -> dropped without stalling fast client!
	_ = slow.Write(ctx, websocket.MessageBinary, []byte("BURST"))
	time.Sleep(150 * time.Millisecond)

	if err := fast.Write(ctx, websocket.MessageBinary, []byte("ping-fast")); err != nil {
		t.Fatalf("write fast: %v", err)
	}
	_, fastGot, err := fast.Read(ctx)
	if err != nil || string(fastGot) != "OK:ping-fast" {
		t.Fatalf("fast client affected by slow client! got=%q err=%v", fastGot, err)
	}
}
