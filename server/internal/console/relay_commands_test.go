package console

import (
	"context"
	"path/filepath"
	"strings"
	"testing"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/relay"
)

func TestRelayConsoleCommands(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	cfg := config.Default()
	cfg.Mode = config.ModeRelay
	cfg.DataDir = t.TempDir()
	cfg.RelayDBPath = filepath.Join(cfg.DataDir, "relay.db")

	st, err := relay.OpenStore(ctx, cfg.RelayDBPath)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer func() { _ = st.Close() }()

	srv := relay.NewServer(&cfg, logging.NewLogger("error"), st)
	exec := NewExecutor(nil, nil, nil, nil, nil, nil, cancel)
	exec.SetRelayBackend(st, srv)

	helpOut, err := exec.Execute(ctx, []string{"help"})
	if err != nil || !strings.Contains(helpOut, "node pending") || strings.Contains(helpOut, "whitelist add") {
		t.Fatalf("unexpected relay help output: %q (%v)", helpOut, err)
	}

	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, err = st.SubmitApplication(ctx, id.PubKey, config.NodeRegistration{
		NodeName: "SMP Home",
		Contact:  "@host",
		Purpose:  "Friends survival",
		Audience: "6 people",
	}, "198.51.100.1", 50, 64, 0)
	if err != nil {
		t.Fatalf("SubmitApplication: %v", err)
	}

	pendingOut, err := exec.Execute(ctx, []string{"node", "pending"})
	if err != nil || !strings.Contains(pendingOut, "[NEW]") || !strings.Contains(pendingOut, "SMP Home") {
		t.Fatalf("node pending = %q (%v)", pendingOut, err)
	}

	approveOut, err := exec.Execute(ctx, []string{"node", "approve", id.NodeID[:8]})
	if err != nil || !strings.Contains(approveOut, "Assigned room code:") {
		t.Fatalf("node approve = %q (%v)", approveOut, err)
	}

	// Update diff check
	_, _, err = st.SubmitApplication(ctx, id.PubKey, config.NodeRegistration{
		NodeName: "SMP Home Renamed",
		Contact:  "@host2",
		Purpose:  "Friends survival",
		Audience: "8 people",
	}, "198.51.100.1", 50, 64, 0)
	if err != nil {
		t.Fatalf("SubmitApplication update: %v", err)
	}
	diffOut, err := exec.Execute(ctx, []string{"node", "pending"})
	if err != nil || !strings.Contains(diffOut, "[UPDATE]") || !strings.Contains(diffOut, `"SMP Home" -> "SMP Home Renamed"`) {
		t.Fatalf("node pending update diff = %q (%v)", diffOut, err)
	}

	limitOut, err := exec.Execute(ctx, []string{"node", "set-limit", id.NodeID, "24"})
	if err != nil || !strings.Contains(limitOut, "max_clients=24") {
		t.Fatalf("node set-limit = %q (%v)", limitOut, err)
	}

	infoOut, err := exec.Execute(ctx, []string{"node", "info", id.NodeID[:6]})
	if err != nil || !strings.Contains(infoOut, "Recent Audit:") {
		t.Fatalf("node info = %q (%v)", infoOut, err)
	}

	listOut, err := exec.Execute(ctx, []string{"node", "list"})
	if err != nil || !strings.Contains(listOut, "[UPDATE PENDING]") {
		t.Fatalf("node list = %q (%v)", listOut, err)
	}

	if _, err := exec.Execute(ctx, []string{"node", "ban", id.NodeID, "abuse"}); err != nil {
		t.Fatalf("node ban: %v", err)
	}
	if _, err := exec.Execute(ctx, []string{"node", "unban", id.NodeID}); err != nil {
		t.Fatalf("node unban: %v", err)
	}
}
