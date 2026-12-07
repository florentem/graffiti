package relay

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/protocol"
)

const (
	defaultRelayWriteTimeout  = 10 * time.Second
	tunnelPingInterval        = 25 * time.Second
	tunnelReadTimeout         = 90 * time.Second
	roomReadTimeout           = 210 * time.Second
	firstFrameReadTimeout     = 5 * time.Second
	firstFrameMaxBytes        = 4096
	clientSendQueueSize       = 96
	maxStreamOutboundBytes    = 24 * 1024 * 1024
	streamCreditBatch         = 8
	tunnelCtrlQueueSize       = 256
	streamUploadQueueFrames   = 32
	streamUploadQueueMaxBytes = 2 * 1024 * 1024
	streamUploadFramesPerSec  = 90.0
	streamUploadFrameBurst    = 90.0
	streamUploadBytesPerSec   = 4.0 * 1024 * 1024
	streamUploadByteBurst     = 4.0 * 1024 * 1024
	maxIssuedNonces           = 4096
	challengeTTL              = 60 * time.Second
)

// OnlineTunnelStats содержит оперативную статистику подключённого узла.
type OnlineTunnelStats struct {
	NodeID        string
	Code          string
	ActiveClients int
	MaxClients    int
	ConnectedAtMs int64
}

type nonceEntry struct {
	expiresAt time.Time
}

type nonceStore struct {
	mu      sync.Mutex
	entries map[string]nonceEntry
}

func newNonceStore() *nonceStore {
	return &nonceStore{entries: make(map[string]nonceEntry)}
}

func (ns *nonceStore) issue() (string, int64, error) {
	var raw [24]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", 0, err
	}
	nonce := base64.RawURLEncoding.EncodeToString(raw[:])
	exp := time.Now().Add(challengeTTL)

	ns.mu.Lock()
	defer ns.mu.Unlock()
	if len(ns.entries) >= maxIssuedNonces {
		now := time.Now()
		for k, v := range ns.entries {
			if now.After(v.expiresAt) {
				delete(ns.entries, k)
			}
		}
		// Если очередь всё равно переполнена, вытесняем самый старый по сроку ключ для ограничения RAM.
		if len(ns.entries) >= maxIssuedNonces {
			var oldestKey string
			var oldestExp time.Time
			for k, v := range ns.entries {
				if oldestKey == "" || v.expiresAt.Before(oldestExp) {
					oldestKey = k
					oldestExp = v.expiresAt
				}
			}
			if oldestKey != "" {
				delete(ns.entries, oldestKey)
			}
		}
	}
	ns.entries[nonce] = nonceEntry{expiresAt: exp}
	return nonce, exp.UnixMilli(), nil
}

func (ns *nonceStore) consume(nonce string) bool {
	trimmed := strings.TrimSpace(nonce)
	if trimmed == "" {
		return false
	}
	now := time.Now()
	ns.mu.Lock()
	defer ns.mu.Unlock()
	entry, ok := ns.entries[trimmed]
	if !ok {
		return false
	}
	delete(ns.entries, trimmed)
	return !now.After(entry.expiresAt)
}

type ipBucket struct {
	tokens    float64
	lastCheck time.Time
	rate      float64
	burst     float64
}

func (b *ipBucket) allow(now time.Time) bool {
	elapsed := now.Sub(b.lastCheck).Seconds()
	b.lastCheck = now
	b.tokens += elapsed * b.rate
	if b.tokens > b.burst {
		b.tokens = b.burst
	}
	if b.tokens < 1.0 {
		return false
	}
	b.tokens -= 1.0
	return true
}

type ipRateLimiter struct {
	mu      sync.Mutex
	buckets map[string]*ipBucket
	rate    float64
	burst   float64
}

func newIPRateLimiter(perMin, burst int) *ipRateLimiter {
	return &ipRateLimiter{
		buckets: make(map[string]*ipBucket),
		rate:    float64(perMin) / 60.0,
		burst:   float64(burst),
	}
}

func (l *ipRateLimiter) hasBudget(rawIP string) bool {
	ip := e2e.NormalizeIPLimitKey(rawIP)
	now := time.Now()
	l.mu.Lock()
	defer l.mu.Unlock()
	b, ok := l.buckets[ip]
	if !ok {
		return l.burst >= 1.0
	}
	elapsed := now.Sub(b.lastCheck).Seconds()
	tokens := b.tokens + elapsed*b.rate
	if tokens > b.burst {
		tokens = b.burst
	}
	return tokens >= 1.0
}

func (l *ipRateLimiter) allow(rawIP string) bool {
	ip := e2e.NormalizeIPLimitKey(rawIP)
	now := time.Now()
	l.mu.Lock()
	defer l.mu.Unlock()
	if len(l.buckets) > 4096 {
		for k, v := range l.buckets {
			if now.Sub(v.lastCheck) > 10*time.Minute {
				delete(l.buckets, k)
			}
		}
	}
	b, ok := l.buckets[ip]
	if !ok {
		b = &ipBucket{
			tokens:    l.burst,
			lastCheck: now,
			rate:      l.rate,
			burst:     l.burst,
		}
		l.buckets[ip] = b
	}
	return b.allow(now)
}

type streamLimiter struct {
	bucket ipBucket
}

func newStreamLimiter(perSec, burst float64) *streamLimiter {
	return &streamLimiter{
		bucket: ipBucket{
			tokens:    burst,
			lastCheck: time.Now(),
			rate:      perSec,
			burst:     burst,
		},
	}
}

func (sl *streamLimiter) allowN(n float64) bool {
	now := time.Now()
	elapsed := now.Sub(sl.bucket.lastCheck).Seconds()
	sl.bucket.lastCheck = now
	sl.bucket.tokens += elapsed * sl.bucket.rate
	if sl.bucket.tokens > sl.bucket.burst {
		sl.bucket.tokens = sl.bucket.burst
	}
	if sl.bucket.tokens < n {
		return false
	}
	sl.bucket.tokens -= n
	return true
}

// Server запускает HTTP + WebSocket релей для регистрации узлов, туннелей и маршрутизации игроков по коду.
type Server struct {
	cfg        *config.Config
	log        *slog.Logger
	store      *Store
	httpServer *http.Server

	nonces           *nonceStore
	httpRL           *ipRateLimiter
	unknownCodeProbe *ipRateLimiter
	roomConnectRL    *ipRateLimiter
	trustedProxies   *e2e.TrustedProxies

	mu            sync.RWMutex
	tunnelsByNode map[string]*tunnelSession
	tunnelsByCode map[string]*tunnelSession
	totalClients  int
	ipClients     map[string]int

	nextStreamID atomic.Uint64
}

