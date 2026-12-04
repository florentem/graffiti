package console

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"strings"
	"sync"
	"time"
)

const (
	rconPacketAuth         int32 = 3
	rconPacketExec         int32 = 2
	rconPacketAuthResponse int32 = 2
	rconPacketRespValue    int32 = 0

	rconMinPacketLen = 10
	rconMaxPacketLen = 4096
	rconMaxBodyChunk = 3800
	rconMaxConns     = 8
	rconReadTimeout  = 2 * time.Minute
	rconWriteTimeout = 10 * time.Second
)

// RconServer предоставляет стандартный Minecraft/Source RCON-интерфейс поверх Executor.
type RconServer struct {
	ln       net.Listener
	exec     *Executor
	passHash [32]byte
	log      *slog.Logger

	mu      sync.Mutex
	conns   map[net.Conn]struct{}
	closed  bool
	wg      sync.WaitGroup
}

// StartRconServer запускает TCP-сервер RCON на указанном адресе.
func StartRconServer(ctx context.Context, listenAddr, password string, exec *Executor, log *slog.Logger) (*RconServer, error) {
	if strings.TrimSpace(password) == "" {
		return nil, errors.New("rcon password cannot be empty")
	}
	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return nil, fmt.Errorf("rcon listen %s: %w", listenAddr, err)
	}
	rs := &RconServer{
		ln:       ln,
		exec:     exec,
		passHash: sha256.Sum256([]byte(password)),
		log:      log,
		conns:    make(map[net.Conn]struct{}),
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

		rs.mu.Lock()
		if rs.closed || len(rs.conns) >= rconMaxConns {
			rs.mu.Unlock()
			_ = conn.Close()
			continue
		}
		rs.conns[conn] = struct{}{}
		rs.mu.Unlock()

		rs.wg.Add(1)
		go func(c net.Conn) {
			defer rs.wg.Done()
			defer func() {
				rs.mu.Lock()
				delete(rs.conns, c)
				rs.mu.Unlock()
				_ = c.Close()
			}()
			rs.handleConn(ctx, c)
		}(conn)
	}
}

func (rs *RconServer) handleConn(ctx context.Context, conn net.Conn) {
	authed := false
	failedAuth := 0

	for {
		if ctx.Err() != nil {
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(rconReadTimeout))
		reqID, pType, body, err := readRconPacket(conn)
		if err != nil {
			return
		}

		switch pType {
		case rconPacketAuth:
			candHash := sha256.Sum256([]byte(body))
			if subtle.ConstantTimeCompare(candHash[:], rs.passHash[:]) == 1 {
				authed = true
				failedAuth = 0
				if writeRconPacket(conn, reqID, rconPacketAuthResponse, "") != nil {
					return
				}
			} else {
				failedAuth++
				_ = writeRconPacket(conn, -1, rconPacketAuthResponse, "")
				if failedAuth >= 3 {
					rs.log.Warn("RCON client disconnected after failed auth", "remote", conn.RemoteAddr().String())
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
