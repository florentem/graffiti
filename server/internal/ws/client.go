package ws

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/protocol"
	"graffiti-server/internal/storage"
)

type chunkSub struct {
	active bool
	minX   int32
	maxX   int32
	minZ   int32
	maxZ   int32
}

func (s chunkSub) contains(cx, cz int32) bool {
	return s.active && cx >= s.minX && cx <= s.maxX && cz >= s.minZ && cz <= s.maxZ
}

type worldCtxState struct {
	active         bool
	serverID       int64
	serverName     string
	normalizedAddr string
	backendID      int64
	backendName    string
	dimensionID    string
	biomeZoomSeed  int64
	seenMatch      int
	seenMismatch   int
}

type outboundItem struct {
	frame       []byte
	rawPlain    bool
	closeAfter  bool
	closeCode   websocket.StatusCode
	closeReason string
}

// Client представляет одно WebSocket- или туннельное подключение игрока.
type Client struct {
	hub        *Hub
	conn       FrameConn
	remoteAddr string

	sendCh    chan outboundItem
	closeOnce sync.Once
	cancel    context.CancelFunc

	contextRL     *tokenBucket
	createRL      *tokenBucket
	fingerprintRL *tokenBucket
	subscribeRL   *tokenBucket
	deleteRL      *tokenBucket
	whitelistRL   *tokenBucket
	mirrorRL      *tokenBucket

	mu              sync.RWMutex
	e2eDone         bool
	e2eSess         *e2e.Session
	protoVersion    uint16
	clientMinVer    uint16
	clientMaxVer    uint16
	helloDone       bool
	authAttempts    int
	challengeID     string
	challengeExp    time.Time
	authed          bool
	preAuthReleased bool
	uuidStr         string
	uuidBytes       [16]byte
	username        string
	sessionToken    string
	world           worldCtxState
	sub             chunkSub
}

const (
	maxSnapshotBatchBytes  = 512 * 1024
	wireLayerBaseOverhead  = 112
	maxAuthAttemptsPerConn = 3
	mojangVerifyTimeout    = 15 * time.Second
)

func newClient(hub *Hub, conn FrameConn, remoteAddr string) *Client {
	return &Client{
		hub:           hub,
		conn:          conn,
		remoteAddr:    remoteAddr,
		sendCh:        make(chan outboundItem, 256),
		contextRL:     newTokenBucket(hub.cfg.WorldContextRatePerMin, hub.cfg.WorldContextBurst),
		createRL:      newTokenBucket(hub.cfg.CreateRatePerMin, hub.cfg.CreateBurst),
		fingerprintRL: newTokenBucket(hub.cfg.FingerprintRatePerMin, hub.cfg.FingerprintBurst),
		subscribeRL:   newTokenBucket(120, 20),
		deleteRL:      newTokenBucket(60, 15),
		whitelistRL:   newTokenBucket(30, 10),
		mirrorRL:      newTokenBucket(60, 15),
	}
}

func (c *Client) run(parentCtx context.Context) {
	ctx, cancel := context.WithCancel(parentCtx)
	c.cancel = cancel
	defer cancel()

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		c.writeLoop(ctx)
	}()

	c.readLoop(ctx)
	cancel()
	wg.Wait()
}

func (c *Client) writeLoop(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case item, ok := <-c.sendCh:
			if !ok {
				return
			}
			out := item.frame
			protoVer := c.getProtoVersion()
			if protoVer == 0 {
				protoVer = protocol.ProtocolVersion
			}
			if len(out) >= protocol.HeaderSize {
				out = protocol.WithVersion(protoVer, out)
			}
			if !item.rawPlain && len(out) > 0 {
				if sess := c.getE2ESession(); sess != nil {
					seq, ct, err := sess.SealWithHeader(protoVer, protocol.MsgEncrypted, 0, 0, out)
					if err != nil {
						c.closeWith(websocket.StatusInternalError, "e2e seal error")
						return
					}
					out = protocol.EncodeEncryptedVersion(protoVer, 0, seq, ct)
				}
			}
			wCtx, wCancel := context.WithTimeout(ctx, 10*time.Second)
			err := c.conn.WriteFrame(wCtx, out)
			wCancel()
			if err != nil {
				c.closeWith(websocket.StatusInternalError, "write error")
				return
			}
			if item.closeAfter {
				c.closeWith(item.closeCode, item.closeReason)
				return
			}
		}
	}
}

func (c *Client) readLoop(ctx context.Context) {
	preAuthTimeout := c.hub.preAuthTimeout
	if preAuthTimeout <= 0 {
		preAuthTimeout = defaultPreAuthTimeout
	}
	idleTimeout := c.hub.idleReadTimeout
	if idleTimeout <= 0 {
		idleTimeout = defaultIdleReadTimeout
	}
	authDeadline := time.Now().Add(preAuthTimeout)

	for {
		var readCtx context.Context
		var readCancel context.CancelFunc
		if c.isAuthenticated() {
			readCtx, readCancel = context.WithTimeout(ctx, idleTimeout)
		} else {
			readCtx, readCancel = context.WithDeadline(ctx, authDeadline)
		}
		data, err := c.conn.ReadFrame(readCtx)
		readCancel()
		if err != nil {
			if errors.Is(err, errNonBinaryMessage) {
				c.sendErrorAndCloseRaw(0, protocol.ErrBadProtocol, "expected binary WebSocket frames",
					websocket.StatusUnsupportedData, "binary only")
				waitFlushClose(ctx)
			}
			return
		}
		frame, err := protocol.DecodeFrame(data)
		if err != nil {
			if c.getE2ESession() == nil {
				c.sendErrorAndCloseRaw(0, protocol.ErrBadProtocol, err.Error(),
					websocket.StatusProtocolError, "malformed frame")
				waitFlushClose(ctx)
				return
			}
			c.sendError(0, protocol.ErrBadProtocol, err.Error())
			continue
		}
		sess := c.getE2ESession()
		if sess == nil {
			if frame.Type != protocol.MsgE2EInit {
				if frame.Version < protocol.ProtocolMinVersion || frame.Version > protocol.ProtocolVersion {
					msg := fmt.Sprintf("unsupported protocol version: %d (supported %d..%d)",
						frame.Version, protocol.ProtocolMinVersion, protocol.ProtocolVersion)
					c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrBadProtocol, msg,
						websocket.StatusProtocolError, "unsupported protocol version")
				} else {
					c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrBadProtocol, "E2E handshake (E2EInit) required first",
						websocket.StatusProtocolError, "e2e required")
				}
				waitFlushClose(ctx)
				return
			}
			if !c.handleE2EInit(frame) {
				waitFlushClose(ctx)
				return
			}
			continue
		}

		negVer := c.getProtoVersion()
		if frame.Version != negVer {
			c.sendErrorAndClose(frame.RequestID, protocol.ErrBadProtocol,
				fmt.Sprintf("unsupported protocol version: %d (negotiated %d)", frame.Version, negVer),
				websocket.StatusProtocolError, "unsupported protocol version")
			waitFlushClose(ctx)
			return
		}

		// Защита от downgrade-атаки: после завершения E2E разрешены только зашифрованные кадры MsgEncrypted.
		if frame.Type != protocol.MsgEncrypted {
			c.sendErrorAndClose(frame.RequestID, protocol.ErrBadProtocol, "encrypted frame required after E2E handshake",
				websocket.StatusPolicyViolation, "plaintext disallowed after e2e")
			waitFlushClose(ctx)
			return
		}
		if frame.Flags != 0 || frame.RequestID != 0 {
			c.sendErrorAndClose(0, protocol.ErrBadProtocol, "encrypted wrapper header flags and requestId must be zero",
				websocket.StatusPolicyViolation, "invalid encrypted header")
			waitFlushClose(ctx)
			return
		}
		enc, err := protocol.DecodeEncrypted(frame.Payload)
		if err != nil {
			c.closeWith(websocket.StatusPolicyViolation, "malformed encrypted frame")
			return
		}
		plainBytes, err := sess.OpenWithHeader(frame.Version, frame.Type, frame.Flags, frame.RequestID, enc.Seq, enc.Ciphertext)
		if err != nil {
			c.closeWith(websocket.StatusPolicyViolation, "E2E decryption failed")
			return
		}
		innerFrame, err := protocol.DecodeFrame(plainBytes)
		if err != nil {
			c.sendError(0, protocol.ErrBadProtocol, err.Error())
			continue
		}
		if innerFrame.Version != negVer {
			c.sendErrorAndClose(innerFrame.RequestID, protocol.ErrBadProtocol,
				fmt.Sprintf("unsupported inner protocol version: %d (negotiated %d)", innerFrame.Version, negVer),
				websocket.StatusProtocolError, "unsupported protocol version")
			waitFlushClose(ctx)
			return
		}
		c.handleFrame(ctx, innerFrame)
	}
}

