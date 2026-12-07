package console

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

func TestControlSocketCommands(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	dir := t.TempDir()
	cfg := config.Default()
	cfg.DataDir = dir
	cfg.DBPath = filepath.Join(dir, "test.db")
	cfg.WhitelistPath = filepath.Join(dir, "whitelist.json")
	cfg.AdminsPath = filepath.Join(dir, "admins.json")
	cfg.MirrorsPath = filepath.Join(dir, "mirrors.json")
	cfg.ControlSocketPath = filepath.Join(dir, "ctl.sock")

	log := logging.NewLogger("error")
	st, err := storage.Open(ctx, cfg.DBPath)
	if err != nil {
		t.Fatalf("storage.Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wl, err := auth.NewWhitelistStore(cfg.WhitelistPath)
	if err != nil {
		t.Fatalf("whitelist: %v", err)
	}
	admins, err := auth.NewAdminStore(cfg.AdminsPath)
	if err != nil {
		t.Fatalf("admins: %v", err)
	}
	mr, err := mirrors.NewStore(cfg.MirrorsPath)
	if err != nil {
		t.Fatalf("mirrors: %v", err)
	}
	sess := auth.NewSessionStore(30, 120)
	mj := mojang.NewClient(cfg.MojangSessionBaseURL, cfg.MojangAPIBaseURL, 0)
	hub := ws.NewHub(&cfg, log, st, wl, admins, sess, mr, mj)
	exec := NewExecutor(wl, admins, mr, st, mj, hub, cancel)
	exec.SetDataDir(cfg.DataDir)

	cs, err := StartControlServer(ctx, cfg.ControlSocketPath, exec, log)
	if err != nil {
		t.Fatalf("StartControlServer: %v", err)
	}
	defer cs.Close()

	info, err := os.Stat(cfg.ControlSocketPath)
	if err != nil {
		t.Fatalf("stat sock: %v", err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("права сокета должны быть 0600, получено %o", info.Mode().Perm())
	}

	out, err := SendControlCommand(cfg.ControlSocketPath, []string{"mirror", "add", "--server", "pepeland", "--ip", "pepeland.net", "alt.pepeland.net:25566"})
	if err != nil {
		t.Fatalf("ctl mirror add: %v", err)
	}
	if !strings.Contains(out, "pepeland.net:25565") {
		t.Fatalf("неожиданный вывод mirror add: %s", out)
	}

	out, err = SendControlCommand(cfg.ControlSocketPath, []string{"help"})
	if err != nil || !strings.Contains(out, "whitelist add") || !strings.Contains(out, "admin add") || !strings.Contains(out, "backup [path]") {
		t.Fatalf("ctl help: out=%q err=%v", out, err)
	}

	if _, err := st.ResolveWorldContext(ctx, storage.WorldContextRequest{
		ServerName:  "pepeland",
		DimensionID: "minecraft:overworld",
	}); err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	backupOut, err := SendControlCommand(cfg.ControlSocketPath, []string{"backup"})
	if err != nil || !strings.Contains(backupOut, filepath.Join(cfg.DataDir, "backups")) {
		t.Fatalf("ctl default backup: out=%q err=%v", backupOut, err)
	}

	snapPath := filepath.Join(cfg.DataDir, "backups", "node-snapshot.db")
	snapOut, err := SendControlCommand(cfg.ControlSocketPath, []string{"backup", "node-snapshot.db"})
	if err != nil || !strings.Contains(snapOut, snapPath) {
		t.Fatalf("ctl explicit backup: out=%q err=%v", snapOut, err)
	}
	if _, err := SendControlCommand(cfg.ControlSocketPath, []string{"backup", "../escape.db"}); err == nil {
		t.Fatal("expected relative path escape in backup to fail")
	}
	if _, err := SendControlCommand(cfg.ControlSocketPath, []string{"backup", filepath.Join(t.TempDir(), "escape.db")}); err == nil {
		t.Fatal("expected absolute outside path in backup to fail")
	}

	snapStore, err := storage.Open(ctx, snapPath)
	if err != nil {
		t.Fatalf("storage.Open backup snapshot: %v", err)
	}
	defer func() { _ = snapStore.Close() }()
	backends, err := snapStore.ListBackends(ctx, "pepeland")
	if err != nil || len(backends) != 1 {
		t.Fatalf("expected 1 backend in backed-up DB, got %d (%v)", len(backends), err)
	}
}
