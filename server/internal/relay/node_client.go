package relay

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
)

const (
	streamInitialCreditWindow = 12
	virtualStreamRecvQueue    = 128
)

// VirtualStream представляет один входящий поток игрока, мультиплексированный внутри WSS-туннеля.
type VirtualStream struct {
	StreamID   uint64
	ClientAddr string
	client     *NodeClient
	tunnelCtx  context.Context

	recvCh       chan []byte
	closeOnce    sync.Once
	closedCh     chan struct{}
	creditMu     sync.Mutex
	credits      int
	creditWakeCh chan struct{}

	mu          sync.Mutex
	closeStatus uint16
	closeReason string
}

func (vs *VirtualStream) addCredits(delta uint32) {
	if delta == 0 {
		return
	}
	vs.creditMu.Lock()
	vs.credits += int(delta)
	if vs.credits > streamInitialCreditWindow*4 {
		vs.credits = streamInitialCreditWindow * 4
	}
	vs.creditMu.Unlock()
	if vs.creditWakeCh != nil {
		select {
		case vs.creditWakeCh <- struct{}{}:
		default:
		}
	}
}

func (vs *VirtualStream) acquireCredit(ctx context.Context) error {
	for {
		select {
		case <-vs.closedCh:
			return errors.New("stream closed")
		case <-ctx.Done():
			return ctx.Err()
		default:
		}
		if vs.tunnelCtx != nil {
			if err := vs.tunnelCtx.Err(); err != nil {
				return errors.New("tunnel closed")
			}
		}

		vs.creditMu.Lock()
		if vs.credits > 0 {
			vs.credits--
			vs.creditMu.Unlock()
			return nil
		}
		vs.creditMu.Unlock()

		var tunnelDone <-chan struct{}
		if vs.tunnelCtx != nil {
			tunnelDone = vs.tunnelCtx.Done()
		}
		select {
		case <-vs.closedCh:
			return errors.New("stream closed")
		case <-ctx.Done():
			return ctx.Err()
		case <-tunnelDone:
			return errors.New("tunnel closed")
		case <-vs.creditWakeCh:
		}
	}
}

func (vs *VirtualStream) deliverData(data []byte) {
	cp := append([]byte(nil), data...)
	select {
	case <-vs.closedCh:
		return
	default:
	}
	select {
	case vs.recvCh <- cp:
	default:
		// Переполнение буфера чтения конкретного потока: закрываем поток вместо блокировки туннеля.
		_ = vs.Close(uint16(websocket.StatusPolicyViolation), "stream receive overflow")
	}
}

func (vs *VirtualStream) ReadFrame(ctx context.Context) ([]byte, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case data := <-vs.recvCh:
		return data, nil
	case <-vs.closedCh:
		return nil, errors.New("stream closed")
	}
}

func (vs *VirtualStream) WriteFrame(ctx context.Context, data []byte) error {
	if err := vs.acquireCredit(ctx); err != nil {
		return err
	}
	if !vs.client.enqueueTunnelCtx(ctx, vs.closedCh, EncodeTunnelFrame(vs.StreamID, TunnelKindData, data)) {
		return errors.New("tunnel unavailable")
	}
	return nil
}

func (vs *VirtualStream) Close(wsCode uint16, reason string) error {
	vs.closeLocalOnly(wsCode, reason)
	vs.client.detachStream(vs.StreamID)
	vs.client.enqueueCloseCtrl(EncodeCloseStream(vs.StreamID, wsCode, reason))
	return nil
}

func (vs *VirtualStream) closeLocalOnly(wsCode uint16, reason string) {
	vs.closeOnce.Do(func() {
		vs.mu.Lock()
		vs.closeStatus = wsCode
		vs.closeReason = reason
		vs.mu.Unlock()
		close(vs.closedCh)
	})
}

// NodeStateFile хранит локально сохранённый статус заявки и хэш последней отправленной анкеты.
type NodeStateFile struct {
	SubmittedHash string `json:"submitted_hash"`
	LastStatus    string `json:"last_status"`
	LastCode      string `json:"last_code"`
	LastNodeName  string `json:"last_node_name"`
	RejectReason  string `json:"reject_reason,omitempty"`
	BanReason     string `json:"ban_reason,omitempty"`
	MaxClients    int    `json:"max_clients,omitempty"`
}