func waitFlushClose(ctx context.Context) {
	t := time.NewTimer(2 * time.Second)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}

func (c *Client) handleE2EInit(frame protocol.Frame) bool {
	msg, err := protocol.DecodeE2EInitWithVersion(frame.Version, frame.Payload)
	if err != nil {
		c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrBadProtocol, err.Error(),
			websocket.StatusProtocolError, "invalid e2e init")
		return false
	}
	low := max(msg.MinVersion, protocol.ProtocolMinVersion)
	high := min(msg.MaxVersion, protocol.ProtocolVersion)
	if low > high {
		c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrBadProtocol,
			fmt.Sprintf("unsupported protocol range [%d..%d], server supports [%d..%d]",
				msg.MinVersion, msg.MaxVersion, protocol.ProtocolMinVersion, protocol.ProtocolVersion),
			websocket.StatusProtocolError, "unsupported protocol version")
		return false
	}
	negotiated := high

	expectedCode, _ := c.hub.NodeMetadata()
	if expectedCode != "" {
		normCode, err := e2e.NormalizeRoomCode(msg.RoomCode)
		if err != nil || normCode != expectedCode {
			c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrUnknownRoomCode, "room code mismatch",
				websocket.StatusPolicyViolation, "room code mismatch")
			return false
		}
		msg.RoomCode = normCode
	} else if msg.RoomCode != "" {
		c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrUnknownRoomCode, "direct server does not use room codes",
			websocket.StatusPolicyViolation, "unexpected room code")
		return false
	}

	sess, srvEcdhPub, srvRnd, sig, err := e2e.AcceptHandshake(
		c.hub.Identity(),
		msg.ClientEcdhPub[:],
		msg.ClientRandom[:],
		msg.RoomCode,
	)
	if err != nil {
		c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrBadProtocol, err.Error(),
			websocket.StatusProtocolError, "e2e handshake failed")
		return false
	}

	var resp protocol.E2EResponseMsg
	copy(resp.NodePubKey[:], c.hub.Identity().PubKey)
	copy(resp.ServerEcdhPub[:], srvEcdhPub)
	copy(resp.ServerRandom[:], srvRnd)
	copy(resp.Signature[:], sig)
	resp.SelectedVersion = negotiated
	resp.ServerMinVersion = protocol.ProtocolMinVersion
	resp.ServerMaxVersion = protocol.ProtocolVersion

	c.mu.Lock()
	c.e2eSess = sess
	c.e2eDone = true
	c.protoVersion = negotiated
	c.clientMinVer = msg.MinVersion
	c.clientMaxVer = msg.MaxVersion
	c.mu.Unlock()

	c.enqueueRaw(protocol.EncodeE2EResponse(frame.RequestID, resp))
	return true
}

func (c *Client) getProtoVersion() uint16 {
	c.mu.RLock()
	v := c.protoVersion
	c.mu.RUnlock()
	return v
}

func (c *Client) getProtoRange() (ver, minVer, maxVer uint16) {
	c.mu.RLock()
	ver = c.protoVersion
	minVer = c.clientMinVer
	maxVer = c.clientMaxVer
	c.mu.RUnlock()
	return ver, minVer, maxVer
}

func (c *Client) getE2ESession() *e2e.Session {
	c.mu.RLock()
	sess := c.e2eSess
	c.mu.RUnlock()
	return sess
}

func (c *Client) handleFrame(ctx context.Context, frame protocol.Frame) {
	if frame.Type == protocol.MsgHello {
		c.handleHello(frame)
		return
	}
	if !c.isHelloDone() {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, "handshake (Hello) required first")
		return
	}
	if frame.Type == protocol.MsgAuth {
		c.handleAuth(ctx, frame)
		return
	}
	if !c.isAuthenticated() {
		c.sendError(frame.RequestID, protocol.ErrUnauthorized, "authentication required")
		return
	}

	// Проверяем актуальность whitelist при каждом действии и продлеваем токен.
	if !c.ensureStillWhitelistedAndTouch(frame.RequestID) {
		return
	}

	switch frame.Type {
	case protocol.MsgPing:
		c.handlePing(frame)
	case protocol.MsgWorldContext:
		c.handleWorldContext(ctx, frame)
	case protocol.MsgChunkFingerprints:
		c.handleChunkFingerprints(ctx, frame)
	case protocol.MsgSubscribe:
		c.handleSubscribe(ctx, frame)
	case protocol.MsgCreate:
		c.handleCreate(ctx, frame)
	case protocol.MsgDelete:
		c.handleDelete(ctx, frame)
	case protocol.MsgEdit:
		c.handleEdit(ctx, frame)
	case protocol.MsgRestore:
		c.handleRestore(ctx, frame)
	case protocol.MsgWhitelist:
		c.handleWhitelist(ctx, frame)
	case protocol.MsgMirror:
		c.handleMirror(frame)
	default:
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, fmt.Sprintf("unknown message type: %d", frame.Type))
	}
}