// NewServer собирает HTTP/WS релей поверх relay.Store.
func NewServer(cfg *config.Config, log *slog.Logger, store *Store) *Server {
	var trusted *e2e.TrustedProxies
	if cfg != nil {
		if tp, err := e2e.ParseTrustedProxies(cfg.TrustedProxies); err == nil {
			trusted = tp
		} else if log != nil {
			log.Warn("invalid trusted_proxies configuration; disabling proxy header trust", "err", err)
		}
	}
	if trusted == nil && cfg != nil && cfg.TrustedProxies == nil {
		trusted, _ = e2e.ParseTrustedProxies(e2e.DefaultTrustedProxies())
	}
	s := &Server{
		cfg:              cfg,
		log:              log,
		store:            store,
		nonces:           newNonceStore(),
		httpRL:           newIPRateLimiter(30, 10),
		unknownCodeProbe: newIPRateLimiter(20, 8),
		roomConnectRL:    newIPRateLimiter(30, 12),
		trustedProxies:   trusted,
		tunnelsByNode:    make(map[string]*tunnelSession),
		tunnelsByCode:    make(map[string]*tunnelSession),
		ipClients:        make(map[string]int),
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", s.handleHealth)
	mux.HandleFunc("/relay/v1/challenge", s.handleChallenge)
	mux.HandleFunc("/relay/v1/apply", s.handleApply)
	mux.HandleFunc("/relay/v1/status", s.handleStatus)
	mux.HandleFunc("/relay/v1/tunnel", s.handleTunnel)
	mux.HandleFunc("/ws/room/{code}", s.handleRoomWebSocket)
	mux.HandleFunc("/ws/room/", s.handleMissingRoomCode)
	mux.HandleFunc("/ws", s.handleLegacyWebSocket)
	mux.HandleFunc("/", s.handleLegacyWebSocket)

	s.httpServer = &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	return s
}

// Handler возвращает HTTP-обработчик релея (удобно для httptest).
func (s *Server) Handler() http.Handler {
	return s.httpServer.Handler
}

// Start начинает слушать входящие HTTP и WebSocket соединения релея.
func (s *Server) Start() error {
	ln, err := net.Listen("tcp", s.cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("relay listen %s: %w", s.cfg.ListenAddr, err)
	}
	s.log.Info("Graffiti relay started", "addr", s.cfg.ListenAddr, "tls", s.cfg.TLSEnabled)
	go func() {
		var serveErr error
		if s.cfg.TLSEnabled {
			serveErr = s.httpServer.ServeTLS(ln, s.cfg.TLSCertFile, s.cfg.TLSKeyFile)
		} else {
			serveErr = s.httpServer.Serve(ln)
		}
		if serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
			s.log.Error("Relay HTTP/WS server error", "err", serveErr)
		}
	}()
	return nil
}

// Shutdown закрывает все туннели, клиентские потоки и HTTP-сервер.
func (s *Server) Shutdown(ctx context.Context) error {
	s.mu.RLock()
	tunnels := make([]*tunnelSession, 0, len(s.tunnelsByNode))
	for _, t := range s.tunnelsByNode {
		tunnels = append(tunnels, t)
	}
	s.mu.RUnlock()

	for _, t := range tunnels {
		t.close(websocket.StatusGoingAway, "relay shutting down")
	}
	return s.httpServer.Shutdown(ctx)
}

// PushMetaUpdate уведомляет живой туннель об обновлённом названии узла или лимите слотов.
func (s *Server) PushMetaUpdate(rec NodeRecord) {
	s.mu.RLock()
	t := s.tunnelsByNode[rec.NodeID]
	s.mu.RUnlock()
	if t == nil {
		return
	}
	t.updateMeta(rec.Approved.NodeName, rec.MaxClients)
	t.enqueueCtrl(EncodeMetaUpdate(rec.MaxClients, rec.Approved.NodeName))
}

// KickNode немедленно отключает активный туннель узла (при revoke или ban).
func (s *Server) KickNode(nodeID, reason string) bool {
	s.mu.RLock()
	t := s.tunnelsByNode[nodeID]
	s.mu.RUnlock()
	if t == nil {
		return false
	}
	t.close(websocket.StatusPolicyViolation, reason)
	return true
}

// OnlineStats возвращает снимок подключённых прямо сейчас узлов.
func (s *Server) OnlineStats() map[string]OnlineTunnelStats {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make(map[string]OnlineTunnelStats, len(s.tunnelsByNode))
	for nodeID, t := range s.tunnelsByNode {
		out[nodeID] = t.stats()
	}
	return out
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(`{"status":"ok","mode":"relay"}`))
}

func (s *Server) handleChallenge(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	ip := e2e.ResolveRemoteAddr(r, s.trustedProxies)
	if !s.httpRL.allow(ip) {
		http.Error(w, "rate limit exceeded", http.StatusTooManyRequests)
		return
	}
	nonce, expMs, err := s.nonces.issue()
	if err != nil {
		http.Error(w, "failed to issue challenge", http.StatusInternalServerError)
		return
	}
	writeJSON(w, http.StatusOK, ChallengeResponse{
		Nonce:       nonce,
		ExpiresAtMs: expMs,
	})
}

