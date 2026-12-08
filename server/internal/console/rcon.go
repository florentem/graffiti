package console

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/binary"
	"fmt"
	"io"
	"log/slog"
	"net"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"graffiti-server/internal/e2e"
)

const (
	rconPacketAuth         int32 = 3
	rconPacketExec         int32 = 2
	rconPacketAuthResponse int32 = 2
	rconPacketRespValue    int32 = 0

	rconMinPacketLen   = 10
	rconMaxPacketLen   = 4096
	rconMaxBodyChunk   = 3800
	rconMaxConns       = 8
	rconMaxConnsPerIP  = 2
	rconPreAuthTimeout = 10 * time.Second
	rconReadTimeout    = 2 * time.Minute
	rconWriteTimeout   = 10 * time.Second
	rconMinPasswordLen = 8
	rconSoftFailures   = 3
	rconFailDelay      = 250 * time.Millisecond
	rconBaseCooldown   = 2 * time.Second
	rconMaxCooldown    = 32 * time.Second
	rconFailTTL        = 15 * time.Minute
	rconMaxFailIPs     = 1024
)

type rconAuthAttempt struct {
	failures     int
	blockedUntil time.Time
	lastFailedAt time.Time
}

// RconServer предоставляет стандартный Minecraft/Source RCON-интерфейс поверх Executor.
type RconServer struct {
	ln       net.Listener
	exec     *Executor
	passHash [32]byte
	log      *slog.Logger

	mu      sync.Mutex
	conns   map[net.Conn]struct{}
	ipConns map[string]int
	closed  bool
	wg      sync.WaitGroup

	authMu    sync.Mutex
	authFails map[string]rconAuthAttempt
}

// StartRconServer запускает TCP-сервер RCON на указанном адресе.
func StartRconServer(ctx context.Context, listenAddr, password string, allowRemote bool, exec *Executor, log *slog.Logger) (*RconServer, error) {
	if len(strings.TrimSpace(password)) < rconMinPasswordLen {
		return nil, fmt.Errorf("rcon password must be at least %d characters", rconMinPasswordLen)
	}
	if !allowRemote && !e2e.IsLoopbackHost(listenAddr) {
		return nil, fmt.Errorf("rcon listen address %q is non-loopback; enable rcon_allow_remote to expose RCON remotely", listenAddr)
	}
	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return nil, fmt.Errorf("rcon listen %s: %w", listenAddr, err)
	}
	if allowRemote {
		log.Warn("RCON remote access enabled without TLS transport encryption — bind behind SSH tunnel, WireGuard, or firewall", "addr", ln.Addr().String())
	}
	rs := &RconServer{
		ln:        ln,
		exec:      exec,
		passHash:  sha256.Sum256([]byte(password)),
		log:       log,
		conns:     make(map[net.Conn]struct{}),
		ipConns:   make(map[string]int),
		authFails: make(map[string]rconAuthAttempt),
	}
	log.Info("RCON server started", "addr", ln.Addr().String())
	rs.wg.Add(1)
	go rs.acceptLoop(ctx)
	return rs, nil
}

// Addr возвращает реальный адрес прослушивания (удобно в тестах при порте :0).
func (rs *RconServer) Addr() string {
	if rs == nil || rs.ln == nil {
		return ""
	}
	return rs.ln.Addr().String()
}

// Close останавливает RCON-сервер и закрывает активные подключения.
func (rs *RconServer) Close() {
	if rs == nil {
		return
	}
	rs.mu.Lock()
	if rs.closed {
		rs.mu.Unlock()
		return
	}
	rs.closed = true
	conns := make([]net.Conn, 0, len(rs.conns))
	for c := range rs.conns {
		conns = append(conns, c)
	}
	rs.mu.Unlock()

	_ = rs.ln.Close()
	for _, c := range conns {
		_ = c.Close()
	}
	rs.wg.Wait()
}