// NodeMetadataUpdate описывает актуальное состояние одобренного узла.
type NodeMetadataUpdate struct {
	Code       string
	NodeName   string
	MaxClients int
}

// NodeClient управляет регистрацией узла на релее и постоянным WSS-туннелем после одобрения.
type NodeClient struct {
	cfg        *config.Config
	configPath string
	identity   *e2e.Identity
	log        *slog.Logger
	httpClient *http.Client

	onStream func(ctx context.Context, stream *VirtualStream)
	onMeta   func(meta NodeMetadataUpdate)

	mu            sync.RWMutex
	state         NodeStateFile
	tunnelOnline  bool
	activeTunnel  *websocket.Conn
	ctrlCh        chan []byte
	sendCh        chan []byte
	ctrlWakeCh    chan struct{}
	pendingCtrlMu sync.Mutex
	pendingCtrls  [][]byte
	streams       map[uint64]*VirtualStream
	warnedDirty   bool
	loggedWaitCfg bool
	lastLogSig    string
}

// NewNodeClient создаёт клиент туннеля и регистрации для --mode=node.
func NewNodeClient(
	cfg *config.Config,
	configPath string,
	identity *e2e.Identity,
	log *slog.Logger,
	onStream func(ctx context.Context, stream *VirtualStream),
	onMeta func(meta NodeMetadataUpdate),
) *NodeClient {
	nc := &NodeClient{
		cfg:        cfg,
		configPath: configPath,
		identity:   identity,
		log:        log,
		httpClient: &http.Client{Timeout: 15 * time.Second},
		onStream:   onStream,
		onMeta:     onMeta,
		streams:    make(map[uint64]*VirtualStream),
	}
	nc.loadState()
	return nc
}

func (nc *NodeClient) relayTargetHost() string {
	if nc.cfg == nil {
		return ""
	}
	if target := NormalizeRelayTarget(nc.cfg.RelayTarget); target != "" {
		return target
	}
	return RelayTargetFromURL(nc.cfg.RelayURL)
}

func (nc *NodeClient) loadState() {
	raw, err := os.ReadFile(nc.cfg.NodeStatePath)
	if err != nil {
		return
	}
	var st NodeStateFile
	if err := json.Unmarshal(raw, &st); err == nil {
		nc.mu.Lock()
		nc.state = st
		nc.mu.Unlock()
	}
}

func (nc *NodeClient) saveState() {
	nc.mu.RLock()
	st := nc.state
	nc.mu.RUnlock()

	if err := os.MkdirAll(filepath.Dir(nc.cfg.NodeStatePath), 0o755); err != nil {
		return
	}
	b, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return
	}
	b = append(b, '\n')
	tmp, err := os.CreateTemp(filepath.Dir(nc.cfg.NodeStatePath), ".tmp-state-*")
	if err != nil {
		return
	}
	tmpPath := tmp.Name()
	defer func() { _ = os.Remove(tmpPath) }()
	if _, err := tmp.Write(b); err != nil {
		_ = tmp.Close()
		return
	}
	_ = tmp.Close()
	_ = os.Rename(tmpPath, nc.cfg.NodeStatePath)
}

// SnapshotMeta возвращает последние известные код, название и лимит узла.
func (nc *NodeClient) SnapshotMeta() NodeMetadataUpdate {
	nc.mu.RLock()
	defer nc.mu.RUnlock()
	return NodeMetadataUpdate{
		Code:       nc.state.LastCode,
		NodeName:   nc.state.LastNodeName,
		MaxClients: nc.state.MaxClients,
	}
}

// StatusSummary форматирует текущий статус подключения к релею для CLI/ctl.
func (nc *NodeClient) StatusSummary() string {
	nc.mu.RLock()
	st := nc.state
	online := nc.tunnelOnline
	activeStreams := len(nc.streams)
	nc.mu.RUnlock()

	var b strings.Builder
	fmt.Fprintf(&b, "Node ID: %s\n", nc.identity.NodeID)
	fmt.Fprintf(&b, "Key Fingerprint: %s\n", nc.identity.InviteFingerprint())
	fmt.Fprintf(&b, "Relay URL: %s\n", nc.cfg.RelayURL)
	fmt.Fprintf(&b, "Status: %s (tunnel_online=%v, streams=%d)\n", nonEmpty(st.LastStatus, "unregistered"), online, activeStreams)
	if st.LastCode != "" {
		fmt.Fprintf(&b, "Invite Code: %s\n", nc.identity.InviteCode(st.LastCode))
		fmt.Fprintf(&b, "Room Code: %s\n", st.LastCode)
	}
	if st.LastNodeName != "" {
		fmt.Fprintf(&b, "Approved Name: %s\n", st.LastNodeName)
	}
	if st.MaxClients > 0 {
		fmt.Fprintf(&b, "Max Clients: %d\n", st.MaxClients)
	}
	if st.RejectReason != "" {
		fmt.Fprintf(&b, "Reject Reason: %s\n", st.RejectReason)
	}
	if st.BanReason != "" {
		fmt.Fprintf(&b, "Ban Reason: %s\n", st.BanReason)
	}
	return strings.TrimRight(b.String(), "\n")
}

