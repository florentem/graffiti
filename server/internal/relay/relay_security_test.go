package relay_test

import (
	"bytes"
	"compress/zlib"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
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
	"graffiti-server/internal/relay"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

func TestRelaySecurityNonceReplaySignatureTamperAndRateLimits(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	_, _, httpSrv := newTestRelay(t, nil)
	target := relay.RelayTargetFromURL(httpSrv.URL)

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

	// Forged nonce must fail 401 without polluting spent store.
	forgedBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     target,
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           "Zm9yZ2VkLW5vbmNlLXZhbHVlLXRoYXQtaXMtaW52YWxpZDEyMw",
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(make([]byte, 64)),
	})
	respForged, err := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(forgedBody))
	if err != nil {
		t.Fatalf("POST apply forged nonce: %v", err)
	}
	_ = respForged.Body.Close()
	if respForged.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on forged challenge nonce, got %d", respForged.StatusCode)
	}

	// Tampered Ed25519 signature fails 401 WITHOUT burning the unauthenticated caller's stateless HMAC nonce!
	badBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     target,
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

	// Valid signed apply succeeds once (200 OK), then replaying that exact signed request fails 401!
	goodSig := base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(target, ch.Nonce, id.NodeID, reg.Hash())))
	replayBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     target,
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch.Nonce,
		Registration:    reg,
		SignatureBase64: goodSig,
	})
	respFirst, err := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(replayBody))
	if err != nil {
		t.Fatalf("POST apply valid sig: %v", err)
	}
	_ = respFirst.Body.Close()
	if respFirst.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on first valid signed apply, got %d", respFirst.StatusCode)
	}
	respReplay, err := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(replayBody))
	if err != nil {
		t.Fatalf("POST apply replay nonce: %v", err)
	}
	_ = respReplay.Body.Close()
	if respReplay.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on replayed signed nonce, got %d", respReplay.StatusCode)
	}

	// Flooding thousands of stateless challenge requests from distinct IPs must never evict a valid older challenge.
	reqFirst, _ := http.NewRequest(http.MethodGet, httpSrv.URL+"/relay/v1/challenge", nil)
	reqFirst.Header.Set("X-Forwarded-For", "198.51.100.250")
	earlyResp, err := http.DefaultClient.Do(reqFirst)
	if err != nil || earlyResp.StatusCode != http.StatusOK {
		t.Fatalf("early GET challenge failed: %v %+v", err, earlyResp)
	}
	var earlyCh relay.ChallengeResponse
	_ = json.NewDecoder(earlyResp.Body).Decode(&earlyCh)
	_ = earlyResp.Body.Close()
	for i := 0; i < 4500; i++ {
		floodReq, _ := http.NewRequest(http.MethodGet, httpSrv.URL+"/relay/v1/challenge", nil)
		floodReq.Header.Set("X-Forwarded-For", fmt.Sprintf("198.51.%d.%d", (i>>8)&0xff, i&0xff))
		r, rErr := http.DefaultClient.Do(floodReq)
		if rErr != nil {
			t.Fatalf("flood challenge %d: %v", i, rErr)
		}
		_ = r.Body.Close()
	}
	idStatus, _ := e2e.GenerateEphemeralIdentity()
	statusBody, _ := json.Marshal(relay.StatusRequest{
		RelayTarget:     target,
		NodeID:          idStatus.NodeID,
		PublicKeyBase64: idStatus.PubKeyBase64(),
		Nonce:           earlyCh.Nonce,
		SignatureBase64: base64.StdEncoding.EncodeToString(idStatus.Sign(relay.SignStatusPayload(target, earlyCh.Nonce, idStatus.NodeID))),
	})
	statusResp, err := http.Post(httpSrv.URL+"/relay/v1/status", "application/json", bytes.NewReader(statusBody))
	if err != nil {
		t.Fatalf("POST status after challenge flood: %v", err)
	}
	_ = statusResp.Body.Close()
	if statusResp.StatusCode == http.StatusUnauthorized {
		t.Fatal("stateless HMAC challenge was evicted by challenge flood")
	}

	// 2. Spoofed node_id not matching public_key must fail 400.
	chalResp2, _ := http.Get(httpSrv.URL + "/relay/v1/challenge")
	var ch2 relay.ChallengeResponse
	_ = json.NewDecoder(chalResp2.Body).Decode(&ch2)
	_ = chalResp2.Body.Close()
	spoofBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     target,
		NodeID:          "000000000000000000000000",
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch2.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(target, ch2.Nonce, id.NodeID, reg.Hash()))),
	})
	respSpoof, _ := http.Post(httpSrv.URL+"/relay/v1/apply", "application/json", bytes.NewReader(spoofBody))
	_ = respSpoof.Body.Close()
	if respSpoof.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on node_id spoof, got %d", respSpoof.StatusCode)
	}

	fetchChal := func(ip string) relay.ChallengeResponse {
		t.Helper()
		req, _ := http.NewRequest(http.MethodGet, httpSrv.URL+"/relay/v1/challenge", nil)
		req.Header.Set("X-Forwarded-For", ip)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("GET challenge (%s): %v", ip, err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("GET challenge (%s) returned status %d", ip, resp.StatusCode)
		}
		var out relay.ChallengeResponse
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatalf("decode challenge (%s): %v", ip, err)
		}
		return out
	}

	// 2b. Cross-relay forwarded signature (wrong relay_target) must fail 401.
	chCross := fetchChal("198.51.100.41")
	crossBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     "evil.relay.example:8443",
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           chCross.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload("evil.relay.example:8443", chCross.Nonce, id.NodeID, reg.Hash()))),
	})
	reqCross, _ := http.NewRequest(http.MethodPost, httpSrv.URL+"/relay/v1/apply", bytes.NewReader(crossBody))
	reqCross.Header.Set("Content-Type", "application/json")
	reqCross.Header.Set("X-Forwarded-For", "198.51.100.41")
	respCross, _ := http.DefaultClient.Do(reqCross)
	_ = respCross.Body.Close()
	if respCross.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on cross-relay relay_target mismatch, got %d", respCross.StatusCode)
	}

	// 3. Control, §-formatting, and Bidi characters in registration must be rejected cleanly.
	ch3 := fetchChal("198.51.100.42")
	ctrlReg := testReg("Bad\nName")
	ctrlBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     target,
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch3.Nonce,
		Registration:    ctrlReg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(target, ch3.Nonce, id.NodeID, ctrlReg.Hash()))),
	})
	reqCtrl, _ := http.NewRequest(http.MethodPost, httpSrv.URL+"/relay/v1/apply", bytes.NewReader(ctrlBody))
	reqCtrl.Header.Set("Content-Type", "application/json")
	reqCtrl.Header.Set("X-Forwarded-For", "198.51.100.42")
	respCtrl, _ := http.DefaultClient.Do(reqCtrl)
	_ = respCtrl.Body.Close()
	if respCtrl.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on newline in node_name, got %d", respCtrl.StatusCode)
	}

	chBidi := fetchChal("198.51.100.44")
	bidiReg := testReg("§cFake\u202EName")
	bidiBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     target,
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           chBidi.Nonce,
		Registration:    bidiReg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload(target, chBidi.Nonce, id.NodeID, bidiReg.Hash()))),
	})
	reqBidi, _ := http.NewRequest(http.MethodPost, httpSrv.URL+"/relay/v1/apply", bytes.NewReader(bidiBody))
	reqBidi.Header.Set("Content-Type", "application/json")
	reqBidi.Header.Set("X-Forwarded-For", "198.51.100.44")
	respBidi, _ := http.DefaultClient.Do(reqBidi)
	_ = respBidi.Body.Close()
	if respBidi.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on §/Bidi chars in node_name, got %d", respBidi.StatusCode)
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
	appRes, err := store.Approve(ctx, id.NodeID, "")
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

	// Upstream flood client blasts >90 frames immediately (exceeding per-stream rate limiter):
	// relay MUST drop only flooder without disconnecting fast client or the tunnel!
	flooder, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial flooder: %v", err)
	}
	defer flooder.CloseNow()
	floodDropped := false
	for i := 0; i < 160; i++ {
		if err := flooder.Write(ctx, websocket.MessageBinary, []byte("flood")); err != nil {
			floodDropped = true
			break
		}
	}
	if !floodDropped {
		// Drain any already-buffered responses until the server's close frame arrives.
		for i := 0; i < 120; i++ {
			if _, _, rErr := flooder.Read(ctx); rErr != nil {
				floodDropped = true
				break
			}
		}
	}
	if !floodDropped {
		t.Fatal("expected flooding client to be disconnected by relay stream limiter")
	}

	// Fast client and tunnel MUST remain completely healthy!
	if len(srv.OnlineStats()) != 1 {
		t.Fatal("expected tunnel to stay online after single client upload flood")
	}
	if err := fast.Write(ctx, websocket.MessageBinary, []byte("still-here")); err != nil {
		t.Fatalf("write fast after flood: %v", err)
	}
	_, fastGot2, err := fast.Read(ctx)
	if err != nil || string(fastGot2) != "OK:still-here" {
		t.Fatalf("fast client broken by flooder! got=%q err=%v", fastGot2, err)
	}

	// Oversized initial frame (>4096 bytes before E2E) must be dropped right on relay!
	oversizeInit, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial oversize init: %v", err)
	}
	defer oversizeInit.CloseNow()
	_ = oversizeInit.Write(ctx, websocket.MessageBinary, make([]byte, 8192))
	if _, _, rErr := oversizeInit.Read(ctx); rErr == nil {
		t.Fatal("expected oversized initial frame before E2E to be closed on relay")
	}
}