func (s *Server) handleApply(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	ip := e2e.ResolveRemoteAddr(r, s.trustedProxies)
	if !s.httpRL.allow(ip) {
		writeJSON(w, http.StatusTooManyRequests, NodeStatusResponse{Error: "rate limit exceeded"})
		return
	}

	var req ApplyRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: "invalid JSON payload"})
		return
	}
	pubKey, nodeID, err := verifySignedRequest(req.PublicKeyBase64, req.NodeID)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: err.Error()})
		return
	}
	relayTarget, err := verifyRelayTarget(req.RelayTarget, r)
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, NodeStatusResponse{Error: err.Error()})
		return
	}
	if !s.nonces.consume(req.Nonce) {
		writeJSON(w, http.StatusUnauthorized, NodeStatusResponse{Error: "invalid or expired challenge nonce"})
		return
	}
	sig, err := base64.StdEncoding.DecodeString(strings.TrimSpace(req.SignatureBase64))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: "invalid signature encoding"})
		return
	}
	validReg, err := req.Registration.Validate()
	if err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: err.Error()})
		return
	}
	msg := SignApplyPayload(relayTarget, req.Nonce, nodeID, validReg.Hash())
	if !e2e.VerifySignature(pubKey, msg, sig) {
		writeJSON(w, http.StatusUnauthorized, NodeStatusResponse{Error: "invalid Ed25519 signature"})
		return
	}

	cooldown := time.Duration(s.cfg.RelaySubmitCooldownSeconds) * time.Second
	rec, changed, err := s.store.SubmitApplication(
		r.Context(),
		pubKey,
		validReg,
		ip,
		s.cfg.RelayMaxPendingNodes,
		s.cfg.RelayDefaultMaxClients,
		cooldown,
	)
	if err != nil {
		var cd *CooldownError
		switch {
		case errors.As(err, &cd):
			writeJSON(w, http.StatusTooManyRequests, NodeStatusResponse{
				NodeID:        nodeID,
				Status:        rec.Status,
				Error:         err.Error(),
				RetryAfterSec: max64(1, int64(cd.RetryAfter.Seconds()+0.5)),
			})
		case errors.Is(err, ErrTooManyPendingIP):
			writeJSON(w, http.StatusTooManyRequests, NodeStatusResponse{
				NodeID: nodeID,
				Error:  err.Error(),
			})
		case errors.Is(err, ErrQueueFull):
			writeJSON(w, http.StatusServiceUnavailable, NodeStatusResponse{
				NodeID: nodeID,
				Error:  err.Error(),
			})
		case errors.Is(err, ErrBanned):
			writeJSON(w, http.StatusForbidden, NodeStatusResponse{
				NodeID:    nodeID,
				Status:    StatusBanned,
				BanReason: rec.BanReason,
				Error:     err.Error(),
			})
		default:
			writeJSON(w, http.StatusBadRequest, NodeStatusResponse{
				NodeID: nodeID,
				Error:  err.Error(),
			})
		}
		return
	}

	if changed {
		s.log.Info("relay application received",
			"node_id", rec.NodeID,
			"status", rec.Status,
			"pending_update", rec.HasPendingUpdate,
			"name", rec.Draft.NodeName,
			"remote", ip,
		)
	}
	writeJSON(w, http.StatusOK, statusResponseFromRecord(rec, changed))
}

func (s *Server) handleStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	ip := e2e.ResolveRemoteAddr(r, s.trustedProxies)
	if !s.httpRL.allow(ip) {
		writeJSON(w, http.StatusTooManyRequests, NodeStatusResponse{Error: "rate limit exceeded"})
		return
	}

	var req StatusRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: "invalid JSON payload"})
		return
	}
	pubKey, nodeID, err := verifySignedRequest(req.PublicKeyBase64, req.NodeID)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: err.Error()})
		return
	}
	relayTarget, err := verifyRelayTarget(req.RelayTarget, r)
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, NodeStatusResponse{Error: err.Error()})
		return
	}
	if !s.nonces.consume(req.Nonce) {
		writeJSON(w, http.StatusUnauthorized, NodeStatusResponse{Error: "invalid or expired challenge nonce"})
		return
	}
	sig, err := base64.StdEncoding.DecodeString(strings.TrimSpace(req.SignatureBase64))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, NodeStatusResponse{Error: "invalid signature encoding"})
		return
	}
	if !e2e.VerifySignature(pubKey, SignStatusPayload(relayTarget, req.Nonce, nodeID), sig) {
		writeJSON(w, http.StatusUnauthorized, NodeStatusResponse{Error: "invalid Ed25519 signature"})
		return
	}

	rec, err := s.store.TouchAndGetStatus(r.Context(), nodeID)
	if err != nil {
		if errors.Is(err, ErrNotFound) {
			writeJSON(w, http.StatusNotFound, NodeStatusResponse{
				NodeID: nodeID,
				Status: "unregistered",
				Error:  "node has not submitted an application",
			})
			return
		}
		writeJSON(w, http.StatusInternalServerError, NodeStatusResponse{Error: "internal error"})
		return
	}
	writeJSON(w, http.StatusOK, statusResponseFromRecord(rec, false))
}