// SubmitOrUpdate отправляет заявку в релей. При manual=true и неизменённой анкете повторную отправку не делает.
func (nc *NodeClient) SubmitOrUpdate(ctx context.Context, manual bool) (string, error) {
	reg, err := config.ReloadRegistration(nc.cfg, nc.configPath)
	if err != nil {
		// В тестах без config.json на диске берём анкету из cfg.
		reg = nc.cfg.Registration.Normalized()
	}
	validReg, err := reg.Validate()
	if err != nil {
		return "", fmt.Errorf("registration in config.json is incomplete/invalid: %w", err)
	}
	regHash := validReg.Hash()

	nc.mu.RLock()
	st := nc.state
	nc.mu.RUnlock()

	if manual && st.SubmittedHash == regHash && st.LastStatus != "" && st.LastStatus != "unregistered" {
		return fmt.Sprintf("Registration in config.json has not changed since last submission (status=%s).", st.LastStatus), nil
	}

	resp, err := nc.sendApply(ctx, validReg)
	if err != nil {
		return "", err
	}
	nc.applyStatusResponse(resp, regHash)

	switch resp.Status {
	case StatusApproved:
		invite := nc.identity.InviteCode(resp.Code)
		if resp.HasPendingUpdate {
			return fmt.Sprintf("Update application submitted for approved node [%s] (%s); old data remains active until relay admin approves.",
				invite, approvedNameOr(resp, validReg.NodeName)), nil
		}
		return fmt.Sprintf("Node approved! Invite Code: %s | Name: %s", invite, approvedNameOr(resp, validReg.NodeName)), nil
	case StatusPending:
		return fmt.Sprintf("Application submitted and waiting for relay approval (node_id=%s).", nc.identity.NodeID), nil
	default:
		return fmt.Sprintf("Relay responded with status=%s", resp.Status), nil
	}
}