func (c *Client) handleHello(frame protocol.Frame) {
	negVer, cliMin, cliMax := c.getProtoRange()
	hello, err := protocol.DecodeHelloWithVersion(negVer, frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}
	if negVer >= 6 && (hello.MinVersion != cliMin || hello.MaxVersion != cliMax) {
		c.sendErrorAndClose(frame.RequestID, protocol.ErrBadProtocol, "protocol range mismatch (possible downgrade)",
			websocket.StatusPolicyViolation, "protocol range mismatch")
		return
	}
	c.mu.Lock()
	if c.helloDone {
		c.mu.Unlock()
		c.sendErrorAndClose(frame.RequestID, protocol.ErrBadProtocol, "duplicate Hello handshake",
			websocket.StatusProtocolError, "duplicate hello")
		return
	}
	c.mu.Unlock()

	sess := c.getE2ESession()
	if sess == nil || sess.MojangServerID() == "" {
		c.sendErrorAndCloseRaw(frame.RequestID, protocol.ErrBadProtocol, "E2E session required before Hello",
			websocket.StatusProtocolError, "e2e required")
		return
	}
	serverID := sess.MojangServerID()
	exp := time.Now().Add(time.Duration(c.hub.cfg.AuthChallengeTTLSeconds) * time.Second)

	c.mu.Lock()
	if c.helloDone {
		c.mu.Unlock()
		c.sendErrorAndClose(frame.RequestID, protocol.ErrBadProtocol, "duplicate Hello handshake",
			websocket.StatusProtocolError, "duplicate hello")
		return
	}
	c.helloDone = true
	c.challengeID = serverID
	c.challengeExp = exp
	c.mu.Unlock()

	c.hub.log.Debug("received Hello", "remote", c.remoteAddr, "mod_version", hello.ClientModVersion, "proto", negVer)
	c.enqueue(protocol.EncodeAuthChallengeVersion(negVer, frame.RequestID, protocol.AuthChallengeMsg{
		ServerID:           serverID,
		ChallengeExpiresAt: exp.UnixMilli(),
		NodeName:           c.hub.NodeDisplayName(),
		ServerMinVersion:   protocol.ProtocolMinVersion,
		ServerMaxVersion:   protocol.ProtocolVersion,
	}))
}

func (c *Client) handleAuth(ctx context.Context, frame protocol.Frame) {
	msg, err := protocol.DecodeAuth(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	c.mu.Lock()
	if c.authed {
		c.mu.Unlock()
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, "already authenticated")
		return
	}
	c.authAttempts++
	attempts := c.authAttempts
	c.mu.Unlock()
	if attempts > maxAuthAttemptsPerConn {
		c.sendErrorAndClose(frame.RequestID, protocol.ErrUnauthorized, "too many authentication attempts",
			websocket.StatusPolicyViolation, "too many auth attempts")
		return
	}

	switch msg.Mode {
	case protocol.AuthModeMojang:
		if !isValidMojangUsername(msg.Username) {
			c.sendErrorAndClose(frame.RequestID, protocol.ErrBadProtocol, "invalid Minecraft username",
				websocket.StatusPolicyViolation, "invalid username")
			return
		}
		c.mu.Lock()
		challenge := c.challengeID
		challengeExp := c.challengeExp
		// Одноразовый challenge сгорает сразу при попытке проверки.
		c.challengeID = ""
		c.mu.Unlock()

		if challenge == "" || time.Now().After(challengeExp) {
			c.sendError(frame.RequestID, protocol.ErrUnauthorized, "auth challenge expired, please reconnect")
			return
		}

		mojangCtx, mojangCancel := context.WithTimeout(ctx, mojangVerifyTimeout)
		prof, err := c.hub.mojang.HasJoined(mojangCtx, msg.Username, challenge)
		mojangCancel()
		if err != nil {
			if errors.Is(err, mojang.ErrNotFound) {
				c.hub.log.Info("Mojang auth rejected", "remote", c.remoteAddr, "username", msg.Username)
				c.sendError(frame.RequestID, protocol.ErrUnauthorized, "Mojang session verification failed")
				return
			}
			c.hub.log.Warn("Mojang sessionserver request failed", "err", err)
			c.sendError(frame.RequestID, protocol.ErrInternal, "failed to contact Mojang sessionserver")
			return
		}

		if _, allowed := c.hub.whitelist.IsAllowed(prof.UUID); !allowed {
			c.hub.log.Info("access denied: player is not whitelisted", "uuid", prof.UUID, "username", prof.Name)
			c.sendErrorAndClose(frame.RequestID, protocol.ErrNotWhitelisted, "player is not whitelisted",
				websocket.StatusPolicyViolation, "not whitelisted")
			return
		}

		_ = c.hub.whitelist.RefreshName(prof.UUID, prof.Name)
		sess, err := c.hub.sessions.Issue(prof.UUID, prof.UUIDByte, prof.Name)
		if err != nil {
			c.sendError(frame.RequestID, protocol.ErrInternal, "failed to issue session")
			return
		}
		c.completeAuth(frame.RequestID, sess, "mojang")

	case protocol.AuthModeToken:
		uuidStr := bytesToUUIDString(msg.UUID)
		entry, allowed := c.hub.whitelist.IsAllowed(uuidStr)
		if !allowed {
			c.sendErrorAndClose(frame.RequestID, protocol.ErrNotWhitelisted, "player is not whitelisted",
				websocket.StatusPolicyViolation, "not whitelisted")
			return
		}
		sess, ok := c.hub.sessions.ValidateAndRefresh(uuidStr, msg.SessionToken)
		if !ok {
			c.sendError(frame.RequestID, protocol.ErrUnauthorized, "session token is invalid or expired")
			return
		}
		if sess.Name == "" && entry.Name != "" {
			sess.Name = entry.Name
		}
		c.completeAuth(frame.RequestID, sess, "token")
	}
}

func (c *Client) completeAuth(reqID uint32, sess auth.Session, method string) {
	if c.hub.admins != nil {
		_ = c.hub.admins.RefreshName(sess.UUID, sess.Name)
	}
	isAdmin := c.hub.admins != nil && c.hub.admins.IsAdmin(sess.UUID)
	c.setAuthenticated(sess)
	c.hub.log.Info("player authenticated",
		"method", method,
		"uuid", sess.UUID,
		"username", sess.Name,
		"is_admin", isAdmin,
		"remote", c.remoteAddr,
	)
	c.enqueue(protocol.EncodeAuthAck(reqID, protocol.AuthAckMsg{
		UUID:          sess.UUIDBytes,
		Username:      sess.Name,
		SessionToken:  sess.Token,
		ExpiresAt:     sess.ExpiresAt.UnixMilli(),
		MaxValidUntil: sess.MaxValidUntil.UnixMilli(),
		IsAdmin:       isAdmin,
	}))
}