func TestRelayStorePerIPPendingCapAndUpdateIsolation(t *testing.T) {
	ctx := context.Background()
	store, _, _ := newTestRelay(t, nil)

	// Approve one node while pending queue is empty.
	approvedID, _ := e2e.GenerateEphemeralIdentity()
	if _, _, err := store.SubmitApplication(ctx, approvedID.PubKey, testReg("Approved Host"), "198.51.100.50", 10, 64, 0); err != nil {
		t.Fatalf("submit approved: %v", err)
	}
	if _, err := store.Approve(ctx, approvedID.NodeID, ""); err != nil {
		t.Fatalf("approve: %v", err)
	}

	// One IPv6 /64 prefix can hold at most 3 pending applications (across different privacy addresses).
	for i := 0; i < 3; i++ {
		id, _ := e2e.GenerateEphemeralIdentity()
		ip := "2001:db8:cafe:1234::" + string(rune('1'+i))
		if _, _, err := store.SubmitApplication(ctx, id.PubKey, testReg("Pending "+string(rune('A'+i))), ip, 10, 64, 0); err != nil {
			t.Fatalf("submit v6 #%d: %v", i, err)
		}
	}
	extraID, _ := e2e.GenerateEphemeralIdentity()
	if _, _, err := store.SubmitApplication(ctx, extraID.PubKey, testReg("Pending D"), "2001:db8:cafe:1234:abcd::99", 10, 64, 0); err != relay.ErrTooManyPendingIP {
		t.Fatalf("expected ErrTooManyPendingIP for 4th pending from same IPv6 /64, got %v", err)
	}

	// Approved node can still submit [UPDATE] even when new-pending queue limit=3 is completely full!
	updRec, updChanged, err := store.SubmitApplication(ctx, approvedID.PubKey, testReg("Approved Host v2"), "198.51.100.50", 3, 64, 0)
	if err != nil || !updChanged || !updRec.HasPendingUpdate {
		t.Fatalf("expected approved update not blocked by pending cap, got rec=%+v changed=%v err=%v", updRec, updChanged, err)
	}
}