// Run запускает основной цикл регистрации, опроса статуса и поддержания туннеля до отмены ctx.
func (nc *NodeClient) Run(ctx context.Context) {
	backoff := 2 * time.Second
	pollInterval := time.Duration(nc.cfg.RelayPollIntervalSeconds) * time.Second
	if pollInterval < time.Second {
		pollInterval = 30 * time.Second
	}

	for {
		if ctx.Err() != nil {
			return
		}

		reg, err := config.ReloadRegistration(nc.cfg, nc.configPath)
		if err != nil {
			reg = nc.cfg.Registration.Normalized()
		}

		nc.mu.RLock()
		st := nc.state
		nc.mu.RUnlock()

		// Если статус уже approved и известен, не отправляем автоматически изменившийся config.json!
		if st.LastStatus == StatusApproved && st.LastCode != "" {
			if validReg, vErr := reg.Validate(); vErr == nil && st.SubmittedHash != "" && validReg.Hash() != st.SubmittedHash {
				nc.mu.Lock()
				alreadyWarned := nc.warnedDirty
				nc.warnedDirty = true
				nc.mu.Unlock()
				if !alreadyWarned {
					nc.log.Warn("config.json registration changed after approval; active tunnel keeps approved data. Run 'relay resubmit' or restart with '--resubmit' to submit an update.",
						"node_id", nc.identity.NodeID, "code", st.LastCode)
				}
			}
			// Открываем постоянный WSS-туннель.
			startedAt := time.Now()
			err := nc.runTunnelOnce(ctx)
			if ctx.Err() != nil {
				return
			}
			if time.Since(startedAt) > 30*time.Second {
				backoff = 2 * time.Second
			}
			nc.log.Warn("relay tunnel ended, will reconnect/recheck", "err", err, "retry_in", backoff)
			// После разрыва проверим актуальный статус на релее (вдруг узел revoked/banned).
			if fresh, sErr := nc.pollStatus(ctx); sErr == nil {
				nc.applyStatusResponse(fresh, "")
			}
			if !sleepCtx(ctx, backoff) {
				return
			}
			backoff = minDuration(backoff*2, 60*time.Second)
			continue
		}

		// Пока узел ещё не одобрен (unregistered / pending / rejected / banned).
		backoff = 2 * time.Second
		if validReg, vErr := reg.Validate(); vErr == nil {
			regHash := validReg.Hash()
			nc.mu.Lock()
			nc.loggedWaitCfg = false
			nc.mu.Unlock()

			shouldApply := st.LastStatus == "" || st.LastStatus == "unregistered" ||
				(st.LastStatus == StatusRejected && st.SubmittedHash != regHash)

			if shouldApply {
				resp, applyErr := nc.sendApply(ctx, validReg)
				if applyErr != nil {
					nc.log.Warn("failed to submit node registration to relay", "err", applyErr, "node_id", nc.identity.NodeID)
				} else {
					nc.applyStatusResponse(resp, regHash)
					nc.logRegistrationState(resp)
					if resp.Status == StatusApproved {
						continue
					}
				}
			} else {
				resp, statusErr := nc.pollStatus(ctx)
				if statusErr != nil {
					nc.log.Warn("failed to poll relay registration status", "err", statusErr, "node_id", nc.identity.NodeID)
				} else {
					nc.applyStatusResponse(resp, "")
					nc.logRegistrationState(resp)
					if resp.Status == StatusApproved {
						continue
					}
				}
			}
		} else {
			nc.mu.Lock()
			logged := nc.loggedWaitCfg
			nc.loggedWaitCfg = true
			nc.mu.Unlock()
			if !logged {
				nc.log.Info("waiting for node registration details in config.json",
					"node_id", nc.identity.NodeID,
					"config_dir", nc.cfg.DataDir,
					"reason", vErr.Error(),
					"hint", "fill registration.node_name, registration.contact, registration.purpose, registration.audience",
				)
			}
			if !sleepCtx(ctx, minDuration(pollInterval, 5*time.Second)) {
				return
			}
			continue
		}

		wait := pollInterval
		nc.mu.RLock()
		curStatus := nc.state.LastStatus
		nc.mu.RUnlock()
		if curStatus == StatusBanned {
			wait = maxDuration(pollInterval, 5*time.Minute)
		}
		if !sleepCtx(ctx, wait) {
			return
		}
	}
}

func (nc *NodeClient) logRegistrationState(resp NodeStatusResponse) {
	sig := fmt.Sprintf("%s|%s|%s|%s", resp.Status, resp.Code, resp.RejectReason, resp.BanReason)
	nc.mu.Lock()
	unchanged := nc.lastLogSig == sig
	nc.lastLogSig = sig
	nc.mu.Unlock()
	if unchanged && resp.Status != StatusApproved {
		return
	}
	switch resp.Status {
	case StatusPending:
		nc.log.Info("relay application pending approval", "node_id", nc.identity.NodeID)
	case StatusRejected:
		nc.log.Warn("relay application rejected; update config.json registration to resubmit",
			"node_id", nc.identity.NodeID, "reason", resp.RejectReason)
	case StatusBanned:
		nc.log.Error("node banned on relay", "node_id", nc.identity.NodeID, "reason", resp.BanReason)
	case StatusApproved:
		nc.log.Info("node approved by relay",
			"node_id", nc.identity.NodeID,
			"invite_code", nc.identity.InviteCode(resp.Code),
			"code", resp.Code,
			"name", approvedNameOr(resp, ""),
			"max_clients", resp.MaxClients,
		)
	}
}

func (nc *NodeClient) applyStatusResponse(resp NodeStatusResponse, submittedHash string) {
	nc.mu.Lock()
	if submittedHash != "" {
		nc.state.SubmittedHash = submittedHash
		nc.warnedDirty = false
	}
	if resp.Status != "" {
		nc.state.LastStatus = resp.Status
	}
	nc.state.LastCode = resp.Code
	nc.state.RejectReason = resp.RejectReason
	nc.state.BanReason = resp.BanReason
	if resp.MaxClients > 0 {
		nc.state.MaxClients = resp.MaxClients
	}
	if resp.Approved != nil && resp.Approved.NodeName != "" {
		nc.state.LastNodeName = resp.Approved.NodeName
	}
	meta := NodeMetadataUpdate{
		Code:       nc.state.LastCode,
		NodeName:   nc.state.LastNodeName,
		MaxClients: nc.state.MaxClients,
	}
	nc.mu.Unlock()
	nc.saveState()
	if nc.onMeta != nil {
		nc.onMeta(meta)
	}
}

