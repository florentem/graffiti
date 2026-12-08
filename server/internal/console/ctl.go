package console

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"
)

type ctlRequest struct {
	Args []string `json:"args"`
}

type ctlResponse struct {
	OK     bool   `json:"ok"`
	Output string `json:"output,omitempty"`
	Error  string `json:"error,omitempty"`
}

// StartStdin запускает чтение интерактивных команд из stdin (для docker attach и локального запуска).
func StartStdin(ctx context.Context, exec *Executor, log *slog.Logger) {
	go func() {
		scanner := bufio.NewScanner(os.Stdin)
		scanner.Buffer(make([]byte, 4096), 64*1024)
		for scanner.Scan() {
			if ctx.Err() != nil {
				return
			}
			line := scanner.Text()
			args, err := SplitArgs(line)
			if err != nil {
				fmt.Fprintf(os.Stderr, "Failed to parse command: %v\n", err)
				continue
			}
			if len(args) == 0 {
				continue
			}
			out, err := exec.Execute(ctx, args)
			if err != nil {
				fmt.Fprintf(os.Stderr, "Error: %v\n", err)
			} else if out != "" {
				fmt.Println(out)
			}
		}
		if err := scanner.Err(); err != nil && !errors.Is(err, io.EOF) {
			log.Debug("stdin reader stopped", "err", err)
		}
	}()
}

// ControlServer слушает локальный Unix-сокет внутри контейнера для команд docker exec ... ctl.
type ControlServer struct {
	path string
	ln   net.Listener
	exec *Executor
	log  *slog.Logger
	wg   sync.WaitGroup
}

// StartControlServer открывает Unix-сокет с правами 0600, недоступный извне контейнера.
func StartControlServer(ctx context.Context, sockPath string, exec *Executor, log *slog.Logger) (*ControlServer, error) {
	sockDir := filepath.Dir(sockPath)
	if err := os.MkdirAll(sockDir, 0o700); err != nil {
		return nil, err
	}
	if runtime.GOOS != "windows" {
		if info, statErr := os.Stat(sockDir); statErr == nil && (info.Mode().Perm()&0o077) != 0 {
			if filepath.Base(sockDir) == "ctl" {
				if chErr := os.Chmod(sockDir, 0o700); chErr != nil && log != nil {
					log.Warn("failed to restrict control socket directory permissions", "dir", sockDir, "err", chErr)
				}
			} else if log != nil {
				log.Warn("control socket parent directory has permissive permissions", "dir", sockDir, "mode", fmt.Sprintf("%04o", info.Mode().Perm()))
			}
		}
	}
	_ = os.Remove(sockPath)

	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		return nil, fmt.Errorf("listen control socket %s: %w", sockPath, err)
	}
	if runtime.GOOS != "windows" {
		if err := os.Chmod(sockPath, 0o600); err != nil {
			_ = ln.Close()
			return nil, err
		}
	}

	cs := &ControlServer{
		path: sockPath,
		ln:   ln,
		exec: exec,
		log:  log,
	}

	cs.wg.Add(1)
	go func() {
		defer cs.wg.Done()
		for {
			conn, err := ln.Accept()
			if err != nil {
				if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
					return
				}
				continue
			}
			cs.wg.Add(1)
			go func(c net.Conn) {
				defer cs.wg.Done()
				cs.handleConn(ctx, c)
			}(conn)
		}
	}()

	log.Debug("control socket opened", "path", sockPath)
	return cs, nil
}

func (cs *ControlServer) handleConn(ctx context.Context, conn net.Conn) {
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(20 * time.Second))

	var req ctlRequest
	if err := json.NewDecoder(io.LimitReader(conn, 64*1024)).Decode(&req); err != nil {
		_ = json.NewEncoder(conn).Encode(ctlResponse{OK: false, Error: err.Error()})
		return
	}
	out, err := cs.exec.Execute(ctx, req.Args)
	if err != nil {
		_ = json.NewEncoder(conn).Encode(ctlResponse{OK: false, Error: err.Error()})
		return
	}
	_ = json.NewEncoder(conn).Encode(ctlResponse{OK: true, Output: out})
}

// Close закрывает управляющий сокет и удаляет файл сокета.
func (cs *ControlServer) Close() {
	if cs == nil {
		return
	}
	_ = cs.ln.Close()
	cs.wg.Wait()
	_ = os.Remove(cs.path)
}

// SendControlCommand подключается к локальному Unix-сокету и выполняет команду.
func SendControlCommand(sockPath string, args []string) (string, error) {
	if len(args) == 0 {
		return "", errors.New("specify a command (e.g. graffiti-server ctl help)")
	}
	conn, err := net.DialTimeout("unix", sockPath, 5*time.Second)
	if err != nil {
		return "", fmt.Errorf("connect to socket %s: %w", sockPath, err)
	}
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(20 * time.Second))

	if err := json.NewEncoder(conn).Encode(ctlRequest{Args: args}); err != nil {
		return "", err
	}
	var resp ctlResponse
	if err := json.NewDecoder(conn).Decode(&resp); err != nil {
		return "", err
	}
	if !resp.OK {
		return "", errors.New(resp.Error)
	}
	return resp.Output, nil
}