func (s *Server) handleTunnel(w http.ResponseWriter, r *http.Request) {
	ip := e2e.ResolveRemoteAddr(r, s.trustedProxies)
	if !s.httpRL.allow(ip) {
		http.Error(w, "rate limit exceeded", http.StatusTooManyRequests)
		return
	}
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		Subprotocols:       []string{TunnelSubprotocol},
		InsecureSkipVerify: true,
	})
	if err != nil {
		s.log.Debug("tunnel accept error", "remote", ip, "err", err)
		return
	}
	conn.SetReadLimit(s.cfg.MaxMessageBytes + 1024)

	ctx := r.Context()
	var challengeNonce [32]byte
	if _, err := rand.Read(challengeNonce[:]); err != nil {
		_ = conn.Close(websocket.StatusInternalError, "challenge error")
		return
	}
	chalBytes, _ := json.Marshal(TunnelChallengeMsg{
		Type:    "challenge",
		Version: 1,
		Nonce:   base64.StdEncoding.EncodeToString(challengeNonce[:]),
	})
	wCtx, wCancel := context.WithTimeout(ctx, 10*time.Second)
	err = conn.Write(wCtx, websocket.MessageText, chalBytes)
	wCancel()
	if err != nil {
		_ = conn.CloseNow()
		return
	}

	authCtx, authCancel := context.WithTimeout(ctx, 15*time.Second)
	msgType, rawAuth, err := conn.Read(authCtx)
	authCancel()
	if err != nil || msgType != websocket.MessageText {
		_ = conn.Close(websocket.StatusProtocolError, "expected tunnel auth message")
		return
	}

	var authMsg TunnelAuthMsg
	if err := json.Unmarshal(rawAuth, &authMsg); err != nil || authMsg.Type != "auth" {
		s.writeTunnelErrorAndClose(ctx, conn, "invalid tunnel auth payload", websocket.StatusProtocolError)
		return
	}
	pubKey, nodeID, err := verifySignedRequest(authMsg.PublicKeyBase64, authMsg.NodeID)
	if err != nil {
		s.writeTunnelErrorAndClose(ctx, conn, err.Error(), websocket.StatusPolicyViolation)
		return
	}
	relayTarget, err := verifyRelayTarget(authMsg.RelayTarget, r)
	if err != nil {
		s.writeTunnelErrorAndClose(ctx, conn, err.Error(), websocket.StatusPolicyViolation)
		return
	}
	if authMsg.Nonce != base64.StdEncoding.EncodeToString(challengeNonce[:]) {
		s.writeTunnelErrorAndClose(ctx, conn, "tunnel nonce mismatch", websocket.StatusPolicyViolation)
		return
	}
	sig, err := base64.StdEncoding.DecodeString(strings.TrimSpace(authMsg.SignatureBase64))
	if err != nil || !e2e.VerifySignature(pubKey, SignTunnelAuthPayload(relayTarget, challengeNonce[:], nodeID), sig) {
		s.writeTunnelErrorAndClose(ctx, conn, "invalid tunnel signature", websocket.StatusPolicyViolation)
		return
	}

	rec, err := s.store.TouchAndGetStatus(ctx, nodeID)
	if err != nil {
		s.writeTunnelErrorAndClose(ctx, conn, "node application not found", websocket.StatusPolicyViolation)
		return
	}
	if rec.Status != StatusApproved || rec.Code == "" {
		s.writeTunnelErrorAndClose(ctx, conn, fmt.Sprintf("node status is %s (not approved)", rec.Status), websocket.StatusPolicyViolation)
		return
	}

	ts := newTunnelSession(s, conn, rec)
	readyBytes, _ := json.Marshal(TunnelReadyMsg{
		Type:       "ready",
		Code:       rec.Code,
		NodeName:   rec.Approved.NodeName,
		MaxClients: rec.MaxClients,
	})
	wCtx, wCancel = context.WithTimeout(ctx, 10*time.Second)
	err = conn.Write(wCtx, websocket.MessageText, readyBytes)
	wCancel()
	if err != nil {
		_ = conn.CloseNow()
		return
	}

	replaced := s.registerTunnel(ts)
	if replaced != nil {
		replaced.close(websocket.StatusGoingAway, "replaced by newer node connection")
	}

	// Защита от гонки с одновременным revoke/ban в окне между Auth и registerTunnel.
	latest, ok, err := s.store.GetByNodeID(ctx, nodeID)
	if err != nil || !ok || latest.Status != StatusApproved || latest.Code != rec.Code {
		s.unregisterTunnel(ts)
		ts.close(websocket.StatusPolicyViolation, "node approval changed during connect")
		return
	}

	s.log.Info("node tunnel connected",
		"node_id", rec.NodeID,
		"code", rec.Code,
		"name", rec.Approved.NodeName,
		"max_clients", rec.MaxClients,
		"remote", ip,
	)

	defer func() {
		s.unregisterTunnel(ts)
		ts.closeAllStreams(websocket.StatusGoingAway, "host node disconnected")
		s.log.Info("node tunnel disconnected", "node_id", rec.NodeID, "code", rec.Code)
	}()

	ts.run(ctx)
}

func (s *Server) writeTunnelErrorAndClose(ctx context.Context, conn *websocket.Conn, msg string, status websocket.StatusCode) {
	b, _ := json.Marshal(TunnelReadyMsg{Type: "error", Error: msg})
	wCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	_ = conn.Write(wCtx, websocket.MessageText, b)
	cancel()
	_ = conn.Close(status, msg)
}

func (s *Server) handleLegacyWebSocket(w http.ResponseWriter, r *http.Request) {
	s.rejectWithProtocolError(w, r, protocol.ErrBadProtocol,
		"room code required (/ws/room/<CODE>); please update your Graffiti mod",
		websocket.StatusPolicyViolation, "room code required")
}

func (s *Server) handleMissingRoomCode(w http.ResponseWriter, r *http.Request) {
	s.rejectWithProtocolError(w, r, protocol.ErrUnknownRoomCode,
		"missing room code in path (/ws/room/<CODE>)",
		websocket.StatusPolicyViolation, "missing room code")
}

func (s *Server) handleRoomWebSocket(w http.ResponseWriter, r *http.Request) {
	realIP := e2e.ResolveRemoteAddr(r, s.trustedProxies)
	// Проверка бюджета промахов ДО поиска кода: после исчерпания 429 блокируется и перебор существующего кода.
	if !s.unknownCodeProbe.hasBudget(realIP) {
		http.Error(w, "too many invalid room code attempts", http.StatusTooManyRequests)
		return
	}

	rawCode := r.PathValue("code")
	normCode, err := e2e.NormalizeRoomCode(rawCode)
	if err != nil {
		if !s.unknownCodeProbe.allow(realIP) {
			http.Error(w, "too many invalid room code attempts", http.StatusTooManyRequests)
			return
		}
		s.rejectWithProtocolError(w, r, protocol.ErrUnknownRoomCode,
			fmt.Sprintf("invalid room code %q", rawCode),
			websocket.StatusPolicyViolation, "invalid room code")
		return
	}

	rec, found, err := s.store.GetByRoomCode(r.Context(), normCode)
	if err != nil {
		http.Error(w, "internal relay error", http.StatusInternalServerError)
		return
	}
	if !found {
		if !s.unknownCodeProbe.allow(realIP) {
			http.Error(w, "too many invalid room code attempts", http.StatusTooManyRequests)
			return
		}
		s.rejectWithProtocolError(w, r, protocol.ErrUnknownRoomCode,
			fmt.Sprintf("room code %s not found", normCode),
			websocket.StatusPolicyViolation, "unknown room code")
		return
	}

	if !s.roomConnectRL.allow(realIP) {
		http.Error(w, "too many connection attempts from your IP", http.StatusTooManyRequests)
		return
	}

	s.mu.RLock()
	tunnel := s.tunnelsByNode[rec.NodeID]
	s.mu.RUnlock()
	if tunnel == nil {
		s.rejectWithProtocolError(w, r, protocol.ErrHostOffline,
			fmt.Sprintf("host node for room code %s is currently offline", normCode),
			websocket.StatusGoingAway, "host offline")
		return
	}

	if status, msg := s.reserveClientSlot(realIP); status != 0 {
		http.Error(w, msg, status)
		return
	}
	defer s.releaseClientSlot(realIP)

	clientAddr := realIP
	if !s.cfg.RelayForwardRealIP {
		clientAddr = e2e.HashClientIP(s.store.HMACSecret(), rec.NodeID, realIP)
	}

	streamID := s.nextStreamID.Add(1)
	stream := newRoomStream(s, tunnel, streamID)
	ipLimitKey := e2e.NormalizeIPLimitKey(realIP)
	maxPerNodeIP := s.cfg.RelayMaxClientsPerNodePerIP
	if maxPerNodeIP <= 0 {
		maxPerNodeIP = 4
	}
	if attached, perIPLimited := tunnel.attachStream(stream, ipLimitKey, maxPerNodeIP); !attached {
		if perIPLimited {
			s.rejectWithProtocolError(w, r, protocol.ErrRateLimited,
				fmt.Sprintf("too many concurrent connections from your IP to node %s", normCode),
				websocket.StatusPolicyViolation, "per-node ip limit")
			return
		}
		s.rejectWithProtocolError(w, r, protocol.ErrNodeBusy,
			fmt.Sprintf("node %s reached max concurrent players limit", normCode),
			websocket.StatusTryAgainLater, "node busy")
		return
	}
	defer tunnel.detachStream(streamID)

	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		Subprotocols:       []string{"graffiti.v1"},
		InsecureSkipVerify: true,
	})
	if err != nil {
		return
	}
	// Дополнительные 128 байт запаса под E2E-конверт (заголовок + seq + GCM tag).
	conn.SetReadLimit(s.cfg.MaxMessageBytes + 128)

	stream.setConn(conn)
	if !tunnel.tryEnqueueOpenCtrl(EncodeOpenStream(streamID, clientAddr)) {
		frame := protocol.EncodeError(0, protocol.ErrNodeBusy, "host tunnel control queue busy")
		wCtx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		_ = conn.Write(wCtx, websocket.MessageBinary, frame)
		cancel()
		_ = conn.Close(websocket.StatusTryAgainLater, "tunnel busy")
		return
	}

	stream.pump(r.Context())
}