func (nc *NodeClient) httpBaseURL() string {
	u := nc.cfg.RelayURL
	if strings.HasPrefix(u, "wss://") {
		return "https://" + strings.TrimPrefix(u, "wss://")
	}
	if strings.HasPrefix(u, "ws://") {
		return "http://" + strings.TrimPrefix(u, "ws://")
	}
	return u
}

func (nc *NodeClient) fetchChallenge(ctx context.Context) (ChallengeResponse, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, nc.httpBaseURL()+"/relay/v1/challenge", nil)
	if err != nil {
		return ChallengeResponse{}, err
	}
	resp, err := nc.httpClient.Do(req)
	if err != nil {
		return ChallengeResponse{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 2048))
		return ChallengeResponse{}, fmt.Errorf("challenge HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	var ch ChallengeResponse
	if err := json.NewDecoder(resp.Body).Decode(&ch); err != nil {
		return ChallengeResponse{}, err
	}
	return ch, nil
}

func (nc *NodeClient) sendApply(ctx context.Context, reg config.NodeRegistration) (NodeStatusResponse, error) {
	ch, err := nc.fetchChallenge(ctx)
	if err != nil {
		return NodeStatusResponse{}, err
	}
	target := nc.relayTargetHost()
	payload := ApplyRequest{
		RelayTarget:     target,
		NodeID:          nc.identity.NodeID,
		PublicKeyBase64: nc.identity.PubKeyBase64(),
		Nonce:           ch.Nonce,
		Registration:    reg,
		SignatureBase64: base64.StdEncoding.EncodeToString(nc.identity.Sign(SignApplyPayload(target, ch.Nonce, nc.identity.NodeID, reg.Hash()))),
	}
	return nc.postJSON(ctx, "/relay/v1/apply", payload)
}

func (nc *NodeClient) pollStatus(ctx context.Context) (NodeStatusResponse, error) {
	ch, err := nc.fetchChallenge(ctx)
	if err != nil {
		return NodeStatusResponse{}, err
	}
	target := nc.relayTargetHost()
	payload := StatusRequest{
		RelayTarget:     target,
		NodeID:          nc.identity.NodeID,
		PublicKeyBase64: nc.identity.PubKeyBase64(),
		Nonce:           ch.Nonce,
		SignatureBase64: base64.StdEncoding.EncodeToString(nc.identity.Sign(SignStatusPayload(target, ch.Nonce, nc.identity.NodeID))),
	}
	resp, err := nc.postJSON(ctx, "/relay/v1/status", payload)
	if err != nil && resp.Status == "unregistered" {
		return resp, nil
	}
	return resp, err
}