func TestRelayCodeBruteForceBlocksValidCodeAfter429AndRateLimitsConnects(t *testing.T) {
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
	nodeCfg.Registration = testReg("Brute Test Node")
	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, _ = store.SubmitApplication(ctx, id.PubKey, nodeCfg.Registration, "198.51.100.88", 10, 64, 0)
	appRes, _ := store.Approve(ctx, id.NodeID, "")
	validCode := appRes.Record.Code

	nc := relay.NewNodeClient(&nodeCfg, "", id, logging.NewLogger("error"),
		func(sCtx context.Context, vs *relay.VirtualStream) {
			_, _ = vs.ReadFrame(sCtx)
		}, nil)
	ncCtx, ncCancel := context.WithCancel(ctx)
	defer ncCancel()
	go nc.Run(ncCtx)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) && len(srv.OnlineStats()) == 0 {
		time.Sleep(20 * time.Millisecond)
	}

	// 1. Exhaust unknownCodeProbe from attacker IPv6 /64 address ::1 -> hits HTTP 429.
	hit429 := false
	for i := 0; i < 15; i++ {
		c, resp, err := websocket.Dial(ctx, wsURL+"/ws/room/ZZZZZZ", &websocket.DialOptions{
			Subprotocols: []string{"graffiti.v1"},
			HTTPHeader:   http.Header{"X-Forwarded-For": []string{"2001:db8:bad:1::1"}},
		})
		if err == nil {
			_ = c.CloseNow()
			continue
		}
		if resp != nil && resp.StatusCode == http.StatusTooManyRequests {
			hit429 = true
			break
		}
	}
	if !hit429 {
		t.Fatal("expected HTTP 429 from unknownCodeProbe exhaustion")
	}

	// Even dialing the REAL validCode from the SAME IPv6 /64 privacy address ::99 MUST fail HTTP 429 BEFORE routing!
	cValid, respValid, errValid := websocket.Dial(ctx, wsURL+"/ws/room/"+validCode, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   http.Header{"X-Forwarded-For": []string{"2001:db8:bad:1:dead::99"}},
	})
	if errValid == nil {
		_ = cValid.CloseNow()
		t.Fatal("expected exhausted IP brute-forcing even valid code to be blocked with HTTP 429")
	}
	if respValid == nil || respValid.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("expected HTTP 429 for valid code after probe exhaustion, got resp=%v err=%v", respValid, errValid)
	}

	// 2. Rapid reconnect churn on validCode from clean IPv6 /64 hits roomConnectRL (HTTP 429).
	churnBlocked := false
	for i := 0; i < 20; i++ {
		c, resp, err := websocket.Dial(ctx, wsURL+"/ws/room/"+validCode, &websocket.DialOptions{
			Subprotocols: []string{"graffiti.v1"},
			HTTPHeader:   http.Header{"X-Forwarded-For": []string{fmt.Sprintf("2001:db8:bad:2::%x", i+1)}},
		})
		if err == nil {
			_ = c.CloseNow()
			continue
		}
		if resp != nil && resp.StatusCode == http.StatusTooManyRequests {
			churnBlocked = true
			break
		}
	}
	if !churnBlocked {
		t.Fatal("expected roomConnectRL HTTP 429 under rapid connect churn from single IPv6 /64")
	}
}

