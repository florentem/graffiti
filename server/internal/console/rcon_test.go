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
	rconSrv, err := StartRconServer(ctx, "127.0.0.1:0", "hunter2-strong", false, exec, logging.NewLogger("error"))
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

	if err := writeRconPacket(conn2, 11, rconPacketAuth, "hunter2-strong"); err != nil {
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

func TestRconServerSecurityAndPerIPCooldown(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	exec := NewExecutor(nil, nil, nil, nil, nil, nil, cancel)
	if _, err := StartRconServer(ctx, "127.0.0.1:0", "short77", false, exec, logging.NewLogger("error")); err == nil {
		t.Fatal("expected short RCON password to be rejected")
	}
	if _, err := StartRconServer(ctx, "0.0.0.0:25575", "strong-password-1", false, exec, logging.NewLogger("error")); err == nil {
		t.Fatal("expected non-loopback RCON listen without allowRemote to be rejected")
	}

	rconSrv, err := StartRconServer(ctx, "127.0.0.1:0", "strong-password-1", false, exec, logging.NewLogger("error"))
	if err != nil {
		t.Fatalf("StartRconServer: %v", err)
	}
	defer rconSrv.Close()

	// Fail twice on conn1 and disconnect before hitting per-connection limit 3,
	// then fail once more on conn2 to verify cross-reconnect IP brute-force cooldown.
	conn1, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("Dial RCON 1: %v", err)
	}
	for i := int32(1); i <= 2; i++ {
		if err := writeRconPacket(conn1, i, rconPacketAuth, "bad-pass"); err != nil {
			_ = conn1.Close()
			t.Fatalf("write bad auth %d: %v", i, err)
		}
		if id, _, _, err := readRconPacket(conn1); err != nil || id != -1 {
			_ = conn1.Close()
			t.Fatalf("expected auth fail %d, got id=%d err=%v", i, id, err)
		}
	}
	_ = conn1.Close()

	conn2, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("Dial RCON 2: %v", err)
	}
	if err := writeRconPacket(conn2, 3, rconPacketAuth, "bad-pass"); err != nil {
		_ = conn2.Close()
		t.Fatalf("write bad auth 3: %v", err)
	}
	if id, _, _, err := readRconPacket(conn2); err != nil || id != -1 {
		_ = conn2.Close()
		t.Fatalf("expected auth fail 3, got id=%d err=%v", id, err)
	}
	_ = conn2.Close()

	// Immediate reconnect from the same IP should be dropped during cooldown even with right password.
	conn3, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err == nil {
		defer conn3.Close()
		_ = conn3.SetDeadline(time.Now().Add(2 * time.Second))
		_ = writeRconPacket(conn3, 4, rconPacketAuth, "strong-password-1")
		if _, _, _, readErr := readRconPacket(conn3); readErr == nil {
			t.Fatal("expected immediate reconnect from cooled-down IP to fail")
		}
	}
}

func TestRconPerIPConnCap(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	exec := NewExecutor(nil, nil, nil, nil, nil, nil, cancel)
	rconSrv, err := StartRconServer(ctx, "127.0.0.1:0", "strong-password-2", false, exec, logging.NewLogger("error"))
	if err != nil {
		t.Fatalf("StartRconServer: %v", err)
	}
	defer rconSrv.Close()

	c1, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial 1: %v", err)
	}
	defer c1.Close()
	c2, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial 2: %v", err)
	}
	defer c2.Close()

	// Authenticate c1 and c2 so both stay open cleanly without hitting pre-auth timeout.
	for idx, c := range []net.Conn{c1, c2} {
		_ = writeRconPacket(c, int32(idx+1), rconPacketAuth, "strong-password-2")
		if id, pType, _, rErr := readRconPacket(c); rErr != nil || id != int32(idx+1) || pType != rconPacketAuthResponse {
			t.Fatalf("auth conn %d: id=%d type=%d err=%v", idx+1, id, pType, rErr)
		}
	}

	// 3rd simultaneous connection from the same loopback IP exceeds rconMaxConnsPerIP=2 and is dropped.
	c3, err := net.DialTimeout("tcp", rconSrv.Addr(), 2*time.Second)
	if err == nil {
		defer c3.Close()
		_ = c3.SetDeadline(time.Now().Add(2 * time.Second))
		_ = writeRconPacket(c3, 3, rconPacketAuth, "strong-password-2")
		if _, _, _, rErr := readRconPacket(c3); rErr == nil {
			t.Fatal("expected 3rd simultaneous connection from same IP to be rejected")
		}
	}

	// Closing c1 releases the per-IP slot so a replacement connection can authenticate.
	_ = c1.Close()
	deadline := time.Now().Add(2 * time.Second)
	var replacementOK bool
	for time.Now().Before(deadline) {
		c4, dErr := net.DialTimeout("tcp", rconSrv.Addr(), 500*time.Millisecond)
		if dErr != nil {
			time.Sleep(20 * time.Millisecond)
			continue
		}
		_ = c4.SetDeadline(time.Now().Add(time.Second))
		if wErr := writeRconPacket(c4, 4, rconPacketAuth, "strong-password-2"); wErr == nil {
			if id, pType, _, rErr := readRconPacket(c4); rErr == nil && id == 4 && pType == rconPacketAuthResponse {
				replacementOK = true
				_ = c4.Close()
				break
			}
		}
		_ = c4.Close()
		time.Sleep(25 * time.Millisecond)
	}
	if !replacementOK {
		t.Fatal("expected per-IP RCON slot to be released after closing c1")
	}
}