func (nc *NodeClient) postJSON(ctx context.Context, path string, bodyObj any) (NodeStatusResponse, error) {
	raw, err := json.Marshal(bodyObj)
	if err != nil {
		return NodeStatusResponse{}, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, nc.httpBaseURL()+path, bytes.NewReader(raw))
	if err != nil {
		return NodeStatusResponse{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := nc.httpClient.Do(req)
	if err != nil {
		return NodeStatusResponse{}, err
	}
	defer resp.Body.Close()

	var decoded NodeStatusResponse
	_ = json.NewDecoder(io.LimitReader(resp.Body, 16*1024)).Decode(&decoded)
	if resp.StatusCode != http.StatusOK {
		if decoded.Error != "" {
			return decoded, fmt.Errorf("%s", decoded.Error)
		}
		return decoded, fmt.Errorf("relay HTTP %d", resp.StatusCode)
	}
	return decoded, nil
}

func (nc *NodeClient) runTunnelOnce(parentCtx context.Context) error {
	dialCtx, dialCancel := context.WithTimeout(parentCtx, 15*time.Second)
	conn, _, err := websocket.Dial(dialCtx, nc.cfg.RelayURL+"/relay/v1/tunnel", &websocket.DialOptions{
		Subprotocols: []string{TunnelSubprotocol},
	})
	dialCancel()
	if err != nil {
		return err
	}
	defer conn.CloseNow()
	conn.SetReadLimit(nc.cfg.MaxMessageBytes + 1024)

	// Шаг 1: чтение challenge.
	rCtx, rCancel := context.WithTimeout(parentCtx, 15*time.Second)
	mType, rawChal, err := conn.Read(rCtx)
	rCancel()
	if err != nil || mType != websocket.MessageText {
		return fmt.Errorf("read tunnel challenge: %w", err)
	}
	var chal TunnelChallengeMsg
	if err := json.Unmarshal(rawChal, &chal); err != nil || chal.Type != "challenge" {
		return errors.New("malformed tunnel challenge")
	}
	nonceBytes, err := base64.StdEncoding.DecodeString(chal.Nonce)
	if err != nil {
		return errors.New("invalid tunnel challenge nonce")
	}

	target := nc.relayTargetHost()
	authMsg := TunnelAuthMsg{
		Type:            "auth",
		Version:         1,
		RelayTarget:     target,
		NodeID:          nc.identity.NodeID,
		PublicKeyBase64: nc.identity.PubKeyBase64(),
		Nonce:           chal.Nonce,
		SignatureBase64: base64.StdEncoding.EncodeToString(nc.identity.Sign(SignTunnelAuthPayload(target, nonceBytes, nc.identity.NodeID))),
	}
	authBytes, _ := json.Marshal(authMsg)
	wCtx, wCancel := context.WithTimeout(parentCtx, 10*time.Second)
	err = conn.Write(wCtx, websocket.MessageText, authBytes)
	wCancel()
	if err != nil {
		return fmt.Errorf("write tunnel auth: %w", err)
	}

	rCtx, rCancel = context.WithTimeout(parentCtx, 15*time.Second)
	mType, rawReady, err := conn.Read(rCtx)
	rCancel()
	if err != nil || mType != websocket.MessageText {
		return fmt.Errorf("read tunnel ready: %w", err)
	}
	var ready TunnelReadyMsg
	if err := json.Unmarshal(rawReady, &ready); err != nil {
		return errors.New("malformed tunnel ready")
	}
	if ready.Type == "error" {
		return fmt.Errorf("relay rejected tunnel: %s", ready.Error)
	}
	if ready.Type != "ready" {
		return fmt.Errorf("unexpected tunnel handshake response: %q", ready.Type)
	}

	nc.applyStatusResponse(NodeStatusResponse{
		NodeID:     nc.identity.NodeID,
		Status:     StatusApproved,
		Code:       ready.Code,
		MaxClients: ready.MaxClients,
		Approved:   &config.NodeRegistration{NodeName: ready.NodeName},
	}, "")

	nc.log.Info("connected to Graffiti relay tunnel",
		"node_id", nc.identity.NodeID,
		"invite_code", nc.identity.InviteCode(ready.Code),
		"code", ready.Code,
		"name", ready.NodeName,
		"max_clients", ready.MaxClients,
	)

	ctrlCh := make(chan []byte, tunnelCtrlQueueSize)
	sendCh := make(chan []byte, 512)
	ctrlWakeCh := make(chan struct{}, 1)
	ctx, cancel := context.WithCancel(parentCtx)
	defer cancel()

	nc.mu.Lock()
	nc.tunnelOnline = true
	nc.activeTunnel = conn
	nc.ctrlCh = ctrlCh
	nc.sendCh = sendCh
	nc.ctrlWakeCh = ctrlWakeCh
	nc.mu.Unlock()

	defer func() {
		nc.mu.Lock()
		nc.tunnelOnline = false
		nc.activeTunnel = nil
		nc.ctrlCh = nil
		nc.sendCh = nil
		nc.ctrlWakeCh = nil
		active := make([]*VirtualStream, 0, len(nc.streams))
		for _, vs := range nc.streams {
			active = append(active, vs)
		}
		nc.streams = make(map[uint64]*VirtualStream)
		nc.mu.Unlock()
		nc.pendingCtrlMu.Lock()
		nc.pendingCtrls = nil
		nc.pendingCtrlMu.Unlock()
		for _, vs := range active {
			vs.closeLocalOnly(uint16(websocket.StatusGoingAway), "tunnel closed")
		}
	}()

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		nc.tunnelWriteLoop(ctx, cancel, conn, ctrlCh, sendCh, ctrlWakeCh)
	}()
	go func() {
		defer wg.Done()
		nc.tunnelPingLoop(ctx, ctrlCh)
	}()

	readErr := nc.tunnelReadLoop(ctx, conn)
	cancel()
	wg.Wait()
	return readErr
}

func (nc *NodeClient) tunnelWriteLoop(ctx context.Context, cancel context.CancelFunc, conn *websocket.Conn, ctrlCh, sendCh <-chan []byte, ctrlWakeCh <-chan struct{}) {
	writeFrame := func(frame []byte) bool {
		wCtx, wCancel := context.WithTimeout(ctx, defaultRelayWriteTimeout)
		err := conn.Write(wCtx, websocket.MessageBinary, frame)
		wCancel()
		if err != nil {
			cancel()
			return false
		}
		return true
	}

	for {
		select {
		case <-ctx.Done():
			return
		case frame := <-ctrlCh:
			if !writeFrame(frame) {
				return
			}
			continue
		default:
		}
		if frame, ok := nc.popPendingCtrl(); ok {
			if !writeFrame(frame) {
				return
			}
			continue
		}

		select {
		case <-ctx.Done():
			return
		case frame := <-ctrlCh:
			if !writeFrame(frame) {
				return
			}
		case <-ctrlWakeCh:
			continue
		case frame := <-sendCh:
			if !writeFrame(frame) {
				return
			}
		}
	}
}

func (nc *NodeClient) tunnelPingLoop(ctx context.Context, ctrlCh chan<- []byte) {
	ticker := time.NewTicker(tunnelPingInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			// Не рвём туннель из-за переполнения служебного канала на одном тике — отваливается только по read timeout.
			select {
			case ctrlCh <- EncodeTunnelFrame(0, TunnelKindPing, nil):
			default:
			}
		}
	}
}