func (c *Client) handlePing(frame protocol.Frame) {
	ping, err := protocol.DecodePing(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}
	c.mu.RLock()
	tok := c.sessionToken
	c.mu.RUnlock()

	exp, ok := c.hub.sessions.Touch(tok)
	if !ok {
		c.sendErrorAndClose(frame.RequestID, protocol.ErrUnauthorized, "session expired, re-authentication required",
			websocket.StatusPolicyViolation, "session expired")
		return
	}
	c.enqueue(protocol.EncodePong(frame.RequestID, protocol.PongMsg{
		ClientTimeMs:     ping.ClientTimeMs,
		ServerTimeMs:     time.Now().UnixMilli(),
		SessionExpiresAt: exp.UnixMilli(),
	}))
}

func (c *Client) handleWorldContext(ctx context.Context, frame protocol.Frame) {
	if !c.contextRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many WorldContext updates")
		return
	}
	msg, err := protocol.DecodeWorldContext(frame.Payload, c.hub.cfg.MaxFingerprintsPerMsg)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	serverName, normAddr, ok := c.hub.mirrors.Resolve(msg.RawAddress)
	if !ok {
		// При неизвестном адресе сбрасываем текущую подписку и контекст.
		c.mu.Lock()
		c.world = worldCtxState{}
		c.sub = chunkSub{}
		c.mu.Unlock()
		c.sendError(frame.RequestID, protocol.ErrUnknownServer,
			fmt.Sprintf("server %q is not registered in mirrors.json", msg.RawAddress))
		return
	}

	c.mu.RLock()
	prevBackendID := c.world.backendID
	uuidStr := c.uuidStr
	c.mu.RUnlock()
	isAdmin := c.hub.admins != nil && c.hub.admins.IsAdmin(uuidStr)

	res, err := c.hub.store.ResolveWorldContext(ctx, storage.WorldContextRequest{
		ServerName:           serverName,
		DimensionID:          msg.DimensionID,
		DimensionTypeID:      msg.DimensionTypeID,
		BiomeZoomSeed:        msg.BiomeZoomSeed,
		ExternalWorldID:      msg.ExternalWorldID,
		ViaLogin:             msg.ViaLogin,
		PreviousBackendID:    prevBackendID,
		Fingerprints:         msg.Fingerprints,
		MatchThreshold:       c.hub.cfg.FingerprintMatchThreshold,
		MismatchThreshold:    c.hub.cfg.FingerprintMismatchThreshold,
		PlayerUUID:           uuidStr,
		TrustedWriter:        isAdmin,
		MinConsensus:         c.hub.cfg.FingerprintConsensusPlayers,
		MaxBackendsPerServer: c.hub.cfg.MaxBackendsPerServer,
	})
	if err != nil {
		c.hub.log.Error("failed to resolve WorldContext", "err", err)
		c.sendError(frame.RequestID, protocol.ErrInternal, "failed to resolve world context")
		return
	}

	c.mu.Lock()
	prev := c.world
	c.world = worldCtxState{
		active:         true,
		serverID:       res.ServerID,
		serverName:     res.ServerName,
		normalizedAddr: normAddr,
		backendID:      res.BackendID,
		backendName:    res.BackendName,
		dimensionID:    res.DimensionID,
		biomeZoomSeed:  msg.BiomeZoomSeed,
	}
	// Повторный WorldContext того же мира (клиент уточнил ID мира и т.п.) подписку не сбрасывает:
	// клиент на такой ContextAck не переподписывается, и без подписки рассылки до него бы не доходили.
	if !prev.active || prev.serverID != res.ServerID || prev.backendID != res.BackendID || prev.dimensionID != res.DimensionID {
		c.sub = chunkSub{}
	}
	c.mu.Unlock()

	c.hub.log.Debug("WorldContext set",
		slog.String("player", c.authenticatedName()),
		slog.String("server", res.ServerName),
		slog.Int64("backend_id", res.BackendID),
		slog.String("dimension", res.DimensionID),
		slog.String("method", res.ResolutionMethod),
	)

	c.enqueue(protocol.EncodeContextAck(frame.RequestID, protocol.ContextAckMsg{
		ServerID:         res.ServerID,
		ServerName:       res.ServerName,
		BackendID:        res.BackendID,
		BackendName:      res.BackendName,
		DimensionID:      res.DimensionID,
		ResolutionMethod: res.ResolutionMethod,
	}))
}

func (c *Client) handleChunkFingerprints(ctx context.Context, frame protocol.Frame) {
	if !c.fingerprintRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many chunk fingerprint updates")
		return
	}
	msg, err := protocol.DecodeChunkFingerprints(frame.Payload, c.hub.cfg.MaxFingerprintsPerMsg)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	c.mu.RLock()
	w := c.world
	uuidStr := c.uuidStr
	c.mu.RUnlock()
	isAdmin := c.hub.admins != nil && c.hub.admins.IsAdmin(uuidStr)

	if !w.active || w.dimensionID != msg.DimensionID {
		return
	}

	res, newMatch, newMismatch, err := c.hub.store.RecordFingerprints(
		ctx,
		w.serverID,
		w.backendID,
		w.dimensionID,
		w.biomeZoomSeed,
		msg.Fingerprints,
		w.seenMatch,
		w.seenMismatch,
		c.hub.cfg.FingerprintMatchThreshold,
		c.hub.cfg.FingerprintMismatchThreshold,
		uuidStr,
		isAdmin,
		c.hub.cfg.FingerprintConsensusPlayers,
	)
	if err != nil {
		c.hub.log.Warn("failed to record chunk fingerprints", "err", err)
		return
	}

	c.mu.Lock()
	if !c.world.active || c.world.backendID != w.backendID || c.world.dimensionID != w.dimensionID {
		c.mu.Unlock()
		return
	}
	if res.Rebound {
		c.world.backendID = res.BackendID
		c.world.backendName = res.BackendName
		c.world.seenMatch = 0
		c.world.seenMismatch = 0
		c.sub = chunkSub{}
		srvID := c.world.serverID
		srvName := c.world.serverName
		dimID := c.world.dimensionID
		c.mu.Unlock()

		c.hub.log.Info("fingerprint conflict detected, backend rebound",
			"player", c.authenticatedName(),
			"old_backend", w.backendID,
			"new_backend", res.BackendID,
			"method", res.ResolutionMethod,
		)
		c.enqueue(protocol.EncodeContextAck(0, protocol.ContextAckMsg{
			ServerID:         srvID,
			ServerName:       srvName,
			BackendID:        res.BackendID,
			BackendName:      res.BackendName,
			DimensionID:      dimID,
			ResolutionMethod: res.ResolutionMethod,
		}))
		return
	}

	c.world.seenMatch = newMatch
	c.world.seenMismatch = newMismatch
	c.mu.Unlock()
}

