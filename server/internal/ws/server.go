package ws

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/storage"
)

// Hub управляет WebSocket-подключениями, подписками и рассылкой обновлений граффити.
type Hub struct {
	cfg       *config.Config
	log       *slog.Logger
	store     *storage.Store
	whitelist *auth.WhitelistStore
	admins    *auth.AdminStore
	sessions  *auth.SessionStore
	mirrors   *mirrors.Store
	mojang    *mojang.Client

	httpServer *http.Server

	mu      sync.RWMutex
	clients map[*Client]struct{}
}

// NewHub создаёт WebSocket-сервер граффити.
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
	h := &Hub{
		cfg:       cfg,
		log:       log,
		store:     store,
		whitelist: whitelist,
		admins:    admins,
		sessions:  sessions,
		mirrors:   mirrorsStore,
		mojang:    mojangClient,
		clients:   make(map[*Client]struct{}),
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", h.handleHealth)
	mux.HandleFunc("/ws", h.handleWebSocket)
	mux.HandleFunc("/", h.handleWebSocket)

	h.httpServer = &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}
	return h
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

// Shutdown корректно закрывает все активные WebSocket-соединения и HTTP-сервер.
func (h *Hub) Shutdown(ctx context.Context) error {
	for _, c := range h.snapshotClients() {
		c.closeWith(websocket.StatusGoingAway, "server shutting down")
	}
	return h.httpServer.Shutdown(ctx)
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
			c.resetWorldContext("server mirror was removed by administrator")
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

// BroadcastDrawing рассылает новый рисунок только подписанным клиентам из того же server/backend/dimension.
func (h *Hub) BroadcastDrawing(serverID, backendID int64, dimensionID string, stored []storage.StoredLayer) {
	if len(stored) == 0 {
		return
	}

	wireLayers := make([]protocol.WireLayer, 0, len(stored))
	for _, sl := range stored {
		wl, err := toWireLayer(sl)
		if err != nil {
			continue
		}
		wireLayers = append(wireLayers, wl)
	}
	if len(wireLayers) == 0 {
		return
	}

	for _, c := range h.snapshotClients() {
		filtered := c.filterSubscribedLayers(serverID, backendID, dimensionID, stored, wireLayers)
		if len(filtered) > 0 {
			c.enqueue(protocol.EncodeUpdatePush(protocol.UpdatePushMsg{Layers: filtered}))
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
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(`{"status":"ok"}`))
}

func (h *Hub) handleWebSocket(w http.ResponseWriter, r *http.Request) {
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		Subprotocols:       []string{"graffiti.v1"},
		InsecureSkipVerify: true, // Не-браузерные Java-клиенты могут слать произвольный или пустой Origin.
	})
	if err != nil {
		h.log.Debug("WebSocket accept error", "remote", r.RemoteAddr, "err", err)
		return
	}
	conn.SetReadLimit(h.cfg.MaxMessageBytes)

	client := newClient(h, conn, r.RemoteAddr)
	h.addClient(client)
	defer h.removeClient(client)

	client.run(r.Context())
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
