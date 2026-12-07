package ws

import (
	"context"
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

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/storage"
)

const (
	defaultMaxClients      = 1024
	defaultMaxClientsPerIP = 16
	defaultMaxPreAuthPerIP = 3
	defaultPreAuthTimeout  = 12 * time.Second
	defaultIdleReadTimeout = 180 * time.Second
)

// Hub manages WebSocket connections, chunk subscriptions, and graffiti broadcasts.
type Hub struct {
	cfg       *config.Config
	log       *slog.Logger
	store     *storage.Store
	whitelist *auth.WhitelistStore
	admins    *auth.AdminStore
	sessions  *auth.SessionStore
	mirrors   *mirrors.Store
	mojang    *mojang.Client
	identity  *e2e.Identity

	httpServer *http.Server

	maxClients      int
	maxClientsPerIP int
	maxPreAuthConns int
	maxPreAuthPerIP int
	preAuthTimeout  time.Duration
	idleReadTimeout time.Duration
	trustedProxies  *e2e.TrustedProxies

	nodeMu   sync.RWMutex
	nodeCode string
	nodeName string

	mu                     sync.RWMutex
	shuttingDown           bool
	clients                map[*Client]struct{}
	clientWG               sync.WaitGroup
	activeConns            int
	preAuthConns           int
	preAuthIPConns         map[string]int
	ipConns                map[string]int
	connectRL              map[string]*ipConnBucket
	lastUntrustedProxyWarn atomic.Int64
}

type ipConnBucket struct {
	tokens    float64
	lastCheck time.Time
}

const (
	hubConnectRatePerMin = 60.0
	hubConnectBurst      = 24.0
)