func (c *Client) handleSubscribe(ctx context.Context, frame protocol.Frame) {
	if !c.subscribeRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many subscribe requests (rate limit)")
		return
	}

	msg, err := protocol.DecodeSubscribe(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}
	if msg.MinChunkX > msg.MaxChunkX || msg.MinChunkZ > msg.MaxChunkZ {
		c.sendError(frame.RequestID, protocol.ErrInvalidPayload, "invalid chunk bounds in Subscribe")
		return
	}
	maxSpan := int64(c.hub.cfg.MaxSubscribeRadiusChunks)*2 + 1
	if int64(msg.MaxChunkX)-int64(msg.MinChunkX)+1 > maxSpan || int64(msg.MaxChunkZ)-int64(msg.MinChunkZ)+1 > maxSpan {
		c.sendError(frame.RequestID, protocol.ErrLimitExceeded,
			fmt.Sprintf("subscription area exceeds maximum %dx%d chunks", maxSpan, maxSpan))
		return
	}

	c.mu.Lock()
	w := c.world
	if !w.active {
		c.mu.Unlock()
		c.sendError(frame.RequestID, protocol.ErrNoWorldContext, "cannot subscribe before setting WorldContext")
		return
	}
	if _, _, stillValid := c.hub.mirrors.Resolve(w.normalizedAddr); !stillValid {
		c.world = worldCtxState{}
		c.sub = chunkSub{}
		c.mu.Unlock()
		c.sendError(frame.RequestID, protocol.ErrUnknownServer, "server mirror is no longer registered")
		return
	}
	c.sub = chunkSub{
		active: true,
		minX:   msg.MinChunkX,
		maxX:   msg.MaxChunkX,
		minZ:   msg.MinChunkZ,
		maxZ:   msg.MaxChunkZ,
	}
	c.mu.Unlock()

	layers, err := c.hub.store.QueryLayersInChunks(
		ctx, w.serverID, w.backendID, w.dimensionID,
		msg.MinChunkX, msg.MaxChunkX, msg.MinChunkZ, msg.MaxChunkZ,
	)
	if err != nil {
		c.hub.log.Error("Snapshot query failed", "err", err)
		c.sendError(frame.RequestID, protocol.ErrInternal, "failed to load graffiti snapshot")
		return
	}

	c.sendSnapshotBatches(ctx, frame.RequestID, layers)
}

func (c *Client) sendSnapshotBatches(ctx context.Context, reqID uint32, layers []storage.StoredLayer) {
	maxCount, maxBytes := snapshotBatchLimits(c.hub.cfg)
	maxAreaBytes := c.hub.cfg.MaxSnapshotBytesPerSubscribe

	wireLayers := make([]protocol.WireLayer, 0, len(layers))
	var cumulativeBytes int64
	truncated := false
	for _, sl := range layers {
		wl, err := toWireLayer(sl)
		if err != nil {
			continue
		}
		sz := int64(wireLayerSize(wl))
		if maxAreaBytes > 0 && cumulativeBytes+sz > maxAreaBytes {
			truncated = true
			break
		}
		cumulativeBytes += sz
		wireLayers = append(wireLayers, wl)
	}

	batches := packWireLayerBatches(wireLayers, maxCount, maxBytes)
	totalBatches := uint16(len(batches))
	for i, batch := range batches {
		frame := protocol.EncodeSnapshot(reqID, protocol.SnapshotMsg{
			BatchIndex: uint16(i),
			BatchTotal: totalBatches,
			Layers:     batch,
		})
		if !c.enqueueWithBackpressure(ctx, frame, 15*time.Second) {
			return
		}
	}
	if truncated {
		c.hub.log.Warn("snapshot truncated by max_snapshot_bytes_per_subscribe",
			"player", c.authenticatedName(),
			"sent_layers", len(wireLayers),
			"total_layers", len(layers),
			"limit_bytes", maxAreaBytes,
		)
		c.sendError(reqID, protocol.ErrLimitExceeded,
			fmt.Sprintf("snapshot exceeded area limit (%d bytes); showing partial area", maxAreaBytes))
	}
}

func buildSnapshotBatches(layers []storage.StoredLayer, maxCount, maxBytes int) [][]protocol.WireLayer {
	wireLayers := make([]protocol.WireLayer, 0, len(layers))
	for _, sl := range layers {
		wl, err := toWireLayer(sl)
		if err != nil {
			continue
		}
		wireLayers = append(wireLayers, wl)
	}
	return packWireLayerBatches(wireLayers, maxCount, maxBytes)
}

func (c *Client) handleCreate(ctx context.Context, frame protocol.Frame) {
	if !c.createRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many drawing submissions (rate limit)")
		return
	}

	msg, err := protocol.DecodeCreate(frame.Payload, c.hub.cfg.MaxLayersPerDrawing)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	c.mu.RLock()
	w := c.world
	uuidStr := c.uuidStr
	username := c.username
	c.mu.RUnlock()

	if !w.active {
		c.sendError(frame.RequestID, protocol.ErrNoWorldContext, "WorldContext is not set")
		return
	}
	if _, _, stillValid := c.hub.mirrors.Resolve(w.normalizedAddr); !stillValid {
		c.resetWorldContext(frame.RequestID, "server mirror is no longer registered")
		return
	}

	_, maxBatchBytes := snapshotBatchLimits(c.hub.cfg)
	res, err := c.hub.store.CreateDrawing(ctx, storage.CreateDrawingParams{
		AuthorUUID:           uuidStr,
		AuthorName:           username,
		ServerID:             w.serverID,
		BackendID:            w.backendID,
		DimensionID:          w.dimensionID,
		Layers:               msg.Layers,
		MaxLayersPerDrawing:  c.hub.cfg.MaxLayersPerDrawing,
		MaxTexelsPerDrawing:  c.hub.cfg.MaxTexelsPerDrawing,
		MaxDrawingsPerPlayer: c.hub.cfg.MaxDrawingsPerPlayer,
		MaxTexelsPerPlayer:   c.hub.cfg.MaxTexelsPerPlayer,
		MaxBytesPerPlayer:    c.hub.cfg.MaxBytesPerPlayer,
		MaxLayersPerFace:     c.hub.cfg.MaxLayersPerFace,
		MaxLayersPerBlock:    c.hub.cfg.MaxLayersPerBlock,
		MaxLayerTexelsBytes:  max(256, maxBatchBytes-256),
		MinResolution:        c.hub.cfg.MinTexelResolution,
		MaxResolution:        c.hub.cfg.MaxTexelResolution,
	})
	if err != nil {
		switch {
		case errors.Is(err, storage.ErrLimitDrawings),
			errors.Is(err, storage.ErrLimitTexels),
			errors.Is(err, storage.ErrLimitBytes),
			errors.Is(err, storage.ErrLimitLayersPerFace),
			errors.Is(err, storage.ErrLimitLayersPerBlock):
			c.sendError(frame.RequestID, protocol.ErrLimitExceeded, err.Error())
		case errors.Is(err, storage.ErrInvalidLayerData):
			c.sendError(frame.RequestID, protocol.ErrInvalidPayload, err.Error())
		default:
			c.hub.log.Error("failed to save drawing", "err", err)
			c.sendError(frame.RequestID, protocol.ErrInternal, "failed to save drawing")
		}
		return
	}

	c.enqueue(protocol.EncodeCreateAck(frame.RequestID, protocol.CreateAckMsg{
		DrawingID: res.DrawingID,
		Seq:       res.Seq,
		CreatedAt: res.CreatedAt,
	}))

	c.hub.log.Info("graffiti created",
		"drawing_id", res.DrawingID,
		"seq", res.Seq,
		"author", username,
		"server", w.serverName,
		"backend_id", w.backendID,
		"dimension", w.dimensionID,
		"layers", len(res.StoredLayers),
		"opaque_texels", res.OpaqueTexels,
	)

	c.hub.BroadcastDrawing(w.serverID, w.backendID, w.dimensionID, res.StoredLayers)
}