func (nc *NodeClient) tunnelReadLoop(ctx context.Context, conn *websocket.Conn) error {
	for {
		rCtx, rCancel := context.WithTimeout(ctx, tunnelReadTimeout)
		mType, data, err := conn.Read(rCtx)
		rCancel()
		if err != nil {
			return err
		}
		if mType != websocket.MessageBinary {
			return errors.New("unexpected non-binary tunnel frame")
		}
		frame, err := DecodeTunnelFrame(data)
		if err != nil {
			return err
		}

		switch frame.Kind {
		case TunnelKindPing:
			nc.enqueueCtrl(EncodeTunnelFrame(0, TunnelKindPong, frame.Payload))
		case TunnelKindPong:
		case TunnelKindMeta:
			maxClients, nodeName, err := DecodeMetaUpdate(frame.Payload)
			if err == nil {
				nc.applyStatusResponse(NodeStatusResponse{
					NodeID:     nc.identity.NodeID,
					Status:     StatusApproved,
					Code:       nc.SnapshotMeta().Code,
					MaxClients: maxClients,
					Approved:   &config.NodeRegistration{NodeName: nodeName},
				}, "")
				nc.log.Info("updated approved node metadata from relay", "name", nodeName, "max_clients", maxClients)
			}
		case TunnelKindOpen:
			if frame.StreamID == 0 {
				nc.enqueueCtrl(EncodeCloseStream(frame.StreamID, uint16(websocket.StatusProtocolError), "invalid stream id 0"))
				continue
			}
			clientAddr, err := DecodeOpenStream(frame.Payload)
			if err != nil {
				nc.enqueueCtrl(EncodeCloseStream(frame.StreamID, uint16(websocket.StatusProtocolError), "malformed open"))
				continue
			}
			maxStreams := 64
			if nc.cfg != nil && nc.cfg.RelayDefaultMaxClients > 0 {
				maxStreams = nc.cfg.RelayDefaultMaxClients + 16
			}
			if meta := nc.SnapshotMeta(); meta.MaxClients > 0 {
				maxStreams = meta.MaxClients + 16
			}
			if maxStreams < 64 {
				maxStreams = 64
			}
			vs := &VirtualStream{
				StreamID:     frame.StreamID,
				ClientAddr:   clientAddr,
				client:       nc,
				tunnelCtx:    ctx,
				recvCh:       make(chan []byte, virtualStreamRecvQueue),
				closedCh:     make(chan struct{}),
				credits:      streamInitialCreditWindow,
				creditWakeCh: make(chan struct{}, 1),
			}
			nc.mu.Lock()
			if _, exists := nc.streams[frame.StreamID]; exists {
				nc.mu.Unlock()
				nc.log.Warn("ignoring duplicate open for active stream", "stream_id", frame.StreamID)
				continue
			}
			if len(nc.streams) >= maxStreams {
				nc.mu.Unlock()
				nc.enqueueCtrl(EncodeCloseStream(frame.StreamID, uint16(websocket.StatusTryAgainLater), "node virtual stream limit reached"))
				continue
			}
			nc.streams[frame.StreamID] = vs
			nc.mu.Unlock()
			if nc.onStream != nil {
				go nc.onStream(ctx, vs)
			}
		case TunnelKindCredit:
			delta, err := DecodeStreamCredit(frame.Payload)
			if err == nil && delta > 0 {
				nc.mu.RLock()
				vs := nc.streams[frame.StreamID]
				nc.mu.RUnlock()
				if vs != nil {
					vs.addCredits(delta)
				}
			}
		case TunnelKindData:
			nc.mu.RLock()
			vs := nc.streams[frame.StreamID]
			nc.mu.RUnlock()
			if vs != nil {
				vs.deliverData(frame.Payload)
			} else if frame.StreamID != 0 {
				nc.enqueueCtrl(EncodeCloseStream(frame.StreamID, uint16(websocket.StatusGoingAway), "unknown stream"))
			}
		case TunnelKindClose:
			code, reason, err := DecodeCloseStream(frame.Payload)
			if err != nil {
				code = uint16(websocket.StatusGoingAway)
				reason = ""
			}
			vs := nc.detachStream(frame.StreamID)
			if vs != nil {
				vs.closeLocalOnly(code, reason)
			}
		}
	}
}