// NewHub creates the graffiti WebSocket server.
func NewHub(
	cfg *config.Config,
	log *slog.Logger,
	store *storage.Store,
	whitelist *auth.WhitelistStore,
	admins *auth.AdminStore,
	sessions *auth.SessionStore,
	mirrorsStore *mirrors.Store,
	mojangClient *mojang.Client,
) *Hub {
	var id *e2e.Identity
	var err error
	if cfg != nil && strings.TrimSpace(cfg.NodeKeyPath) != "" {
		id, err = e2e.LoadOrCreateIdentity(cfg.NodeKeyPath)
		if err != nil && log != nil {
			log.Warn("failed to load node.key, falling back to ephemeral identity", "err", err)
		}
	}
	if id == nil {
		id, _ = e2e.GenerateEphemeralIdentity()
	}

	initNodeName := "Graffiti Standalone"
	if cfg != nil {
		if cfg.Mode == config.ModeNode {
			initNodeName = strings.TrimSpace(cfg.Registration.NodeName)
			if initNodeName == "" {
				initNodeName = "Graffiti Node"
			}
		} else if n := strings.TrimSpace(cfg.Registration.NodeName); n != "" {
			initNodeName = n
		}
	}

	maxPreAuth := 32
	var trusted *e2e.TrustedProxies
	if cfg != nil {
		if cfg.MaxPreAuthConns > 0 {
			maxPreAuth = cfg.MaxPreAuthConns
		}
		if tp, err := e2e.ParseTrustedProxies(cfg.TrustedProxies); err == nil {
			trusted = tp
		} else if log != nil {
			log.Warn("invalid trusted_proxies configuration; disabling proxy header trust", "err", err)
		}
	}
	if trusted == nil && cfg != nil && cfg.TrustedProxies == nil {
		trusted, _ = e2e.ParseTrustedProxies(e2e.DefaultTrustedProxies())
	}

	h := &Hub{
		cfg:             cfg,
		log:             log,
		store:           store,
		whitelist:       whitelist,
		admins:          admins,
		sessions:        sessions,
		mirrors:         mirrorsStore,
		mojang:          mojangClient,
		identity:        id,
		maxClients:      defaultMaxClients,
		maxClientsPerIP: defaultMaxClientsPerIP,
		maxPreAuthConns: maxPreAuth,
		maxPreAuthPerIP: defaultMaxPreAuthPerIP,
		preAuthTimeout:  defaultPreAuthTimeout,
		idleReadTimeout: defaultIdleReadTimeout,
		trustedProxies:  trusted,
		nodeName:        initNodeName,
		clients:         make(map[*Client]struct{}),
		preAuthIPConns:  make(map[string]int),
		ipConns:         make(map[string]int),
		connectRL:       make(map[string]*ipConnBucket),
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", h.handleHealth)
	if cfg != nil && cfg.Mode == config.ModeNode {
		mux.HandleFunc("/", h.handleNodeDirectRejected)
	} else {
		mux.HandleFunc("/ws", h.handleWebSocket)
		mux.HandleFunc("/", h.handleWebSocket)
	}

	listenAddr := "127.0.0.1:0"
	if cfg != nil && cfg.ListenAddr != "" {
		listenAddr = cfg.ListenAddr
	}
	h.httpServer = &http.Server{
		Addr:              listenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	return h
}

// Identity возвращает постоянный или временный ключ Ed25519 этого узла.
func (h *Hub) Identity() *e2e.Identity {
	return h.identity
}

// SetIdentity задаёт ключ узла (используется в cmd/graffiti-server для общего node.key с NodeClient).
func (h *Hub) SetIdentity(id *e2e.Identity) {
	if id != nil {
		h.identity = id
	}
}

// SetNodeMetadata обновляет код комнаты, одобренное название и лимит клиентов от релея.
func (h *Hub) SetNodeMetadata(code, nodeName string, maxClients int) {
	h.nodeMu.Lock()
	h.nodeCode = code
	if clean := config.SanitizeDisplayText(nodeName); clean != "" {
		h.nodeName = clean
	}
	h.nodeMu.Unlock()
	if maxClients > 0 {
		h.mu.Lock()
		h.maxClients = maxClients + 4
		h.mu.Unlock()
	}
}

// NodeMetadata возвращает текущие код комнаты и отображаемое имя узла.
func (h *Hub) NodeMetadata() (string, string) {
	h.nodeMu.RLock()
	defer h.nodeMu.RUnlock()
	return h.nodeCode, h.nodeName
}

// NodeDisplayName возвращает отображаемое имя узла для клиентов.
func (h *Hub) NodeDisplayName() string {
	h.nodeMu.RLock()
	defer h.nodeMu.RUnlock()
	return h.nodeName
}

// Start запускает прослушивание HTTP/WebSocket.
func (h *Hub) Start() error {
	ln, err := net.Listen("tcp", h.cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("listen %s: %w", h.cfg.ListenAddr, err)
	}
	h.log.Info("WebSocket server started", "addr", h.cfg.ListenAddr, "tls", h.cfg.TLSEnabled)

	go func() {
		var serveErr error
		if h.cfg.TLSEnabled {
			serveErr = h.httpServer.ServeTLS(ln, h.cfg.TLSCertFile, h.cfg.TLSKeyFile)
		} else {
			serveErr = h.httpServer.Serve(ln)
		}
		if serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) {
			h.log.Error("HTTP/WS server error", "err", serveErr)
		}
	}()
	return nil
}

// Shutdown корректно закрывает все активные WebSocket-соединения и HTTP-сервер,
// ожидая завершения обработчиков перед закрытием БД.
func (h *Hub) Shutdown(ctx context.Context) error {
	h.mu.Lock()
	h.shuttingDown = true
	h.mu.Unlock()
	for _, c := range h.snapshotClients() {
		c.closeWith(websocket.StatusGoingAway, "server shutting down")
	}
	var err error
	if h.httpServer != nil {
		err = h.httpServer.Shutdown(ctx)
	}
	done := make(chan struct{})
	go func() {
		h.clientWG.Wait()
		close(done)
	}()
	select {
	case <-done:
		return err
	case <-ctx.Done():
		if err != nil {
			return err
		}
		return ctx.Err()
	}
}

// KickUUID немедленно разрывает активные сессии игрока (например, при удалении из whitelist).
func (h *Hub) KickUUID(uuid, reason string) int {
	h.sessions.RevokeUUID(uuid)

	kicked := 0
	for _, c := range h.snapshotClients() {
		if c.authenticatedUUID() == uuid {
			c.sendErrorAndClose(0, protocol.ErrNotWhitelisted, reason, websocket.StatusPolicyViolation, reason)
			kicked++
		}
	}
	return kicked
}

// NotifyRoleChanged рассылает обновление прав администратора активным сессиям игрока без перезахода.
func (h *Hub) NotifyRoleChanged(uuid string, isAdmin bool) int {
	frame := protocol.EncodeRoleUpdate(protocol.RoleUpdateMsg{IsAdmin: isAdmin})
	notified := 0
	for _, c := range h.snapshotClients() {
		if c.authenticatedUUID() == uuid {
			c.enqueue(frame)
			notified++
		}
	}
	return notified
}

// InvalidateMirrors сбрасывает активный контекст и подписки у клиентов, подключённых через удалённые зеркала.
func (h *Hub) InvalidateMirrors(removedNormalizedAddrs []string) int {
	if len(removedNormalizedAddrs) == 0 {
		return 0
	}
	set := make(map[string]struct{}, len(removedNormalizedAddrs))
	for _, a := range removedNormalizedAddrs {
		set[a] = struct{}{}
	}

	invalidated := 0
	for _, c := range h.snapshotClients() {
		if c.usesAnyMirror(set) {
			c.resetWorldContext(0, "server mirror was removed by administrator")
			invalidated++
		}
	}
	return invalidated
}

// NotifyBackendMerged переводит клиентов со старого бэкенда на объединённый без перезахода.
func (h *Hub) NotifyBackendMerged(sourceID, targetID int64, targetName string) int {
	notified := 0
	for _, c := range h.snapshotClients() {
		if c.rebindMergedBackend(sourceID, targetID, targetName) {
			notified++
		}
	}
	return notified
}

func (h *Hub) prepareBroadcastLayers(stored []storage.StoredLayer) ([]storage.StoredLayer, []protocol.WireLayer) {
	validStored := make([]storage.StoredLayer, 0, len(stored))
	wireLayers := make([]protocol.WireLayer, 0, len(stored))
	for _, sl := range stored {
		wl, err := toWireLayer(sl)
		if err != nil {
			continue
		}
		validStored = append(validStored, sl)
		wireLayers = append(wireLayers, wl)
	}
	return validStored, wireLayers
}

// BroadcastDrawing рассылает новый рисунок только подписанным клиентам из того же server/backend/dimension.
func (h *Hub) BroadcastDrawing(serverID, backendID int64, dimensionID string, stored []storage.StoredLayer) {
	if len(stored) == 0 {
		return
	}

	validStored, wireLayers := h.prepareBroadcastLayers(stored)
	if len(wireLayers) == 0 {
		return
	}

	maxCount, maxBytes := snapshotBatchLimits(h.cfg)
	for _, c := range h.snapshotClients() {
		filtered := c.filterSubscribedLayers(serverID, backendID, dimensionID, validStored, wireLayers)
		if len(filtered) > 0 {
			for _, batch := range packWireLayerBatches(filtered, maxCount, maxBytes) {
				c.enqueue(protocol.EncodeUpdatePush(protocol.UpdatePushMsg{Layers: batch}))
			}
		}
	}
}

// BroadcastDelete рассылает удаление рисунка всем клиентам с активным контекстом того же мира.
func (h *Hub) BroadcastDelete(serverID, backendID int64, dimensionID string, drawingID int64) {
	frame := protocol.EncodeDeletePush(protocol.DeletePushMsg{DrawingID: drawingID})
	for _, c := range h.snapshotClients() {
		if c.matchesWorld(serverID, backendID, dimensionID) {
			c.enqueue(frame)
		}
	}
}

// BroadcastEdit рассылает новую версию рисунка как удаление старой + новые слои (тот же drawing_id и seq).
// Это понимают и клиенты без поддержки MsgEdit; DeletePush уходит всем в мире, чтобы снять старые слои
// даже там, где новых слоёв в подписке нет.
func (h *Hub) BroadcastEdit(serverID, backendID int64, dimensionID string, drawingID int64, stored []storage.StoredLayer) {
	deleteFrame := protocol.EncodeDeletePush(protocol.DeletePushMsg{DrawingID: drawingID})
	validStored, wireLayers := h.prepareBroadcastLayers(stored)
	maxCount, maxBytes := snapshotBatchLimits(h.cfg)
	for _, c := range h.snapshotClients() {
		if !c.matchesWorld(serverID, backendID, dimensionID) {
			continue
		}
		c.enqueue(deleteFrame)
		if filtered := c.filterSubscribedLayers(serverID, backendID, dimensionID, validStored, wireLayers); len(filtered) > 0 {
			for _, batch := range packWireLayerBatches(filtered, maxCount, maxBytes) {
				c.enqueue(protocol.EncodeUpdatePush(protocol.UpdatePushMsg{Layers: batch}))
			}
		}
	}
}

func wireLayerSize(wl protocol.WireLayer) int {
	return wireLayerBaseOverhead + len(wl.AuthorName) + len(wl.Texels)
}

func snapshotBatchLimits(cfg *config.Config) (int, int) {
	maxCount := 512
	if cfg != nil && cfg.MaxSnapshotsPerMessage > 0 {
		maxCount = cfg.MaxSnapshotsPerMessage
	}
	maxBytes := maxSnapshotBatchBytes
	if cfg != nil && cfg.MaxMessageBytes > 0 {
		if half := int(cfg.MaxMessageBytes / 2); half >= 4096 && half < maxBytes {
			maxBytes = half
		}
		safeCap := int(cfg.MaxMessageBytes) - 4096
		if safeCap < 1024 {
			safeCap = max(512, int(cfg.MaxMessageBytes)/2)
		}
		if safeCap < maxBytes {
			maxBytes = safeCap
		}
	}
	return maxCount, maxBytes
}

func packWireLayerBatches(wireLayers []protocol.WireLayer, maxCount, maxBytes int) [][]protocol.WireLayer {
	if maxCount <= 0 {
		maxCount = 512
	}
	if maxBytes <= 0 {
		maxBytes = maxSnapshotBatchBytes
	}
	if len(wireLayers) == 0 {
		return [][]protocol.WireLayer{nil}
	}

	var batches [][]protocol.WireLayer
	var current []protocol.WireLayer
	currentBytes := 0
	for _, wl := range wireLayers {
		estBytes := wireLayerSize(wl)
		if len(current) > 0 && (len(current) >= maxCount || currentBytes+estBytes > maxBytes) {
			batches = append(batches, current)
			current = nil
			currentBytes = 0
		}
		current = append(current, wl)
		currentBytes += estBytes
	}
	if len(current) > 0 {
		batches = append(batches, current)
	}
	if len(batches) == 0 {
		return [][]protocol.WireLayer{nil}
	}
	return batches
}

// RestoreLogLimit — сколько последних удалений показывать в журнале.
const RestoreLogLimit = 10

// ListDeleted возвращает журнал удалений с готовыми для чата именами удаливших.
func (h *Hub) ListDeleted(ctx context.Context, f storage.DeletedFilter) ([]storage.DeletedDrawing, []string, error) {
	list, err := h.store.ListDeletedDrawings(ctx, f, RestoreLogLimit)
	if err != nil {
		return nil, nil, err
	}
	names := make([]string, len(list))
	for i, d := range list {
		names[i] = h.displayName(d.DeletedBy, d.AuthorUUID, d.AuthorName)
	}
	return list, names, nil
}

// RestoreDrawing восстанавливает рисунок с лимитами из конфига и сразу рассылает его слои
// всем подписанным игрокам того мира, где он был.
func (h *Hub) RestoreDrawing(ctx context.Context, p storage.RestoreDrawingParams) (storage.RestoreDrawingResult, error) {
	p.MaxDrawingsPerPlayer = h.cfg.MaxDrawingsPerPlayer
	p.MaxTexelsPerPlayer = h.cfg.MaxTexelsPerPlayer
	p.MaxBytesPerPlayer = h.cfg.MaxBytesPerPlayer
	p.MaxLayersPerFace = h.cfg.MaxLayersPerFace
	p.MaxLayersPerBlock = h.cfg.MaxLayersPerBlock
	res, err := h.store.RestoreDrawing(ctx, p)
	if err != nil {
		return res, err
	}
	h.log.Info("graffiti restored",
		"drawing_id", res.DrawingID, "seq", res.Seq, "author", res.AuthorName,
		"by", p.RequesterUUID, "layers", len(res.StoredLayers))
	h.BroadcastDrawing(res.ServerID, res.BackendID, res.DimensionID, res.StoredLayers)
	return res, nil
}

// displayName — ник по UUID из whitelist/админов; для самоудаления — ник автора.
func (h *Hub) displayName(uuid, authorUUID, authorName string) string {
	if uuid == "" {
		return "?"
	}
	if uuid == authorUUID {
		return authorName
	}
	if h.whitelist != nil {
		if e, ok := h.whitelist.IsAllowed(uuid); ok && e.Name != "" {
			return e.Name
		}
	}
	if h.admins != nil {
		for _, a := range h.admins.List() {
			if a.UUID == uuid && a.Name != "" {
				return a.Name
			}
		}
	}
	if len(uuid) > 8 {
		return uuid[:8]
	}
	return uuid
}

func (h *Hub) snapshotClients() []*Client {
	h.mu.RLock()
	active := make([]*Client, 0, len(h.clients))
	for c := range h.clients {
		active = append(active, c)
	}
	h.mu.RUnlock()
	return active
}

func (h *Hub) handleHealth(w http.ResponseWriter, r *http.Request) {
	mode := "standalone"
	if h.cfg != nil && h.cfg.Mode != "" {
		mode = h.cfg.Mode
	}
	code, _ := h.NodeMetadata()
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	_, _ = fmt.Fprintf(w, `{"status":"ok","mode":%q,"code":%q}`, mode, code)
}

func (h *Hub) handleNodeDirectRejected(w http.ResponseWriter, r *http.Request) {
	http.Error(w, "direct client connections disabled in node mode; connect through relay room code", http.StatusForbidden)
}

// ServeStream обслуживает входящий поток клиента (например, через туннель релея).
func (h *Hub) ServeStream(ctx context.Context, conn FrameConn, clientAddr string) {
	if status, msg := h.reserveConnSlot(clientAddr); status != 0 {
		h.log.Warn("Stream connection rejected by limit", "remote", clientAddr, "status", status, "reason", msg)
		wCtx, wCancel := context.WithTimeout(ctx, 2*time.Second)
		_ = conn.WriteFrame(wCtx, protocol.EncodeError(0, protocol.ErrNodeBusy, msg))
		wCancel()
		_ = conn.Close(websocket.StatusTryAgainLater, msg)
		return
	}
	clientCtx, clientCancel := context.WithCancel(ctx)
	defer clientCancel()
	client := newClient(h, conn, clientAddr, clientCancel)
	defer h.releaseConnSlot(clientAddr, client)

	if !h.registerClientWorker(client) {
		_ = conn.Close(websocket.StatusGoingAway, "server shutting down")
		return
	}
	defer h.clientWG.Done()
	defer h.removeClient(client)

	client.run(clientCtx)
}

func (h *Hub) resolveClientIP(r *http.Request) string {
	if peer, untrusted := e2e.UntrustedProxyHeaderPeer(r, h.trustedProxies); untrusted && h.log != nil {
		nowSec := time.Now().Unix()
		prevSec := h.lastUntrustedProxyWarn.Load()
		if nowSec-prevSec >= 60 && h.lastUntrustedProxyWarn.CompareAndSwap(prevSec, nowSec) {
			h.log.Warn("ignoring forwarded IP headers from untrusted peer",
				"peer", peer,
				"hint", "add proxy CIDR to trusted_proxies if running behind a reverse proxy",
			)
		}
	}
	return e2e.ResolveRemoteAddr(r, h.trustedProxies)
}

func (h *Hub) handleWebSocket(w http.ResponseWriter, r *http.Request) {
	clientIP := h.resolveClientIP(r)
	if !h.allowConnectRate(clientIP) {
		http.Error(w, "too many connection attempts from your IP", http.StatusTooManyRequests)
		return
	}
	if status, msg := h.reserveConnSlot(clientIP); status != 0 {
		h.log.Warn("WebSocket connection rejected by limit", "remote", clientIP, "status", status, "reason", msg)
		http.Error(w, msg, status)
		return
	}

	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		Subprotocols:       []string{"graffiti.v1"},
		InsecureSkipVerify: true, // Non-browser Java clients may send arbitrary or empty Origin headers.
	})
	if err != nil {
		h.releaseConnSlot(clientIP, nil)
		h.log.Debug("WebSocket accept error", "remote", clientIP, "err", err)
		return
	}
	conn.SetReadLimit(h.cfg.MaxMessageBytes + 128)

	clientCtx, clientCancel := context.WithCancel(r.Context())
	defer clientCancel()
	client := newClient(h, newWSFrameConn(conn), clientIP, clientCancel)
	defer h.releaseConnSlot(clientIP, client)
	if !h.registerClientWorker(client) {
		_ = conn.Close(websocket.StatusGoingAway, "server shutting down")
		return
	}
	defer h.clientWG.Done()
	defer h.removeClient(client)

	client.run(clientCtx)
}

