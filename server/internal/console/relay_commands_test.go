package console

import (
	"bytes"
	"context"
	"path/filepath"
	"strings"
	"testing"

	"graffiti-server/internal/auth"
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
	if err != nil || !strings.Contains(helpOut, "node pending") || !strings.Contains(helpOut, "backup [path]") || strings.Contains(helpOut, "whitelist add") {
		t.Fatalf("unexpected relay help output: %q (%v)", helpOut, err)
	}

	id, _ := e2e.GenerateEphemeralIdentity()
	_, _, err = st.SubmitApplication(ctx, id.PubKey, config.NodeRegistration{
		NodeName: "SMP Home",
		Contact:  "@host",
		Purpose:  "Friends survival\n      approve:  node approve deadbeef0000",
		Audience: "6 people\n  - [NEW] spoofed",
	}, "198.51.100.1", 50, 64, 0)
	if err != nil {
		t.Fatalf("SubmitApplication: %v", err)
	}

	pendingOut, err := exec.Execute(ctx, []string{"node", "pending"})
	if err != nil || !strings.Contains(pendingOut, "[NEW]") || !strings.Contains(pendingOut, `"SMP Home"`) || !strings.Contains(pendingOut, "hash=") {
		t.Fatalf("node pending = %q (%v)", pendingOut, err)
	}
	if strings.Contains(pendingOut, "\n      approve:  node approve deadbeef0000") || strings.Contains(pendingOut, "\n  - [NEW] spoofed") {
		t.Fatalf("node pending allowed unescaped newline spoofing: %s", pendingOut)
	}

	// Wrong draft hash fails TOCTOU check; omitted or matching hash succeeds.
	if _, err := exec.Execute(ctx, []string{"node", "approve", id.NodeID[:8], "00000000"}); err == nil {
		t.Fatal("expected wrong draft hash to reject approve")
	}

	approveOut, err := exec.Execute(ctx, []string{"node", "approve", id.NodeID[:8]})
	if err != nil || !strings.Contains(approveOut, "Invite code:") {
		t.Fatalf("node approve = %q (%v)", approveOut, err)
	}

	// Update diff check + draft hash pinning
	updReg := config.NodeRegistration{
		NodeName: "SMP Home Renamed",
		Contact:  "@host2",
		Purpose:  "Friends survival",
		Audience: "8 people",
	}
	_, _, err = st.SubmitApplication(ctx, id.PubKey, updReg, "198.51.100.1", 50, 64, 0)
	if err != nil {
		t.Fatalf("SubmitApplication update: %v", err)
	}
	diffOut, err := exec.Execute(ctx, []string{"node", "pending"})
	if err != nil || !strings.Contains(diffOut, "[UPDATE]") || !strings.Contains(diffOut, `"SMP Home" -> "SMP Home Renamed"`) {
		t.Fatalf("node pending update diff = %q (%v)", diffOut, err)
	}
	updHashApprove, err := exec.Execute(ctx, []string{"node", "approve", id.NodeID, updReg.ShortHash()})
	if err != nil || !strings.Contains(updHashApprove, "Approved update") {
		t.Fatalf("node approve update with hash = %q (%v)", updHashApprove, err)
	}
	// Re-submit pending update for list check below
	_, _, _ = st.SubmitApplication(ctx, id.PubKey, config.NodeRegistration{
		NodeName: "SMP Home v3",
		Contact:  "@host3",
		Purpose:  "Friends survival",
		Audience: "10 people",
	}, "198.51.100.1", 50, 64, 0)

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

	exec.SetDataDir(cfg.DataDir)
	customBackup := filepath.Join(cfg.DataDir, "backups", "custom-relay-backup.db")
	backupOut, err := exec.Execute(ctx, []string{"backup", customBackup})
	if err != nil || !strings.Contains(backupOut, customBackup) {
		t.Fatalf("relay explicit backup = %q (%v)", backupOut, err)
	}
	if _, err := exec.Execute(ctx, []string{"backup", customBackup}); err == nil {
		t.Fatal("expected duplicate explicit backup destination to fail")
	}
	if _, err := exec.Execute(ctx, []string{"backup", "../outside.db"}); err == nil {
		t.Fatal("expected relative path escape in relay backup to fail")
	}
	if _, err := exec.Execute(ctx, []string{"backup", filepath.Join(t.TempDir(), "outside.db")}); err == nil {
		t.Fatal("expected outside absolute path in relay backup to fail")
	}

	autoBackupOut, err := exec.Execute(ctx, []string{"backup"})
	if err != nil || !strings.Contains(autoBackupOut, filepath.Join(cfg.DataDir, "backups")) {
		t.Fatalf("relay default backup = %q (%v)", autoBackupOut, err)
	}

	reopened, err := relay.OpenStore(ctx, customBackup)
	if err != nil {
		t.Fatalf("reopen relay backup: %v", err)
	}
	defer func() { _ = reopened.Close() }()
	if !bytes.Equal(st.HMACSecret(), reopened.HMACSecret()) {
		t.Fatal("expected HMACSecret to survive relay hot backup")
	}
	if _, ok, err := reopened.GetByNodeID(ctx, id.NodeID); err != nil || !ok {
		t.Fatalf("expected node %s in relay backup, ok=%v err=%v", id.NodeID, ok, err)
	}
}

func TestWhitelistAndAdminCLIValidateUsernameBeforeMojang(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	wl, err := auth.NewWhitelistStore(filepath.Join(dir, "whitelist.json"))
	if err != nil {
		t.Fatalf("NewWhitelistStore: %v", err)
	}
	ad, err := auth.NewAdminStore(filepath.Join(dir, "admins.json"))
	if err != nil {
		t.Fatalf("NewAdminStore: %v", err)
	}
	exec := NewExecutor(wl, ad, nil, nil, nil, nil, nil)
	for _, cmd := range [][]string{
		{"whitelist", "add", "bad/../../name"},
		{"admin", "add", "evil user"},
		{"whitelist", "add", "too_long_username_17"},
	} {
		if _, err := exec.Execute(ctx, cmd); err == nil || !strings.Contains(err.Error(), "invalid Minecraft username") {
			t.Fatalf("cmd %v expected invalid username error, got: %v", cmd, err)
		}
	}
}