func TestRelayLargeSnapshotCreditBackpressureAndIsolation(t *testing.T) {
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
	nodeCfg.Registration = testReg("Backpressure Test")
	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, _ = store.SubmitApplication(ctx, id.PubKey, nodeCfg.Registration, "198.51.100.70", 10, 64, 0)
	appRes, _ := store.Approve(ctx, id.NodeID, "")
	code := appRes.Record.Code

	const totalBatches = 110 // > clientSendQueueSize(96) and > streamInitialCreditWindow(32)
	nc := relay.NewNodeClient(&nodeCfg, "", id, logging.NewLogger("error"),
		func(sCtx context.Context, vs *relay.VirtualStream) {
			for {
				data, err := vs.ReadFrame(sCtx)
				if err != nil {
					return
				}
				if string(data) == "BIG_SNAPSHOT" {
					for i := 0; i < totalBatches; i++ {
						pkt := []byte(fmt.Sprintf("BATCH-%03d-", i))
						pkt = append(pkt, make([]byte, 1024)...)
						if err := vs.WriteFrame(sCtx, pkt); err != nil {
							return
						}
					}
					_ = vs.WriteFrame(sCtx, []byte("SNAPSHOT_DONE"))
				} else {
					_ = vs.WriteFrame(sCtx, append([]byte("FAST:"), data...))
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

	slow, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial slow reader: %v", err)
	}
	defer slow.CloseNow()

	fast, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial fast reader: %v", err)
	}
	defer fast.CloseNow()

	// Slow client triggers 110 snapshot batches (> 96 sendCh) and reads at a deliberately slow pace (5ms/frame).
	// Thanks to TunnelKindCredit backpressure, zero frames drop and relay never kicks slow as overflowing!
	if err := slow.Write(ctx, websocket.MessageBinary, []byte("BIG_SNAPSHOT")); err != nil {
		t.Fatalf("trigger snapshot: %v", err)
	}

	// Meanwhile fast client operates smoothly.
	if err := fast.Write(ctx, websocket.MessageBinary, []byte("hi")); err != nil {
		t.Fatalf("write fast: %v", err)
	}
	if _, fastResp, err := fast.Read(ctx); err != nil || string(fastResp) != "FAST:hi" {
		t.Fatalf("fast client stalled during big snapshot: %q err=%v", fastResp, err)
	}

	// Slow client drains all 110 batches + marker cleanly!
	for i := 0; i < totalBatches; i++ {
		_, b, err := slow.Read(ctx)
		if err != nil {
			t.Fatalf("slow client dropped at batch %d/%d: %v", i, totalBatches, err)
		}
		wantPrefix := fmt.Sprintf("BATCH-%03d-", i)
		if !strings.HasPrefix(string(b), wantPrefix) {
			t.Fatalf("out-of-order batch at %d: got prefix %q", i, string(b[:min(len(b), 12)]))
		}
		time.Sleep(3 * time.Millisecond)
	}
	_, doneMsg, err := slow.Read(ctx)
	if err != nil || string(doneMsg) != "SNAPSHOT_DONE" {
		t.Fatalf("expected SNAPSHOT_DONE, got %q err=%v", doneMsg, err)
	}
}

func TestRelay55MiBSnapshotThrottledClientOverTunnel(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	store, srv, httpSrv := newTestRelay(t, nil)
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	nodeCfg := config.Default()
	nodeCfg.Mode = config.ModeNode
	nodeCfg.DataDir = t.TempDir()
	nodeCfg.RelayURL = wsURL
	nodeCfg.RelayPollIntervalSeconds = 1
	nodeCfg.NodeStatePath = nodeCfg.DataDir + "/node_state.json"
	nodeCfg.Registration = testReg("Heavy Zone 56MiB")
	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, _ = store.SubmitApplication(ctx, id.PubKey, nodeCfg.Registration, "198.51.100.71", 10, 64, 0)
	appRes, _ := store.Approve(ctx, id.NodeID, "")
	code := appRes.Record.Code

	// 224 * 256 KiB = 56 MiB (> 55 MiB review threshold), drained slower than ~25 MiB/s.
	const chunkSize = 256 * 1024
	const totalChunks = 224
	baseChunk := make([]byte, chunkSize)
	for i := range baseChunk {
		baseChunk[i] = byte(i)
	}

	nc := relay.NewNodeClient(&nodeCfg, "", id, logging.NewLogger("error"),
		func(sCtx context.Context, vs *relay.VirtualStream) {
			for {
				data, err := vs.ReadFrame(sCtx)
				if err != nil {
					return
				}
				if string(data) == "HEAVY_ZONE" {
					for i := 0; i < totalChunks; i++ {
						pkt := append([]byte(nil), baseChunk...)
						binary.BigEndian.PutUint32(pkt[0:4], uint32(i))
						if err := vs.WriteFrame(sCtx, pkt); err != nil {
							return
						}
					}
					_ = vs.WriteFrame(sCtx, []byte("HEAVY_DONE"))
				} else {
					_ = vs.WriteFrame(sCtx, append([]byte("ECHO:"), data...))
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

	slow, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial slow: %v", err)
	}
	defer slow.CloseNow()
	slow.SetReadLimit(nodeCfg.MaxMessageBytes + 1024)

	fast, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial fast: %v", err)
	}
	defer fast.CloseNow()

	if err := slow.Write(ctx, websocket.MessageBinary, []byte("HEAVY_ZONE")); err != nil {
		t.Fatalf("trigger HEAVY_ZONE: %v", err)
	}

	if err := fast.Write(ctx, websocket.MessageBinary, []byte("ping")); err != nil {
		t.Fatalf("write fast: %v", err)
	}
	if _, fastResp, err := fast.Read(ctx); err != nil || string(fastResp) != "ECHO:ping" {
		t.Fatalf("fast client failed during 56 MiB transfer: %q err=%v", fastResp, err)
	}

	var totalBytes int64
	for i := 0; i < totalChunks; i++ {
		_, b, err := slow.Read(ctx)
		if err != nil {
			t.Fatalf("56 MiB transfer disconnected at chunk %d/%d (%d MiB): %v", i, totalChunks, totalBytes/(1024*1024), err)
		}
		if len(b) != chunkSize || binary.BigEndian.Uint32(b[0:4]) != uint32(i) {
			t.Fatalf("corrupted chunk %d: len=%d", i, len(b))
		}
		totalBytes += int64(len(b))
		// ~12 ms per 256 KiB caps consumer speed below ~21 MiB/s (<25 MiB/s).
		time.Sleep(12 * time.Millisecond)
	}
	_, doneMsg, err := slow.Read(ctx)
	if err != nil || string(doneMsg) != "HEAVY_DONE" {
		t.Fatalf("expected HEAVY_DONE after 56 MiB, got %q err=%v", doneMsg, err)
	}
	if totalBytes != 56*1024*1024 {
		t.Fatalf("expected 56 MiB received, got %d", totalBytes)
	}
}

func TestRelayEnforcesCreditAndOutboundByteCapAgainstMaliciousNode(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	store, srv, httpSrv := newTestRelay(t, nil)
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, _ = store.SubmitApplication(ctx, id.PubKey, testReg("Evil Flood Node"), "198.51.100.72", 10, 64, 0)
	appRes, _ := store.Approve(ctx, id.NodeID, "")
	code := appRes.Record.Code
	target := relay.RelayTargetFromURL(httpSrv.URL)

	// Connect raw malicious node tunnel manually so it can violate credit limits.
	tConn, _, err := websocket.Dial(ctx, wsURL+"/relay/v1/tunnel", &websocket.DialOptions{Subprotocols: []string{relay.TunnelSubprotocol}})
	if err != nil {
		t.Fatalf("dial tunnel: %v", err)
	}
	defer tConn.CloseNow()
	_, rawChal, _ := tConn.Read(ctx)
	var chal relay.TunnelChallengeMsg
	_ = json.Unmarshal(rawChal, &chal)
	nonceBytes, _ := base64.StdEncoding.DecodeString(chal.Nonce)
	sig := id.Sign(relay.SignTunnelAuthPayload(target, nonceBytes, id.NodeID))
	authBytes, _ := json.Marshal(relay.TunnelAuthMsg{
		Type:            "auth",
		Version:         1,
		RelayTarget:     target,
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           chal.Nonce,
		SignatureBase64: base64.StdEncoding.EncodeToString(sig),
	})
	_ = tConn.Write(ctx, websocket.MessageText, authBytes)
	_, _, err = tConn.Read(ctx) // TunnelReadyMsg
	if err != nil {
		t.Fatalf("read tunnel ready: %v", err)
	}

	// Open a room client that intentionally never drains fast while malicious node blasts beyond initial credit window (32).
	cli, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
	if err != nil {
		t.Fatalf("dial room client: %v", err)
	}
	defer cli.CloseNow()

	// Wait for TunnelKindOpen from relay.
	var openStreamID uint64
	for openStreamID == 0 {
		_, fBytes, rErr := tConn.Read(ctx)
		if rErr != nil {
			t.Fatalf("read tunnel open: %v", rErr)
		}
		f, _ := relay.DecodeTunnelFrame(fBytes)
		if f.Kind == relay.TunnelKindOpen {
			openStreamID = f.StreamID
		}
	}

	// Blast 60 x 512 KiB frames (~30 MiB > 24 MiB cap AND > 32 initial credits) WITHOUT reading any TunnelKindCredit!
	bigPayload := make([]byte, 512*1024)
	for i := 0; i < 60; i++ {
		if wErr := tConn.Write(ctx, websocket.MessageBinary, relay.EncodeTunnelFrame(openStreamID, relay.TunnelKindData, bigPayload)); wErr != nil {
			break
		}
	}

	// Expect relay to emit TunnelKindClose with flow-control / byte-limit reason without exhausting relay memory!
	closedByRelay := false
	for i := 0; i < 64 && !closedByRelay; i++ {
		_, fBytes, rErr := tConn.Read(ctx)
		if rErr != nil {
			break
		}
		f, _ := relay.DecodeTunnelFrame(fBytes)
		if f.Kind == relay.TunnelKindClose && f.StreamID == openStreamID {
			_, reason, _ := relay.DecodeCloseStream(f.Payload)
			if strings.Contains(reason, "flow control") || strings.Contains(reason, "byte limit") {
				closedByRelay = true
			}
		}
	}
	if !closedByRelay || len(srv.OnlineStats()) == 0 {
		t.Fatalf("expected relay to close credit-violating stream while keeping stats alive (closed=%v)", closedByRelay)
	}
}

type testVirtualStreamAdapter struct {
	vs *relay.VirtualStream
}

func (a *testVirtualStreamAdapter) ReadFrame(ctx context.Context) ([]byte, error) {
	return a.vs.ReadFrame(ctx)
}

func (a *testVirtualStreamAdapter) WriteFrame(ctx context.Context, data []byte) error {
	return a.vs.WriteFrame(ctx, data)
}

func (a *testVirtualStreamAdapter) Close(code websocket.StatusCode, reason string) error {
	return a.vs.Close(uint16(code), reason)
}

func (a *testVirtualStreamAdapter) CloseNow() error {
	return a.vs.Close(uint16(websocket.StatusGoingAway), "closed")
}

func TestRelayUpdatePushSplitUnderFullHubTunnel(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	// Tight MaxMessageBytes so a MsgCreate near the limit would inflate UpdatePush > MaxMessageBytes+1024 if unsplit!
	const tightMaxMsg = int64(16384)
	store, srv, httpSrv := newTestRelay(t, func(c *config.Config) {
		c.MaxMessageBytes = tightMaxMsg
	})
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	dir := t.TempDir()
	nodeCfg := config.Default()
	nodeCfg.Mode = config.ModeNode
	nodeCfg.DataDir = dir
	nodeCfg.RelayURL = wsURL
	nodeCfg.RelayPollIntervalSeconds = 1
	nodeCfg.NodeStatePath = filepath.Join(dir, "node_state.json")
	nodeCfg.DBPath = filepath.Join(dir, "graffiti.db")
	nodeCfg.WhitelistPath = filepath.Join(dir, "whitelist.json")
	nodeCfg.AdminsPath = filepath.Join(dir, "admins.json")
	nodeCfg.MirrorsPath = filepath.Join(dir, "mirrors.json")
	nodeCfg.MaxMessageBytes = tightMaxMsg
	nodeCfg.MaxLayersPerDrawing = 512
	nodeCfg.Registration = testReg("UpdatePush Split Tunnel")

	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, _ = store.SubmitApplication(ctx, id.PubKey, nodeCfg.Registration, "198.51.100.73", 10, 64, 0)
	appRes, _ := store.Approve(ctx, id.NodeID, "")
	code := appRes.Record.Code

	st, err := storage.Open(ctx, nodeCfg.DBPath)
	if err != nil {
		t.Fatalf("storage.Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wl, _ := auth.NewWhitelistStore(nodeCfg.WhitelistPath)
	alexUUIDStr := "11111111-1111-1111-1111-111111111111"
	alexUUIDBytes := [16]byte{0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x11}
	steveUUIDStr := "22222222-2222-2222-2222-222222222222"
	steveUUIDBytes := [16]byte{0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22}
	_, _, _ = wl.Add(alexUUIDStr, "AlexLongName123")
	_, _, _ = wl.Add(steveUUIDStr, "SteveSubscriber")

	mr, _ := mirrors.NewStore(nodeCfg.MirrorsPath)
	_, _ = mr.Add("smp", []string{"play.smp.test:25565"})

	sessions := auth.NewSessionStore(time.Hour, 2*time.Hour)
	alexTok, _ := sessions.Issue(alexUUIDStr, alexUUIDBytes, "AlexLongName123")
	steveTok, _ := sessions.Issue(steveUUIDStr, steveUUIDBytes, "SteveSubscriber")

	hub := ws.NewHub(&nodeCfg, logging.NewLogger("error"), st, wl, nil, sessions, mr, nil)
	hub.SetIdentity(id)
	hub.SetNodeMetadata(code, nodeCfg.Registration.NodeName, 16)

	nc := relay.NewNodeClient(&nodeCfg, "", id, logging.NewLogger("error"),
		func(sCtx context.Context, vs *relay.VirtualStream) {
			hub.ServeStream(sCtx, &testVirtualStreamAdapter{vs: vs}, vs.ClientAddr)
		}, nil)
	ncCtx, ncCancel := context.WithCancel(ctx)
	defer ncCancel()
	go nc.Run(ncCtx)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) && len(srv.OnlineStats()) == 0 {
		time.Sleep(20 * time.Millisecond)
	}

	dialAndAuth := func(uuidBytes [16]byte, tok string) (*websocket.Conn, *e2e.Session) {
		c, _, dErr := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{Subprotocols: []string{"graffiti.v1"}})
		if dErr != nil {
			t.Fatalf("dial room: %v", dErr)
		}
		ci, _ := e2e.NewClientInitiator(code)
		_ = c.Write(ctx, websocket.MessageBinary, protocol.EncodeE2EInit(1, protocol.E2EInitMsg{
			ClientEcdhPub: [32]byte(ci.ClientEcdhPub), ClientRandom: [16]byte(ci.ClientRandom),
			RoomCode: code, MinVersion: protocol.ProtocolMinVersion, MaxVersion: protocol.ProtocolVersion,
		}))
		_, rawResp, _ := c.Read(ctx)
		rf, _ := protocol.DecodeFrame(rawResp)
		sess, cErr := ci.Complete(rf.Payload[0:32], rf.Payload[32:64], rf.Payload[64:80], rf.Payload[80:144], rf.Version)
		if cErr != nil {
			t.Fatalf("ci.Complete: %v", cErr)
		}

		writeEnc := func(plain []byte) {
			seq, ct, _ := sess.SealWithHeader(protocol.ProtocolVersion, protocol.MsgEncrypted, 0, 0, plain)
			_ = c.Write(ctx, websocket.MessageBinary, protocol.EncodeEncrypted(0, seq, ct))
		}
		readEnc := func() protocol.Frame {
			_, d, rErr := c.Read(ctx)
			if rErr != nil {
				t.Fatalf("readEnc: %v", rErr)
			}
			outF, _ := protocol.DecodeFrame(d)
			enc, _ := protocol.DecodeEncrypted(outF.Payload)
			pt, oErr := sess.OpenWithHeader(outF.Version, outF.Type, outF.Flags, outF.RequestID, enc.Seq, enc.Ciphertext)
			if oErr != nil {
				t.Fatalf("Open: %v", oErr)
			}
			inF, _ := protocol.DecodeFrame(pt)
			return inF
		}

		var hBuf bytes.Buffer
		_ = binary.Write(&hBuf, binary.BigEndian, uint16(len("0.4.1")))
		hBuf.WriteString("0.4.1")
		_ = binary.Write(&hBuf, binary.BigEndian, protocol.ProtocolMinVersion)
		_ = binary.Write(&hBuf, binary.BigEndian, protocol.ProtocolVersion)
		writeEnc(protocol.EncodeFrame(protocol.MsgHello, 1, hBuf.Bytes()))
		_ = readEnc() // AuthChallenge

		var aBuf bytes.Buffer
		aBuf.WriteByte(protocol.AuthModeToken)
		aBuf.Write(uuidBytes[:])
		_ = binary.Write(&aBuf, binary.BigEndian, uint16(len(tok)))
		aBuf.WriteString(tok)
		writeEnc(protocol.EncodeFrame(protocol.MsgAuth, 2, aBuf.Bytes()))
		ack := readEnc()
		if ack.Type != protocol.MsgAuthAck {
			t.Fatalf("expected AuthAck, got %+v", ack)
		}

		var wc bytes.Buffer
		writeS := func(s string) {
			_ = binary.Write(&wc, binary.BigEndian, uint16(len(s)))
			wc.WriteString(s)
		}
		writeS("play.smp.test:25565")
		writeS("minecraft:overworld")
		writeS("minecraft:overworld")
		_ = binary.Write(&wc, binary.BigEndian, int64(42))
		writeS("")
		wc.WriteByte(1)
		_ = binary.Write(&wc, binary.BigEndian, uint16(0))
		writeEnc(protocol.EncodeFrame(protocol.MsgWorldContext, 3, wc.Bytes()))
		_ = readEnc() // ContextAck

		var sub bytes.Buffer
		_ = binary.Write(&sub, binary.BigEndian, int32(-10))
		_ = binary.Write(&sub, binary.BigEndian, int32(20))
		_ = binary.Write(&sub, binary.BigEndian, int32(-10))
		_ = binary.Write(&sub, binary.BigEndian, int32(20))
		writeEnc(protocol.EncodeFrame(protocol.MsgSubscribe, 4, sub.Bytes()))
		_ = readEnc() // empty initial Snapshot

		return c, sess
	}

	alexConn, alexSess := dialAndAuth(alexUUIDBytes, alexTok.Token)
	defer alexConn.CloseNow()
	steveConn, steveSess := dialAndAuth(steveUUIDBytes, steveTok.Token)
	defer steveConn.CloseNow()

	// Build a valid MsgCreate of 135 layers (~14.5 KiB < 16 KiB tightMaxMsg) whose combined UpdatePush (~22 KiB)
	// WOULD EXCEED tightMaxMsg+1024 (17408 bytes) and tear down the tunnel if sent unsplit!
	raw4 := make([]byte, 4*4*4)
	for i := 0; i < len(raw4); i += 4 {
		raw4[i], raw4[i+3] = 255, 255
	}
	var zb bytes.Buffer
	zw := zlib.NewWriter(&zb)
	_, _ = zw.Write(raw4)
	_ = zw.Close()
	tex4 := zb.Bytes()

	const layerCount = 135
	var cBuf bytes.Buffer
	_ = binary.Write(&cBuf, binary.BigEndian, uint16(layerCount))
	qv := storage.MakeUnitFaceQuadVerts(2)
	for i := 0; i < layerCount; i++ {
		_ = binary.Write(&cBuf, binary.BigEndian, int32(i))
		_ = binary.Write(&cBuf, binary.BigEndian, int32(64))
		_ = binary.Write(&cBuf, binary.BigEndian, int32(1))
		_ = binary.Write(&cBuf, binary.BigEndian, uint16(0))
		cBuf.WriteByte(2)
		cBuf.Write(qv[:])
		cBuf.WriteByte(storage.TexelFormatRGBA8BinaryAlpha)
		_ = binary.Write(&cBuf, binary.BigEndian, uint16(4))
		_ = binary.Write(&cBuf, binary.BigEndian, uint16(4))
		_ = binary.Write(&cBuf, binary.BigEndian, int64(1))
		_ = binary.Write(&cBuf, binary.BigEndian, uint32(len(tex4)))
		cBuf.Write(tex4)
	}
	createFrame := protocol.EncodeFrame(protocol.MsgCreate, 10, cBuf.Bytes())
	if len(createFrame) >= int(tightMaxMsg) {
		t.Fatalf("test setup error: createFrame %d >= tightMaxMsg %d", len(createFrame), tightMaxMsg)
	}
	seqC, ctC, _ := alexSess.SealWithHeader(protocol.ProtocolVersion, protocol.MsgEncrypted, 0, 0, createFrame)
	if err := alexConn.Write(ctx, websocket.MessageBinary, protocol.EncodeEncrypted(0, seqC, ctC)); err != nil {
		t.Fatalf("send MsgCreate: %v", err)
	}

	readPlain := func(c *websocket.Conn, s *e2e.Session) protocol.Frame {
		_, d, rErr := c.Read(ctx)
		if rErr != nil {
			t.Fatalf("Read failed (tunnel died?): %v", rErr)
		}
		outF, _ := protocol.DecodeFrame(d)
		enc, _ := protocol.DecodeEncrypted(outF.Payload)
		pt, oErr := s.OpenWithHeader(outF.Version, outF.Type, outF.Flags, outF.RequestID, enc.Seq, enc.Ciphertext)
		if oErr != nil {
			t.Fatalf("Open failed: %v", oErr)
		}
		f, _ := protocol.DecodeFrame(pt)
		return f
	}

	// Alex gets CreateAck + split UpdatePush batches totaling 135 layers.
	gotAck := false
	alexLayers := 0
	for !gotAck || alexLayers < layerCount {
		f := readPlain(alexConn, alexSess)
		switch f.Type {
		case protocol.MsgCreateAck:
			gotAck = true
		case protocol.MsgUpdatePush:
			alexLayers += int(binary.BigEndian.Uint32(f.Payload[0:4]))
		default:
			t.Fatalf("unexpected Alex frame: %+v", f)
		}
	}

	// Steve receives ALL 135 layers across split UpdatePush batches while tunnel remains ONLINE!
	steveBatches := 0
	steveLayers := 0
	for steveLayers < layerCount {
		f := readPlain(steveConn, steveSess)
		if f.Type != protocol.MsgUpdatePush {
			t.Fatalf("expected UpdatePush for Steve, got %+v", f)
		}
		steveBatches++
		steveLayers += int(binary.BigEndian.Uint32(f.Payload[0:4]))
	}
	if steveBatches < 2 {
		t.Fatalf("expected UpdatePush split into >=2 batches over tunnel, got %d", steveBatches)
	}
	if len(srv.OnlineStats()) != 1 {
		t.Fatalf("expected relay tunnel still online after near-limit Create/UpdatePush, stats=%+v", srv.OnlineStats())
	}
}

func TestRelayPerNodePerIPLimitPreventsSlotExhaustion(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	store, srv, httpSrv := newTestRelay(t, func(c *config.Config) {
		c.RelayMaxClientsPerIP = 16
		c.RelayMaxClientsPerNodePerIP = 2
	})
	wsURL := "ws" + strings.TrimPrefix(httpSrv.URL, "http")

	nodeCfg := config.Default()
	nodeCfg.Mode = config.ModeNode
	nodeCfg.DataDir = t.TempDir()
	nodeCfg.RelayURL = wsURL
	nodeCfg.RelayPollIntervalSeconds = 1
	nodeCfg.NodeStatePath = nodeCfg.DataDir + "/node_state.json"
	nodeCfg.Registration = testReg("PerNodeIP Cap Node")
	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, _ = store.SubmitApplication(ctx, id.PubKey, nodeCfg.Registration, "198.51.100.80", 10, 64, 0)
	appRes, _ := store.Approve(ctx, id.NodeID, "")
	code := appRes.Record.Code

	nc := relay.NewNodeClient(&nodeCfg, "", id, logging.NewLogger("error"),
		func(sCtx context.Context, vs *relay.VirtualStream) {
			<-sCtx.Done()
		}, nil)
	ncCtx, ncCancel := context.WithCancel(ctx)
	defer ncCancel()
	go nc.Run(ncCtx)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) && len(srv.OnlineStats()) == 0 {
		time.Sleep(20 * time.Millisecond)
	}

	// Open 2 streams from IP1 -> allowed; 3rd from IP1 must fail with ErrRateLimited before filling node slots (10).
	c1, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   map[string][]string{"X-Forwarded-For": {"198.51.100.1"}},
	})
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.CloseNow()
	c2, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   map[string][]string{"X-Forwarded-For": {"198.51.100.1"}},
	})
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.CloseNow()

	c3, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   map[string][]string{"X-Forwarded-For": {"198.51.100.1"}},
	})
	if err == nil {
		defer c3.CloseNow()
		_, errBytes, rErr := c3.Read(ctx)
		if rErr != nil {
			t.Fatalf("expected ErrRateLimited frame on 3rd conn from same IP, got read err %v", rErr)
		}
		f, _ := protocol.DecodeFrame(errBytes)
		if f.Type != protocol.MsgError {
			t.Fatalf("expected MsgError on per-node per-IP rejection, got %+v", f)
		}
	}

	// Distinct IP2 must STILL be able to connect cleanly because node slots are NOT exhausted!
	c4, _, err := websocket.Dial(ctx, wsURL+"/ws/room/"+code, &websocket.DialOptions{
		Subprotocols: []string{"graffiti.v1"},
		HTTPHeader:   map[string][]string{"X-Forwarded-For": {"198.51.100.2"}},
	})
	if err != nil {
		t.Fatalf("distinct IP2 blocked despite per-node IP limit: %v", err)
	}
	_ = c4.CloseNow()
}