func (h *Hub) allowConnectRate(clientIP string) bool {
	key := e2e.NormalizeIPLimitKey(clientIP)
	now := time.Now()
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.connectRL) > 4096 {
		for k, v := range h.connectRL {
			if now.Sub(v.lastCheck) > 10*time.Minute {
				delete(h.connectRL, k)
			}
		}
	}
	b, ok := h.connectRL[key]
	if !ok {
		b = &ipConnBucket{tokens: hubConnectBurst, lastCheck: now}
		h.connectRL[key] = b
	} else {
		elapsed := now.Sub(b.lastCheck).Seconds()
		b.lastCheck = now
		b.tokens += elapsed * (hubConnectRatePerMin / 60.0)
		if b.tokens > hubConnectBurst {
			b.tokens = hubConnectBurst
		}
	}
	if b.tokens < 1.0 {
		return false
	}
	b.tokens -= 1.0
	return true
}

func (h *Hub) reserveConnSlot(clientIP string) (int, string) {
	limitKey := e2e.NormalizeIPLimitKey(clientIP)
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.shuttingDown {
		return http.StatusServiceUnavailable, "server shutting down"
	}
	if h.maxClients > 0 && h.activeConns >= h.maxClients {
		return http.StatusServiceUnavailable, "server connection limit reached"
	}
	if h.maxPreAuthConns > 0 && h.preAuthConns >= h.maxPreAuthConns {
		return http.StatusServiceUnavailable, "too many unauthenticated handshakes in progress"
	}
	if h.maxPreAuthPerIP > 0 && limitKey != "" && h.preAuthIPConns[limitKey] >= h.maxPreAuthPerIP {
		return http.StatusTooManyRequests, "too many unauthenticated connections from your IP"
	}
	if h.maxClientsPerIP > 0 && limitKey != "" && h.ipConns[limitKey] >= h.maxClientsPerIP {
		return http.StatusTooManyRequests, "too many concurrent connections from your IP"
	}
	h.activeConns++
	h.preAuthConns++
	if limitKey != "" {
		h.preAuthIPConns[limitKey]++
		h.ipConns[limitKey]++
	}
	return 0, ""
}