func (s *Server) rejectWithProtocolError(
	w http.ResponseWriter,
	r *http.Request,
	errCode uint16,
	errMsg string,
	wsCode websocket.StatusCode,
	wsReason string,
) {
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		Subprotocols:       []string{"graffiti.v1"},
		InsecureSkipVerify: true,
	})
	if err != nil {
		return
	}
	frame := protocol.EncodeError(0, errCode, errMsg)
	ctx, cancel := context.WithTimeout(r.Context(), 3*time.Second)
	_ = conn.Write(ctx, websocket.MessageBinary, frame)
	cancel()
	_ = conn.Close(wsCode, wsReason)
}

func (s *Server) reserveClientSlot(rawIP string) (int, string) {
	limitKey := e2e.NormalizeIPLimitKey(rawIP)
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cfg.RelayMaxTotalClients > 0 && s.totalClients >= s.cfg.RelayMaxTotalClients {
		return http.StatusServiceUnavailable, "relay connection capacity reached"
	}
	if s.cfg.RelayMaxClientsPerIP > 0 && limitKey != "" && s.ipClients[limitKey] >= s.cfg.RelayMaxClientsPerIP {
		return http.StatusTooManyRequests, "too many concurrent connections from your IP"
	}
	s.totalClients++
	if limitKey != "" {
		s.ipClients[limitKey]++
	}
	return 0, ""
}

func (s *Server) releaseClientSlot(rawIP string) {
	limitKey := e2e.NormalizeIPLimitKey(rawIP)
	s.mu.Lock()
	if s.totalClients > 0 {
		s.totalClients--
	}
	if limitKey != "" {
		if n := s.ipClients[limitKey]; n <= 1 {
			delete(s.ipClients, limitKey)
		} else {
			s.ipClients[limitKey] = n - 1
		}
	}
	s.mu.Unlock()
}

func (s *Server) registerTunnel(ts *tunnelSession) *tunnelSession {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.tunnelsByNode[ts.nodeID]
	s.tunnelsByNode[ts.nodeID] = ts
	s.tunnelsByCode[ts.code] = ts
	return prev
}

func (s *Server) unregisterTunnel(ts *tunnelSession) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if cur, ok := s.tunnelsByNode[ts.nodeID]; ok && cur == ts {
		delete(s.tunnelsByNode, ts.nodeID)
	}
	if cur, ok := s.tunnelsByCode[ts.code]; ok && cur == ts {
		delete(s.tunnelsByCode, ts.code)
	}
}

type tunnelSession struct {
	server        *Server
	conn          *websocket.Conn
	nodeID        string
	code          string
	connectedAtMs int64

	ctrlCh     chan []byte
	dataWakeCh chan struct{}
	closeOnce  sync.Once
	cancel     context.CancelFunc

	rrMu      sync.Mutex
	rrQueue   []*roomStream
	rrInQueue map[uint64]struct{}

	mu         sync.RWMutex
	nodeName   string
	maxClients int
	streams    map[uint64]*roomStream
	ipStreams  map[string]int
	closed     bool
}

func newTunnelSession(srv *Server, conn *websocket.Conn, rec NodeRecord) *tunnelSession {
	return &tunnelSession{
		server:        srv,
		conn:          conn,
		nodeID:        rec.NodeID,
		code:          rec.Code,
		nodeName:      rec.Approved.NodeName,
		maxClients:    rec.MaxClients,
		connectedAtMs: time.Now().UnixMilli(),
		ctrlCh:        make(chan []byte, tunnelCtrlQueueSize),
		dataWakeCh:    make(chan struct{}, 1),
		rrInQueue:     make(map[uint64]struct{}),
		streams:       make(map[uint64]*roomStream),
		ipStreams:     make(map[string]int),
	}
}

func (ts *tunnelSession) updateMeta(nodeName string, maxClients int) {
	ts.mu.Lock()
	if nodeName != "" {
		ts.nodeName = nodeName
	}
	if maxClients > 0 {
		ts.maxClients = maxClients
	}
	ts.mu.Unlock()
}

func (ts *tunnelSession) stats() OnlineTunnelStats {
	ts.mu.RLock()
	defer ts.mu.RUnlock()
	return OnlineTunnelStats{
		NodeID:        ts.nodeID,
		Code:          ts.code,
		ActiveClients: len(ts.streams),
		MaxClients:    ts.maxClients,
		ConnectedAtMs: ts.connectedAtMs,
	}
}