// handleEdit заменяет слои своего рисунка. Только автор: права администратора на чужие рисунки —
// лишь удаление, не правка. Отказы — понятные коды ошибок, чтобы клиент мог предложить удаление и т.п.
func (c *Client) handleEdit(ctx context.Context, frame protocol.Frame) {
	if !c.createRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many drawing submissions (rate limit)")
		return
	}

	msg, err := protocol.DecodeEdit(frame.Payload, c.hub.cfg.MaxLayersPerDrawing)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}

	c.mu.RLock()
	w := c.world
	uuidStr := c.uuidStr
	username := c.username
	c.mu.RUnlock()

	if !w.active {
		c.sendError(frame.RequestID, protocol.ErrNoWorldContext, "WorldContext is not set")
		return
	}
	if _, _, stillValid := c.hub.mirrors.Resolve(w.normalizedAddr); !stillValid {
		c.resetWorldContext(frame.RequestID, "server mirror is no longer registered")
		return
	}

	_, maxEditBatchBytes := snapshotBatchLimits(c.hub.cfg)
	res, err := c.hub.store.EditDrawing(ctx, storage.EditDrawingParams{
		DrawingID:           msg.DrawingID,
		EditorUUID:          uuidStr,
		ServerID:            w.serverID,
		BackendID:           w.backendID,
		DimensionID:         w.dimensionID,
		Layers:              msg.Layers,
		MaxLayersPerDrawing: c.hub.cfg.MaxLayersPerDrawing,
		MaxTexelsPerDrawing: c.hub.cfg.MaxTexelsPerDrawing,
		MaxTexelsPerPlayer:  c.hub.cfg.MaxTexelsPerPlayer,
		MaxBytesPerPlayer:   c.hub.cfg.MaxBytesPerPlayer,
		MaxLayersPerFace:    c.hub.cfg.MaxLayersPerFace,
		MaxLayersPerBlock:   c.hub.cfg.MaxLayersPerBlock,
		MaxLayerTexelsBytes: max(256, maxEditBatchBytes-256),
		MinResolution:       c.hub.cfg.MinTexelResolution,
		MaxResolution:       c.hub.cfg.MaxTexelResolution,
	})
	if err != nil {
		switch {
		case errors.Is(err, storage.ErrDrawingNotFound):
			c.sendError(frame.RequestID, protocol.ErrNotFound, err.Error())
		case errors.Is(err, storage.ErrNotDrawingAuthor):
			c.sendError(frame.RequestID, protocol.ErrForbidden, err.Error())
		case errors.Is(err, storage.ErrLimitTexels),
			errors.Is(err, storage.ErrLimitBytes),
			errors.Is(err, storage.ErrLimitLayersPerFace),
			errors.Is(err, storage.ErrLimitLayersPerBlock):
			c.sendError(frame.RequestID, protocol.ErrLimitExceeded, err.Error())
		case errors.Is(err, storage.ErrInvalidLayerData):
			c.sendError(frame.RequestID, protocol.ErrInvalidPayload, err.Error())
		default:
			c.hub.log.Error("failed to edit drawing", "err", err)
			c.sendError(frame.RequestID, protocol.ErrInternal, "failed to edit drawing")
		}
		return
	}

	c.enqueue(protocol.EncodeEditAck(frame.RequestID, protocol.EditAckMsg{DrawingID: msg.DrawingID, Seq: res.Seq}))

	c.hub.log.Info("graffiti edited",
		"drawing_id", msg.DrawingID,
		"seq", res.Seq,
		"author", username,
		"server", w.serverName,
		"backend_id", w.backendID,
		"dimension", w.dimensionID,
		"layers", len(res.StoredLayers),
		"opaque_texels", res.OpaqueTexels,
	)

	c.hub.BroadcastEdit(w.serverID, w.backendID, w.dimensionID, msg.DrawingID, res.StoredLayers)
}