func (rs *RconServer) acceptLoop(ctx context.Context) {
	defer rs.wg.Done()
	for {
		conn, err := rs.ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			rs.mu.Lock()
			closed := rs.closed
			rs.mu.Unlock()
			if closed {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}

		ipKey := rconIPKey(conn.RemoteAddr())
		if rem := rs.authBlockedFor(ipKey, time.Now()); rem > 0 {
			rs.log.Warn("RCON connection blocked by auth cooldown", "remote", conn.RemoteAddr().String(), "retry_in", rem.Round(time.Millisecond))
			_ = conn.Close()
			continue
		}

		rs.mu.Lock()
		if rs.closed || len(rs.conns) >= rconMaxConns || rs.ipConns[ipKey] >= rconMaxConnsPerIP {
			rs.mu.Unlock()
			_ = conn.Close()
			continue
		}
		rs.conns[conn] = struct{}{}
		rs.ipConns[ipKey]++
		rs.mu.Unlock()

		rs.wg.Add(1)
		go func(c net.Conn, ip string) {
			defer rs.wg.Done()
			defer func() {
				rs.mu.Lock()
				delete(rs.conns, c)
				if n := rs.ipConns[ip] - 1; n > 0 {
					rs.ipConns[ip] = n
				} else {
					delete(rs.ipConns, ip)
				}
				rs.mu.Unlock()
				_ = c.Close()
			}()
			rs.handleConn(ctx, c)
		}(conn, ipKey)
	}
}

func (rs *RconServer) handleConn(ctx context.Context, conn net.Conn) {
	authed := false
	failedAuth := 0
	ipKey := rconIPKey(conn.RemoteAddr())

	for {
		if ctx.Err() != nil {
			return
		}
		deadline := rconPreAuthTimeout
		if authed {
			deadline = rconReadTimeout
		}
		_ = conn.SetReadDeadline(time.Now().Add(deadline))
		reqID, pType, body, err := readRconPacket(conn)
		if err != nil {
			return
		}

		switch pType {
		case rconPacketAuth:
			if rem := rs.authBlockedFor(ipKey, time.Now()); rem > 0 {
				_ = writeRconPacket(conn, -1, rconPacketAuthResponse, "")
				rs.log.Warn("RCON auth rejected during cooldown", "remote", conn.RemoteAddr().String(), "retry_in", rem.Round(time.Millisecond))
				return
			}
			candHash := sha256.Sum256([]byte(body))
			if subtle.ConstantTimeCompare(candHash[:], rs.passHash[:]) == 1 {
				authed = true
				failedAuth = 0
				rs.clearAuthFailures(ipKey)
				if writeRconPacket(conn, reqID, rconPacketAuthResponse, "") != nil {
					return
				}
			} else {
				failedAuth++
				if !sleepRconCtx(ctx, rconFailDelay) {
					return
				}
				_, blockedFor := rs.recordAuthFailure(ipKey, time.Now())
				_ = writeRconPacket(conn, -1, rconPacketAuthResponse, "")
				if failedAuth >= 3 || blockedFor > 0 {
					rs.log.Warn("RCON client disconnected after failed auth", "remote", conn.RemoteAddr().String(), "cooldown", blockedFor.Round(time.Millisecond))
					return
				}
			}
		case rconPacketExec:
			if !authed {
				_ = writeRconPacket(conn, -1, rconPacketRespValue, "not authenticated")
				return
			}
			args, err := SplitArgs(body)
			var out string
			if err != nil {
				out = "Error: " + err.Error()
			} else if len(args) > 0 {
				cmdCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
				res, execErr := rs.exec.Execute(cmdCtx, args)
				cancel()
				if execErr != nil {
					out = "Error: " + execErr.Error()
				} else {
					out = res
				}
			}
			if err := writeRconChunked(conn, reqID, out); err != nil {
				return
			}
		default:
			if err := writeRconPacket(conn, reqID, rconPacketRespValue, fmt.Sprintf("unknown packet type %d", pType)); err != nil {
				return
			}
		}
	}
}

func rconIPKey(addr net.Addr) string {
	if addr == nil {
		return "unknown"
	}
	if parsed, ok := e2e.ParseAddrHost(addr.String()); ok {
		return e2e.NormalizeIPLimitKey(parsed.String())
	}
	return e2e.NormalizeIPLimitKey(addr.String())
}

func (rs *RconServer) authBlockedFor(ipKey string, now time.Time) time.Duration {
	rs.authMu.Lock()
	defer rs.authMu.Unlock()
	entry, ok := rs.authFails[ipKey]
	if !ok {
		return 0
	}
	if !entry.blockedUntil.IsZero() && now.Before(entry.blockedUntil) {
		return entry.blockedUntil.Sub(now)
	}
	if now.Sub(entry.lastFailedAt) >= rconFailTTL {
		delete(rs.authFails, ipKey)
	}
	return 0
}