func (h *Hub) releasePreAuthSlot(clientIP string) {
	limitKey := e2e.NormalizeIPLimitKey(clientIP)
	h.mu.Lock()
	if h.preAuthConns > 0 {
		h.preAuthConns--
	}
	if limitKey != "" {
		if n := h.preAuthIPConns[limitKey]; n <= 1 {
			delete(h.preAuthIPConns, limitKey)
		} else {
			h.preAuthIPConns[limitKey] = n - 1
		}
	}
	h.mu.Unlock()
}

func (h *Hub) releaseConnSlot(clientIP string, client *Client) {
	stillPreAuth := client == nil || client.claimPreAuthRelease()
	limitKey := e2e.NormalizeIPLimitKey(clientIP)
	h.mu.Lock()
	if h.activeConns > 0 {
		h.activeConns--
	}
	if stillPreAuth {
		if h.preAuthConns > 0 {
			h.preAuthConns--
		}
		if limitKey != "" {
			if n := h.preAuthIPConns[limitKey]; n <= 1 {
				delete(h.preAuthIPConns, limitKey)
			} else {
				h.preAuthIPConns[limitKey] = n - 1
			}
		}
	}
	if limitKey != "" {
		if n := h.ipConns[limitKey]; n <= 1 {
			delete(h.ipConns, limitKey)
		} else {
			h.ipConns[limitKey] = n - 1
		}
	}
	h.mu.Unlock()
}

func (h *Hub) registerClientWorker(c *Client) bool {
	h.mu.Lock()
	if h.shuttingDown {
		h.mu.Unlock()
		return false
	}
	h.clients[c] = struct{}{}
	h.clientWG.Add(1)
	h.mu.Unlock()
	return true
}

func (h *Hub) addClient(c *Client) {
	h.mu.Lock()
	h.clients[c] = struct{}{}
	h.mu.Unlock()
}

func (h *Hub) removeClient(c *Client) {
	h.mu.Lock()
	delete(h.clients, c)
	h.mu.Unlock()
}