func (nc *NodeClient) detachStream(streamID uint64) *VirtualStream {
	nc.mu.Lock()
	vs := nc.streams[streamID]
	delete(nc.streams, streamID)
	nc.mu.Unlock()
	return vs
}

func (nc *NodeClient) popPendingCtrl() ([]byte, bool) {
	nc.pendingCtrlMu.Lock()
	defer nc.pendingCtrlMu.Unlock()
	if len(nc.pendingCtrls) == 0 {
		return nil, false
	}
	frame := nc.pendingCtrls[0]
	copy(nc.pendingCtrls, nc.pendingCtrls[1:])
	nc.pendingCtrls[len(nc.pendingCtrls)-1] = nil
	nc.pendingCtrls = nc.pendingCtrls[:len(nc.pendingCtrls)-1]
	return frame, true
}

func (nc *NodeClient) enqueueCloseCtrl(frame []byte) bool {
	if nc.enqueueCtrl(frame) {
		return true
	}
	nc.mu.RLock()
	online := nc.tunnelOnline
	wake := nc.ctrlWakeCh
	nc.mu.RUnlock()
	if !online {
		return false
	}
	nc.pendingCtrlMu.Lock()
	if len(nc.pendingCtrls) < 512 {
		nc.pendingCtrls = append(nc.pendingCtrls, frame)
	}
	nc.pendingCtrlMu.Unlock()
	if wake != nil {
		select {
		case wake <- struct{}{}:
		default:
		}
	}
	return true
}

func (nc *NodeClient) enqueueCtrl(frame []byte) bool {
	nc.mu.RLock()
	ch := nc.ctrlCh
	online := nc.tunnelOnline
	nc.mu.RUnlock()
	if !online || ch == nil {
		return false
	}
	select {
	case ch <- frame:
		return true
	default:
		return false
	}
}

func (nc *NodeClient) enqueueTunnelCtx(ctx context.Context, closedCh <-chan struct{}, frame []byte) bool {
	nc.mu.RLock()
	ch := nc.sendCh
	online := nc.tunnelOnline
	nc.mu.RUnlock()
	if !online || ch == nil {
		return false
	}
	select {
	case ch <- frame:
		return true
	case <-closedCh:
		return false
	case <-ctx.Done():
		return false
	}
}

func approvedNameOr(resp NodeStatusResponse, fallback string) string {
	if resp.Approved != nil && resp.Approved.NodeName != "" {
		return resp.Approved.NodeName
	}
	return fallback
}

func nonEmpty(s, fallback string) string {
	if strings.TrimSpace(s) == "" {
		return fallback
	}
	return s
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func minDuration(a, b time.Duration) time.Duration {
	if a < b {
		return a
	}
	return b
}

func maxDuration(a, b time.Duration) time.Duration {
	if a > b {
		return a
	}
	return b
}