func (ts *tunnelSession) attachStream(rs *roomStream, ipKey string, maxPerNodePerIP int) (attached bool, perIPLimited bool) {
	ts.mu.Lock()
	defer ts.mu.Unlock()
	if ts.closed {
		return false, false
	}
	if maxPerNodePerIP > 0 && ipKey != "" && ts.ipStreams[ipKey] >= maxPerNodePerIP {
		return false, true
	}
	if ts.maxClients > 0 && len(ts.streams) >= ts.maxClients {
		return false, false
	}
	rs.ipKey = ipKey
	if ipKey != "" {
		ts.ipStreams[ipKey]++
	}
	ts.streams[rs.streamID] = rs
	return true, false
}

func (ts *tunnelSession) detachStream(streamID uint64) {
	ts.mu.Lock()
	rs := ts.streams[streamID]
	delete(ts.streams, streamID)
	if rs != nil && rs.ipKey != "" {
		if n := ts.ipStreams[rs.ipKey]; n <= 1 {
			delete(ts.ipStreams, rs.ipKey)
		} else {
			ts.ipStreams[rs.ipKey] = n - 1
		}
	}
	ts.mu.Unlock()
}

func (ts *tunnelSession) getStream(streamID uint64) *roomStream {
	ts.mu.RLock()
	rs := ts.streams[streamID]
	ts.mu.RUnlock()
	return rs
}

func (ts *tunnelSession) enqueueCtrl(frame []byte) bool {
	ts.mu.RLock()
	closed := ts.closed
	ts.mu.RUnlock()
	if closed {
		return false
	}
	select {
	case ts.ctrlCh <- frame:
		return true
	default:
		ts.close(websocket.StatusGoingAway, "tunnel control queue overflow")
		return false
	}
}

// tryEnqueueOpenCtrl ставит OpenStream без убийства туннеля при перегрузке служебного канала:
// отказываем только новому подключению, не роняя действующих игроков.
func (ts *tunnelSession) tryEnqueueOpenCtrl(frame []byte) bool {
	ts.mu.RLock()
	closed := ts.closed
	ts.mu.RUnlock()
	if closed || len(ts.ctrlCh) >= cap(ts.ctrlCh)*3/4 {
		return false
	}
	select {
	case ts.ctrlCh <- frame:
		return true
	default:
		return false
	}
}

func (ts *tunnelSession) tryEnqueueCtrlNonFatal(frame []byte) bool {
	ts.mu.RLock()
	closed := ts.closed
	ts.mu.RUnlock()
	if closed {
		return false
	}
	select {
	case ts.ctrlCh <- frame:
		return true
	default:
		return false
	}
}

func (ts *tunnelSession) scheduleUpload(rs *roomStream) {
	ts.rrMu.Lock()
	if _, ok := ts.rrInQueue[rs.streamID]; !ok {
		ts.rrInQueue[rs.streamID] = struct{}{}
		ts.rrQueue = append(ts.rrQueue, rs)
	}
	ts.rrMu.Unlock()
	select {
	case ts.dataWakeCh <- struct{}{}:
	default:
	}
}

func (ts *tunnelSession) popNextUpload() ([]byte, bool) {
	for {
		ts.rrMu.Lock()
		if len(ts.rrQueue) == 0 {
			ts.rrMu.Unlock()
			return nil, false
		}
		rs := ts.rrQueue[0]
		copy(ts.rrQueue, ts.rrQueue[1:])
		ts.rrQueue[len(ts.rrQueue)-1] = nil
		ts.rrQueue = ts.rrQueue[:len(ts.rrQueue)-1]
		delete(ts.rrInQueue, rs.streamID)
		ts.rrMu.Unlock()

		pkt, more, ok := rs.popUpload()
		if ok {
			if more {
				ts.scheduleUpload(rs)
			}
			return pkt, true
		}
	}
}

func (ts *tunnelSession) writeTunnelBinary(ctx context.Context, pkt []byte) bool {
	wCtx, wCancel := context.WithTimeout(ctx, defaultRelayWriteTimeout)
	err := ts.conn.Write(wCtx, websocket.MessageBinary, pkt)
	wCancel()
	if err != nil {
		ts.close(websocket.StatusInternalError, "tunnel write failed")
		return false
	}
	return true
}

func (ts *tunnelSession) close(code websocket.StatusCode, reason string) {
	ts.closeOnce.Do(func() {
		ts.mu.Lock()
		ts.closed = true
		ts.mu.Unlock()
		if ts.cancel != nil {
			ts.cancel()
		}
		_ = ts.conn.Close(code, reason)
	})
}

func (ts *tunnelSession) closeAllStreams(code websocket.StatusCode, reason string) {
	ts.mu.Lock()
	ts.closed = true
	list := make([]*roomStream, 0, len(ts.streams))
	for _, rs := range ts.streams {
		list = append(list, rs)
	}
	ts.streams = make(map[uint64]*roomStream)
	ts.mu.Unlock()
	for _, rs := range list {
		rs.close(code, reason)
	}
}

func (ts *tunnelSession) run(parentCtx context.Context) {
	ctx, cancel := context.WithCancel(parentCtx)
	ts.cancel = cancel
	defer cancel()

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		ts.writeLoop(ctx)
	}()
	go func() {
		defer wg.Done()
		ts.pingLoop(ctx)
	}()

	ts.readLoop(ctx)
	cancel()
	wg.Wait()
}

func (ts *tunnelSession) writeLoop(ctx context.Context) {
	for {
		// Приоритетно отправляем служебные кадры управления (Ping/Pong/Open/Close/Meta).
		select {
		case <-ctx.Done():
			return
		case pkt := <-ts.ctrlCh:
			if !ts.writeTunnelBinary(ctx, pkt) {
				return
			}
			continue
		default:
		}

		// Справедливый round-robin по очередям клиентских потоков (один флудер не душит других).
		if pkt, ok := ts.popNextUpload(); ok {
			if !ts.writeTunnelBinary(ctx, pkt) {
				return
			}
			continue
		}

		select {
		case <-ctx.Done():
			return
		case pkt := <-ts.ctrlCh:
			if !ts.writeTunnelBinary(ctx, pkt) {
				return
			}
		case <-ts.dataWakeCh:
		}
	}
}