// handleRestore: журнал удалений текущего мира и восстановление. Админ видит и возвращает любые
// рисунки этого мира; игрок — только свои, удалённые им самим.
func (c *Client) handleRestore(ctx context.Context, frame protocol.Frame) {
	if !c.deleteRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many restore requests (rate limit)")
		return
	}
	msg, err := protocol.DecodeRestore(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}
	c.mu.RLock()
	w := c.world
	uuidStr := c.uuidStr
	c.mu.RUnlock()
	if !w.active {
		c.sendError(frame.RequestID, protocol.ErrNoWorldContext, "WorldContext is not set")
		return
	}
	admin := c.hub.admins != nil && c.hub.admins.IsAdmin(uuidStr)
	filter := storage.DeletedFilter{ServerID: w.serverID, BackendID: w.backendID, DimensionID: w.dimensionID}
	if !admin {
		filter.SelfDeletedBy = uuidStr
	}

	drawingID := msg.DrawingID
	switch msg.Action {
	case protocol.RestoreActionList:
		list, names, err := c.hub.ListDeleted(ctx, filter)
		if err != nil {
			c.hub.log.Error("failed to list deleted drawings", "err", err)
			c.sendError(frame.RequestID, protocol.ErrInternal, "failed to list deleted drawings")
			return
		}
		entries := make([]protocol.DeletedEntry, len(list))
		for i, d := range list {
			entries[i] = protocol.DeletedEntry{
				DrawingID: d.ID, Seq: d.Seq, AuthorName: d.AuthorName, DeletedByName: names[i], DeletedAt: d.DeletedAt,
				Layers:  uint16(min(d.Layers, 65535)),
				CenterX: (d.MinX + d.MaxX) / 2, CenterY: (d.MinY + d.MaxY) / 2, CenterZ: (d.MinZ + d.MaxZ) / 2,
				SizeX: d.MaxX - d.MinX + 1, SizeY: d.MaxY - d.MinY + 1, SizeZ: d.MaxZ - d.MinZ + 1,
			}
		}
		c.enqueue(protocol.EncodeRestoreAck(frame.RequestID, protocol.RestoreAckMsg{Action: msg.Action, Entries: entries}))
		return
	case protocol.RestoreActionLast:
		list, _, err := c.hub.ListDeleted(ctx, filter)
		if err != nil || len(list) == 0 {
			c.sendError(frame.RequestID, protocol.ErrNotFound, "no deleted drawings to restore in this world")
			return
		}
		drawingID = list[0].ID
	}

	res, err := c.hub.RestoreDrawing(ctx, storage.RestoreDrawingParams{
		DrawingID: drawingID, RequesterUUID: uuidStr, Admin: admin,
		ServerID: w.serverID, BackendID: w.backendID, DimensionID: w.dimensionID,
	})
	if err != nil {
		switch {
		case errors.Is(err, storage.ErrDrawingNotFound), errors.Is(err, storage.ErrNotDeleted):
			c.sendError(frame.RequestID, protocol.ErrNotFound, err.Error())
		case errors.Is(err, storage.ErrRestoreForbidden):
			c.sendError(frame.RequestID, protocol.ErrForbidden, err.Error())
		case errors.Is(err, storage.ErrLimitDrawings), errors.Is(err, storage.ErrLimitTexels),
			errors.Is(err, storage.ErrLimitBytes),
			errors.Is(err, storage.ErrLimitLayersPerFace), errors.Is(err, storage.ErrLimitLayersPerBlock):
			c.sendError(frame.RequestID, protocol.ErrLimitExceeded, err.Error())
		default:
			c.hub.log.Error("failed to restore drawing", "err", err)
			c.sendError(frame.RequestID, protocol.ErrInternal, "failed to restore drawing")
		}
		return
	}
	c.enqueue(protocol.EncodeRestoreAck(frame.RequestID, protocol.RestoreAckMsg{
		Action: msg.Action, DrawingID: res.DrawingID, Seq: res.Seq, Layers: uint16(min(len(res.StoredLayers), 65535)),
	}))
}

func (c *Client) handleDelete(ctx context.Context, frame protocol.Frame) {
	if !c.deleteRL.Allow() {
		c.sendError(frame.RequestID, protocol.ErrRateLimited, "too many delete requests (rate limit)")
		return
	}

	msg, err := protocol.DecodeDelete(frame.Payload)
	if err != nil {
		c.sendError(frame.RequestID, protocol.ErrBadProtocol, err.Error())
		return
	}
	if msg.DrawingID <= 0 {
		c.sendError(frame.RequestID, protocol.ErrInvalidPayload, "invalid drawing_id")
		return
	}

	c.mu.RLock()
	w := c.world
	uuidStr := c.uuidStr
	username := c.username
	c.mu.RUnlock()

	isAdmin := c.hub.admins != nil && c.hub.admins.IsAdmin(uuidStr)
	if !w.active {
		c.sendError(frame.RequestID, protocol.ErrNoWorldContext, "WorldContext is not set")
		return
	}
	if _, _, stillValid := c.hub.mirrors.Resolve(w.normalizedAddr); !stillValid {
		c.resetWorldContext(frame.RequestID, "server mirror is no longer registered")
		return
	}

	maxDeletedBytes := c.hub.cfg.MaxDeletedBytesPerPlayer
	if halfQuota := c.hub.cfg.MaxBytesPerPlayer / 2; halfQuota > 0 && (maxDeletedBytes <= 0 || maxDeletedBytes > halfQuota) {
		maxDeletedBytes = halfQuota
	}
	retentionMs := int64(c.hub.cfg.DeletedRetentionDays) * 24 * 3600 * 1000
	res, err := c.hub.store.DeleteDrawingWithRetention(
		ctx, msg.DrawingID, uuidStr, isAdmin, w.serverID, w.backendID, w.dimensionID,
		c.hub.cfg.MaxDeletedDrawingsPerPlayer, maxDeletedBytes, retentionMs,
	)
	if err != nil {
		if errors.Is(err, storage.ErrDeleteForbidden) {
			c.sendError(frame.RequestID, protocol.ErrForbidden, err.Error())
			return
		}
		if errors.Is(err, storage.ErrDrawingNotFound) {
			c.sendError(frame.RequestID, protocol.ErrNotFound, "drawing not found or already deleted")
			return
		}
		c.hub.log.Error("failed to delete drawing", "drawing_id", msg.DrawingID, "err", err)
		c.sendError(frame.RequestID, protocol.ErrInternal, "failed to delete drawing")
		return
	}

	c.enqueue(protocol.EncodeDeleteAck(frame.RequestID, protocol.DeleteAckMsg{
		DrawingID: res.DrawingID,
	}))

	c.hub.log.Info("graffiti deleted",
		"drawing_id", res.DrawingID,
		"seq", res.Seq,
		"author", res.AuthorName,
		"deleted_by", username,
		"by_admin", isAdmin,
		"server", w.serverName,
		"backend_id", w.backendID,
		"dimension", w.dimensionID,
	)

	c.hub.BroadcastDelete(w.serverID, w.backendID, w.dimensionID, res.DrawingID)
}

func (c *Client) ensureStillWhitelistedAndTouch(reqID uint32) bool {
	c.mu.RLock()
	uuidStr := c.uuidStr
	tok := c.sessionToken
	c.mu.RUnlock()

	if _, ok := c.hub.whitelist.IsAllowed(uuidStr); !ok {
		c.sendErrorAndClose(reqID, protocol.ErrNotWhitelisted, "access revoked: removed from whitelist",
			websocket.StatusPolicyViolation, "removed from whitelist")
		return false
	}
	if _, ok := c.hub.sessions.Touch(tok); !ok {
		c.sendErrorAndClose(reqID, protocol.ErrUnauthorized, "session expired, Mojang re-authentication required",
			websocket.StatusPolicyViolation, "session expired")
		return false
	}
	return true
}

func (c *Client) isHelloDone() bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.helloDone
}

func (c *Client) isAuthenticated() bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.authed
}

func (c *Client) authenticatedUUID() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	if !c.authed {
		return ""
	}
	return c.uuidStr
}

