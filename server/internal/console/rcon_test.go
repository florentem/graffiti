package console

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"

	"graffiti-server/internal/logging"
)

func TestRconServerAuthAndCommandExecution(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	exec := NewExecutor(nil, nil, nil, nil, nil, nil, cancel)
	rconSrv, err := StartRconServer(ctx, "127.0.0.1:0", "hunter2", exec, logging.NewLogger("error"))
	if err != nil {
		t.Fatalf("StartRconServer: %v", err)
	}
	defer rconSrv.Close()

	conn, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("Dial RCON: %v", err)
	}
	defer conn.Close()

	// Command before auth fails cleanly.
	if err := writeRconPacket(conn, 1, rconPacketExec, "help"); err != nil {
		t.Fatalf("write preauth exec: %v", err)
	}
	id, _, body, err := readRconPacket(conn)
	if err != nil || id != -1 || !strings.Contains(body, "not authenticated") {
		t.Fatalf("expected not authenticated failure, got id=%d body=%q err=%v", id, body, err)
	}

	// Reconnect and test bad password -> valid password -> help command.
	conn2, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("Dial RCON 2: %v", err)
	}
	defer conn2.Close()

	if err := writeRconPacket(conn2, 10, rconPacketAuth, "wrong"); err != nil {
		t.Fatalf("write bad auth: %v", err)
	}
	id, pType, _, err := readRconPacket(conn2)
	if err != nil || id != -1 || pType != rconPacketAuthResponse {
		t.Fatalf("expected auth fail reqID=-1, got id=%d type=%d err=%v", id, pType, err)
	}

	if err := writeRconPacket(conn2, 11, rconPacketAuth, "hunter2"); err != nil {
		t.Fatalf("write valid auth: %v", err)
	}
	id, pType, _, err = readRconPacket(conn2)
	if err != nil || id != 11 || pType != rconPacketAuthResponse {
		t.Fatalf("expected auth ok reqID=11, got id=%d type=%d err=%v", id, pType, err)
	}

	if err := writeRconPacket(conn2, 12, rconPacketExec, "help"); err != nil {
		t.Fatalf("write help: %v", err)
	}
	id, pType, body, err = readRconPacket(conn2)
	if err != nil || id != 12 || pType != rconPacketRespValue || !strings.Contains(body, "Available commands:") {
		t.Fatalf("unexpected help output: id=%d type=%d body=%q err=%v", id, pType, body, err)
	}
}