func (ts *tunnelSession) pingLoop(ctx context.Context) {
	ticker := time.NewTicker(tunnelPingInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			ts.enqueueCtrl(EncodeTunnelFrame(0, TunnelKindPing, nil))
		}
	}
}

func (ts *tunnelSession) readLoop(ctx context.Context) {
	for {
		rCtx, rCancel := context.WithTimeout(ctx, tunnelReadTimeout)
		msgType, data, err := ts.conn.Read(rCtx)
		rCancel()
		if err != nil {
			ts.close(websocket.StatusGoingAway, "tunnel read closed")
			return
		}
		if msgType != websocket.MessageBinary {
			ts.close(websocket.StatusUnsupportedData, "binary tunnel frames required")
			return
		}
		frame, err := DecodeTunnelFrame(data)
		if err != nil {
			ts.close(websocket.StatusProtocolError, "malformed tunnel frame")
			return
		}

		switch frame.Kind {
		case TunnelKindPing:
			ts.enqueueCtrl(EncodeTunnelFrame(0, TunnelKindPong, frame.Payload))
		case TunnelKindPong:
			// keepalive ack
		case TunnelKindData:
			if rs := ts.getStream(frame.StreamID); rs != nil {
				rs.enqueueData(frame.Payload)
			} else if frame.StreamID != 0 {
				ts.enqueueCtrl(EncodeCloseStream(frame.StreamID, uint16(websocket.StatusGoingAway), "client stream closed"))
			}
		case TunnelKindClose:
			code, reason, err := DecodeCloseStream(frame.Payload)
			if err != nil {
				code = uint16(websocket.StatusNormalClosure)
				reason = ""
			}
			if rs := ts.getStream(frame.StreamID); rs != nil {
				rs.enqueueClose(websocket.StatusCode(code), reason)
			}
		default:
			ts.server.log.Debug("ignoring unknown tunnel frame kind", "kind", frame.Kind, "node_id", ts.nodeID)
		}
	}
}

type streamOutbound struct {
	data       []byte
	closeAfter bool
	closeCode  websocket.StatusCode
	reason     string
}

type roomStream struct {
	server    *Server
	tunnel    *tunnelSession
	streamID  uint64
	ipKey     string
	sendCh    chan streamOutbound
	closeOnce sync.Once

	outMu       sync.Mutex
	outBytes    int
	nodeCredits int

	upMu    sync.Mutex
	upQueue [][]byte
	upBytes int

	mu     sync.Mutex
	conn   *websocket.Conn
	cancel context.CancelFunc
	closed bool
}

func newRoomStream(srv *Server, tunnel *tunnelSession, streamID uint64) *roomStream {
	return &roomStream{
		server:      srv,
		tunnel:      tunnel,
		streamID:    streamID,
		sendCh:      make(chan streamOutbound, clientSendQueueSize),
		nodeCredits: streamInitialCreditWindow,
	}
}

func (rs *roomStream) enqueueUpload(frame []byte) bool {
	rs.upMu.Lock()
	if len(rs.upQueue) >= streamUploadQueueFrames || rs.upBytes+len(frame) > streamUploadQueueMaxBytes {
		rs.upMu.Unlock()
		return false
	}
	rs.upQueue = append(rs.upQueue, frame)
	rs.upBytes += len(frame)
	rs.upMu.Unlock()
	rs.tunnel.scheduleUpload(rs)
	return true
}

func (rs *roomStream) popUpload() (frame []byte, more bool, ok bool) {
	rs.upMu.Lock()
	defer rs.upMu.Unlock()
	if len(rs.upQueue) == 0 {
		return nil, false, false
	}
	frame = rs.upQueue[0]
	copy(rs.upQueue, rs.upQueue[1:])
	rs.upQueue[len(rs.upQueue)-1] = nil
	rs.upQueue = rs.upQueue[:len(rs.upQueue)-1]
	rs.upBytes -= len(frame)
	return frame, len(rs.upQueue) > 0, true
}

func (rs *roomStream) clearUpload() {
	rs.upMu.Lock()
	rs.upQueue = nil
	rs.upBytes = 0
	rs.upMu.Unlock()
}

func (rs *roomStream) setConn(conn *websocket.Conn) {
	rs.mu.Lock()
	rs.conn = conn
	alreadyClosed := rs.closed
	rs.mu.Unlock()
	if alreadyClosed && conn != nil {
		_ = conn.Close(websocket.StatusGoingAway, "stream closed")
	}
}

func (rs *roomStream) enqueueData(payload []byte) {
	rs.outMu.Lock()
	if rs.nodeCredits <= 0 {
		rs.outMu.Unlock()
		rs.tunnel.tryEnqueueCtrlNonFatal(EncodeCloseStream(rs.streamID, uint16(websocket.StatusPolicyViolation), "stream flow control violated"))
		rs.close(websocket.StatusPolicyViolation, "stream flow control violated")
		return
	}
	if rs.outBytes+len(payload) > maxStreamOutboundBytes {
		rs.outMu.Unlock()
		rs.tunnel.tryEnqueueCtrlNonFatal(EncodeCloseStream(rs.streamID, uint16(websocket.StatusPolicyViolation), "stream outbound byte limit exceeded"))
		rs.close(websocket.StatusPolicyViolation, "stream outbound byte limit exceeded")
		return
	}
	rs.nodeCredits--
	rs.outBytes += len(payload)
	rs.outMu.Unlock()

	cp := append([]byte(nil), payload...)
	select {
	case rs.sendCh <- streamOutbound{data: cp}:
	default:
		rs.outMu.Lock()
		rs.outBytes -= len(cp)
		rs.nodeCredits++
		rs.outMu.Unlock()
		// Медленный клиент сбрасывается без блокировки всего туннеля и других игроков.
		rs.tunnel.enqueueCtrl(EncodeCloseStream(rs.streamID, uint16(websocket.StatusPolicyViolation), "slow client dropped"))
		rs.close(websocket.StatusPolicyViolation, "slow client dropped")
	}
}

func (rs *roomStream) enqueueClose(code websocket.StatusCode, reason string) {
	select {
	case rs.sendCh <- streamOutbound{closeAfter: true, closeCode: code, reason: reason}:
	default:
		rs.close(code, reason)
	}
}