func (rs *RconServer) recordAuthFailure(ipKey string, now time.Time) (int, time.Duration) {
	rs.authMu.Lock()
	defer rs.authMu.Unlock()

	if len(rs.authFails) >= rconMaxFailIPs {
		for k, v := range rs.authFails {
			if (v.blockedUntil.IsZero() || !now.Before(v.blockedUntil)) && now.Sub(v.lastFailedAt) >= rconFailTTL {
				delete(rs.authFails, k)
			}
		}
		if len(rs.authFails) >= rconMaxFailIPs {
			var oldestKey string
			var oldestAt time.Time
			for k, v := range rs.authFails {
				if oldestKey == "" || v.lastFailedAt.Before(oldestAt) {
					oldestKey = k
					oldestAt = v.lastFailedAt
				}
			}
			if oldestKey != "" {
				delete(rs.authFails, oldestKey)
			}
		}
	}

	entry := rs.authFails[ipKey]
	if !entry.lastFailedAt.IsZero() && now.Sub(entry.lastFailedAt) >= rconFailTTL && (entry.blockedUntil.IsZero() || !now.Before(entry.blockedUntil)) {
		entry = rconAuthAttempt{}
	}
	entry.failures++
	entry.lastFailedAt = now

	var cooldown time.Duration
	if entry.failures >= rconSoftFailures {
		shift := min(entry.failures-rconSoftFailures, 4)
		cooldown = min(rconBaseCooldown<<shift, rconMaxCooldown)
		entry.blockedUntil = now.Add(cooldown)
	}
	rs.authFails[ipKey] = entry
	return entry.failures, cooldown
}

func (rs *RconServer) clearAuthFailures(ipKey string) {
	rs.authMu.Lock()
	delete(rs.authFails, ipKey)
	rs.authMu.Unlock()
}

func sleepRconCtx(ctx context.Context, d time.Duration) bool {
	if d <= 0 {
		return true
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func readRconPacket(r io.Reader) (reqID int32, pType int32, body string, err error) {
	var lenBuf [4]byte
	if _, err := io.ReadFull(r, lenBuf[:]); err != nil {
		return 0, 0, "", err
	}
	pktLen := int(int32(binary.LittleEndian.Uint32(lenBuf[:])))
	if pktLen < rconMinPacketLen || pktLen > rconMaxPacketLen {
		return 0, 0, "", fmt.Errorf("invalid RCON packet length: %d", pktLen)
	}
	buf := make([]byte, pktLen)
	if _, err := io.ReadFull(r, buf); err != nil {
		return 0, 0, "", err
	}
	reqID = int32(binary.LittleEndian.Uint32(buf[0:4]))
	pType = int32(binary.LittleEndian.Uint32(buf[4:8]))
	rawBody := buf[8 : pktLen-2]
	if idx := strings.IndexByte(string(rawBody), 0); idx >= 0 {
		rawBody = rawBody[:idx]
	}
	return reqID, pType, string(rawBody), nil
}

func writeRconChunked(w net.Conn, reqID int32, text string) error {
	if len(text) <= rconMaxBodyChunk {
		return writeRconPacket(w, reqID, rconPacketRespValue, text)
	}
	for len(text) > 0 {
		n := len(text)
		if n > rconMaxBodyChunk {
			n = rconMaxBodyChunk
			for n > 0 && !utf8.RuneStart(text[n]) {
				n--
			}
			if n == 0 {
				_, size := utf8.DecodeRuneInString(text)
				n = max(1, size)
			}
		}
		if err := writeRconPacket(w, reqID, rconPacketRespValue, text[:n]); err != nil {
			return err
		}
		text = text[n:]
	}
	return nil
}

func writeRconPacket(w net.Conn, reqID, pType int32, body string) error {
	_ = w.SetWriteDeadline(time.Now().Add(rconWriteTimeout))
	bodyBytes := []byte(body)
	pktLen := 4 + 4 + len(bodyBytes) + 2
	out := make([]byte, 4+pktLen)
	binary.LittleEndian.PutUint32(out[0:4], uint32(pktLen))
	binary.LittleEndian.PutUint32(out[4:8], uint32(reqID))
	binary.LittleEndian.PutUint32(out[8:12], uint32(pType))
	copy(out[12:], bodyBytes)
	// Последние 2 байта остаются нулевыми (\x00\x00).
	_, err := w.Write(out)
	return err
}