func (c *Client) authenticatedName() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.username
}

func (c *Client) claimPreAuthRelease() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.preAuthReleased {
		return false
	}
	c.preAuthReleased = true
	return true
}

func (c *Client) setAuthenticated(sess auth.Session) {
	c.mu.Lock()
	c.authed = true
	releasePreAuth := !c.preAuthReleased
	c.preAuthReleased = true
	c.uuidStr = sess.UUID
	c.uuidBytes = sess.UUIDBytes
	c.username = sess.Name
	c.sessionToken = sess.Token
	c.mu.Unlock()
	if releasePreAuth && c.hub != nil {
		c.hub.releasePreAuthSlot()
	}
}

func (c *Client) usesAnyMirror(addrs map[string]struct{}) bool {
	c.mu.RLock()
	defer c.mu.RUnlock()
	if !c.world.active {
		return false
	}
	_, ok := addrs[c.world.normalizedAddr]
	return ok
}

func (c *Client) resetWorldContext(reqID uint32, reason string) {
	c.mu.Lock()
	c.world = worldCtxState{}
	c.sub = chunkSub{}
	c.mu.Unlock()
	c.sendError(reqID, protocol.ErrUnknownServer, reason)
}

func isValidMojangUsername(name string) bool {
	if len(name) < 1 || len(name) > 32 {
		return false
	}
	for i := 0; i < len(name); i++ {
		ch := name[i]
		if ch <= 0x20 || ch >= 0x7f {
			return false
		}
	}
	return true
}

func (c *Client) rebindMergedBackend(sourceID, targetID int64, targetName string) bool {
	c.mu.Lock()
	if !c.world.active || c.world.backendID != sourceID {
		c.mu.Unlock()
		return false
	}
	c.world.backendID = targetID
	c.world.backendName = targetName
	c.sub = chunkSub{}
	ack := protocol.ContextAckMsg{
		ServerID:         c.world.serverID,
		ServerName:       c.world.serverName,
		BackendID:        targetID,
		BackendName:      targetName,
		DimensionID:      c.world.dimensionID,
		ResolutionMethod: "manual_merge",
	}
	c.mu.Unlock()
	c.enqueue(protocol.EncodeContextAck(0, ack))
	return true
}

func (c *Client) matchesWorld(serverID, backendID int64, dimensionID string) bool {
	c.mu.RLock()
	w := c.world
	c.mu.RUnlock()
	return w.active && w.serverID == serverID && w.backendID == backendID && w.dimensionID == dimensionID
}

func (c *Client) filterSubscribedLayers(
	serverID, backendID int64,
	dimensionID string,
	stored []storage.StoredLayer,
	wire []protocol.WireLayer,
) []protocol.WireLayer {
	c.mu.RLock()
	w := c.world
	sub := c.sub
	c.mu.RUnlock()

	if !w.active || !sub.active {
		return nil
	}
	if w.serverID != serverID || w.backendID != backendID || w.dimensionID != dimensionID {
		return nil
	}

	var matched []protocol.WireLayer
	for i, sl := range stored {
		if sub.contains(sl.ChunkX, sl.ChunkZ) {
			matched = append(matched, wire[i])
		}
	}
	return matched
}

func (c *Client) enqueueRaw(frame []byte) {
	select {
	case c.sendCh <- outboundItem{frame: frame, rawPlain: true}:
	default:
		c.closeWith(websocket.StatusPolicyViolation, "slow consumer")
	}
}

func (c *Client) enqueue(frame []byte) {
	select {
	case c.sendCh <- outboundItem{frame: frame}:
	default:
		c.closeWith(websocket.StatusPolicyViolation, "slow consumer")
	}
}

// enqueueWithBackpressure ждёт освобождения очереди отправки при потоковой передаче больших снапшотов,
// отключая клиента только если за timeout не освободилось место.
func (c *Client) enqueueWithBackpressure(ctx context.Context, frame []byte, timeout time.Duration) bool {
	select {
	case c.sendCh <- outboundItem{frame: frame}:
		return true
	case <-ctx.Done():
		return false
	default:
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case c.sendCh <- outboundItem{frame: frame}:
		return true
	case <-ctx.Done():
		return false
	case <-timer.C:
		c.closeWith(websocket.StatusPolicyViolation, "slow consumer")
		return false
	}
}

func (c *Client) sendError(reqID uint32, code uint16, msg string) {
	c.enqueue(protocol.EncodeError(reqID, code, msg))
}

func (c *Client) sendErrorAndClose(reqID uint32, errCode uint16, msg string, wsCode websocket.StatusCode, wsReason string) {
	select {
	case c.sendCh <- outboundItem{
		frame:       protocol.EncodeError(reqID, errCode, msg),
		closeAfter:  true,
		closeCode:   wsCode,
		closeReason: wsReason,
	}:
	default:
		c.closeWith(wsCode, wsReason)
	}
}

func (c *Client) sendErrorAndCloseRaw(reqID uint32, errCode uint16, msg string, wsCode websocket.StatusCode, wsReason string) {
	select {
	case c.sendCh <- outboundItem{
		frame:       protocol.EncodeError(reqID, errCode, msg),
		rawPlain:    true,
		closeAfter:  true,
		closeCode:   wsCode,
		closeReason: wsReason,
	}:
	default:
		c.closeWith(wsCode, wsReason)
	}
}

func (c *Client) closeWith(code websocket.StatusCode, reason string) {
	c.closeOnce.Do(func() {
		if c.cancel != nil {
			c.cancel()
		}
		_ = c.conn.Close(code, reason)
	})
}

func toWireLayer(sl storage.StoredLayer) (protocol.WireLayer, error) {
	_, uuidBytes, err := mojang.FormatUUID(sl.AuthorUUID)
	if err != nil {
		return protocol.WireLayer{}, err
	}
	return protocol.WireLayer{
		DrawingID:   sl.DrawingID,
		Seq:         sl.Seq,
		AuthorUUID:  uuidBytes,
		AuthorName:  sl.AuthorName,
		CreatedAt:   sl.CreatedAt,
		BlockX:      sl.BlockX,
		BlockY:      sl.BlockY,
		BlockZ:      sl.BlockZ,
		SurfaceID:   sl.SurfaceID,
		Face:        sl.Face,
		QuadVerts:   sl.QuadVerts,
		TexelFormat: sl.TexelFormat,
		Width:       sl.Width,
		Height:      sl.Height,
		BlockHash:   sl.BlockHash,
		Texels:      sl.Texels,
	}, nil
}

func bytesToUUIDString(b [16]byte) string {
	return fmt.Sprintf("%08x-%04x-%04x-%04x-%012x",
		b[0:4], b[4:6], b[6:8], b[8:10], b[10:16],
	)
}