func TestRelayPublicHostAuthoritativeValidation(t *testing.T) {
	ctx := context.Background()
	store, err := relay.OpenStore(ctx, t.TempDir()+"/relay.db")
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer func() { _ = store.Close() }()

	cfg := config.Default()
	cfg.Mode = config.ModeRelay
	cfg.RelayPublicHost = "grfft.mooo.com:8443"
	srv := relay.NewServer(&cfg, logging.NewLogger("error"), store)
	httpSrv := httptest.NewServer(srv.Handler())
	defer httpSrv.Close()

	chalResp, err := http.Get(httpSrv.URL + "/relay/v1/challenge")
	if err != nil || chalResp.StatusCode != http.StatusOK {
		t.Fatalf("GET challenge failed: err=%v resp=%+v", err, chalResp)
	}
	var ch relay.ChallengeResponse
	_ = json.NewDecoder(chalResp.Body).Decode(&ch)
	_ = chalResp.Body.Close()

	id, _ := e2e.GenerateEphemeralIdentity()
	reg := testReg("PublicHost Node")

	// Spoofed HTTP Host header ("evil.example:8443") MUST NOT bypass configured RelayPublicHost!
	evilBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     "evil.example:8443",
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload("evil.example:8443", ch.Nonce, id.NodeID, reg.Hash()))),
	})
	evilReq, _ := http.NewRequest(http.MethodPost, httpSrv.URL+"/relay/v1/apply", bytes.NewReader(evilBody))
	evilReq.Header.Set("Content-Type", "application/json")
	evilReq.Host = "evil.example:8443"
	evilResp, err := http.DefaultClient.Do(evilReq)
	if err != nil {
		t.Fatalf("POST spoofed Host apply: %v", err)
	}
	_ = evilResp.Body.Close()
	if evilResp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 when RelayPublicHost is set and request signs spoofed Host header, got %d", evilResp.StatusCode)
	}

	// Signature bound to authoritative RelayPublicHost succeeds even when internal proxy rewrites r.Host!
	goodBody, _ := json.Marshal(relay.ApplyRequest{
		RelayTarget:     "grfft.mooo.com:8443",
		NodeID:          id.NodeID,
		PublicKeyBase64: id.PubKeyBase64(),
		Nonce:           ch.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(id.Sign(relay.SignApplyPayload("grfft.mooo.com:8443", ch.Nonce, id.NodeID, reg.Hash()))),
	})
	goodReq, _ := http.NewRequest(http.MethodPost, httpSrv.URL+"/relay/v1/apply", bytes.NewReader(goodBody))
	goodReq.Header.Set("Content-Type", "application/json")
	goodReq.Host = "relay-internal:8080"
	goodResp, err := http.DefaultClient.Do(goodReq)
	if err != nil {
		t.Fatalf("POST authoritative RelayPublicHost apply: %v", err)
	}
	_ = goodResp.Body.Close()
	if goodResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 when signing configured RelayPublicHost despite rewritten internal Host header, got %d", goodResp.StatusCode)
	}
}