func (rs *roomStream) close(code websocket.StatusCode, reason string) {
	rs.closeOnce.Do(func() {
		rs.mu.Lock()
		rs.closed = true
		cancel := rs.cancel
		conn := rs.conn
		rs.mu.Unlock()
		rs.clearUpload()
		if cancel != nil {
			cancel()
		}
		if conn != nil {
			_ = conn.Close(code, reason)
		}
	})
}

func (rs *roomStream) pump(parentCtx context.Context) {
	ctx, cancel := context.WithCancel(parentCtx)
	rs.mu.Lock()
	if rs.closed {
		rs.mu.Unlock()
		cancel()
		return
	}
	rs.cancel = cancel
	conn := rs.conn
	rs.mu.Unlock()
	defer cancel()

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		unacked := 0
		for {
			select {
			case <-ctx.Done():
				return
			case item := <-rs.sendCh:
				if item.closeAfter {
					rs.close(item.closeCode, item.reason)
					return
				}
				rs.outMu.Lock()
				rs.outBytes -= len(item.data)
				if rs.outBytes < 0 {
					rs.outBytes = 0
				}
				rs.outMu.Unlock()
				wCtx, wCancel := context.WithTimeout(ctx, defaultRelayWriteTimeout)
				err := conn.Write(wCtx, websocket.MessageBinary, item.data)
				wCancel()
				if err != nil {
					rs.tunnel.tryEnqueueCtrlNonFatal(EncodeCloseStream(rs.streamID, uint16(websocket.StatusGoingAway), "client write error"))
					rs.close(websocket.StatusInternalError, "write error")
					return
				}
				unacked++
				if unacked >= streamCreditBatch || len(rs.sendCh) == 0 {
					granted := unacked
					rs.outMu.Lock()
					rs.nodeCredits += granted
					if rs.nodeCredits > streamInitialCreditWindow*4 {
						rs.nodeCredits = streamInitialCreditWindow * 4
					}
					rs.outMu.Unlock()
					if rs.tunnel.tryEnqueueCtrlNonFatal(EncodeStreamCredit(rs.streamID, uint32(granted))) {
						unacked = 0
					} else {
						rs.outMu.Lock()
						rs.nodeCredits -= granted
						rs.outMu.Unlock()
					}
				}
			}
		}
	}()

	frameRL := newStreamLimiter(streamUploadFramesPerSec, streamUploadFrameBurst)
	byteRL := newStreamLimiter(streamUploadBytesPerSec, streamUploadByteBurst)
	firstFrame := true
	closeSent := false

	for {
		readLimitDur := roomReadTimeout
		if firstFrame {
			readLimitDur = firstFrameReadTimeout
		}
		rCtx, rCancel := context.WithTimeout(ctx, readLimitDur)
		msgType, data, err := conn.Read(rCtx)
		rCancel()
		if err != nil {
			break
		}
		if msgType != websocket.MessageBinary {
			rs.tunnel.enqueueCtrl(EncodeCloseStream(rs.streamID, uint16(websocket.StatusUnsupportedData), "binary frames only"))
			closeSent = true
			rs.close(websocket.StatusUnsupportedData, "binary only")
			break
		}
		if firstFrame {
			firstFrame = false
			if len(data) > firstFrameMaxBytes {
				rs.tunnel.enqueueCtrl(EncodeCloseStream(rs.streamID, uint16(websocket.StatusPolicyViolation), "oversized initial handshake frame"))
				closeSent = true
				rs.close(websocket.StatusPolicyViolation, "oversized initial handshake frame")
				break
			}
		}
		if !frameRL.allowN(1) || !byteRL.allowN(float64(len(data))) {
			rs.tunnel.enqueueCtrl(EncodeCloseStream(rs.streamID, uint16(websocket.StatusPolicyViolation), "client upload rate limit exceeded"))
			closeSent = true
			rs.close(websocket.StatusPolicyViolation, "upload rate limit exceeded")
			break
		}
		if !rs.enqueueUpload(EncodeTunnelFrame(rs.streamID, TunnelKindData, data)) {
			rs.tunnel.enqueueCtrl(EncodeCloseStream(rs.streamID, uint16(websocket.StatusPolicyViolation), "client upload buffer overflow"))
			closeSent = true
			rs.close(websocket.StatusPolicyViolation, "upload buffer overflow")
			break
		}
	}
	if !closeSent {
		rs.tunnel.enqueueCtrl(EncodeCloseStream(rs.streamID, uint16(websocket.StatusGoingAway), "client disconnected"))
	}
	cancel()
	wg.Wait()
}

func verifyRelayTarget(reqTarget string, r *http.Request) (string, error) {
	trimmed := strings.ToLower(strings.TrimSpace(reqTarget))
	if trimmed == "" {
		return "", errors.New("missing relay_target in signed request")
	}
	host := strings.ToLower(strings.TrimSpace(r.Host))
	if host == "" {
		return "", errors.New("missing Host header")
	}
	if trimmed == host ||
		trimmed == CanonicalRelayHost(host, "wss") ||
		trimmed == CanonicalRelayHost(host, "ws") {
		return trimmed, nil
	}
	return "", fmt.Errorf("relay_target %q does not match relay host %q", trimmed, host)
}

func verifySignedRequest(pubB64, claimedNodeID string) ([]byte, string, error) {
	pubKey, err := base64.StdEncoding.DecodeString(strings.TrimSpace(pubB64))
	if err != nil || len(pubKey) != 32 {
		return nil, "", errors.New("invalid Ed25519 public_key")
	}
	derived := e2e.DeriveNodeID(pubKey)
	if trimmed := strings.ToLower(strings.TrimSpace(claimedNodeID)); trimmed != "" && trimmed != derived {
		return nil, "", errors.New("node_id does not match public_key")
	}
	return pubKey, derived, nil
}

func statusResponseFromRecord(rec NodeRecord, updated bool) NodeStatusResponse {
	resp := NodeStatusResponse{
		NodeID:           rec.NodeID,
		Status:           rec.Status,
		Code:             rec.Code,
		MaxClients:       rec.MaxClients,
		HasPendingUpdate: rec.HasPendingUpdate,
		RejectReason:     rec.RejectReason,
		BanReason:        rec.BanReason,
		Updated:          updated,
	}
	if !rec.Approved.IsEmpty() {
		cp := rec.Approved
		resp.Approved = &cp
	}
	if !rec.Draft.IsEmpty() {
		cp := rec.Draft
		resp.Draft = &cp
	}
	return resp
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func max64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
