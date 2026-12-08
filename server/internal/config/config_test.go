package config

import (
	"os"
	"path/filepath"
	"testing"
)

func TestLoadOrCreateMigratesLegacyConfig(t *testing.T) {
	dir := t.TempDir()
	cfgPath := filepath.Join(dir, "config.json")

	// Симулируем старый конфиг этапов 1–4 без config_version, с min_texel_resolution=8 и низким rate-limit отпечатков.
	legacyJSON := `{
  "listen_addr": "0.0.0.0:9090",
  "min_texel_resolution": 8,
  "max_texel_resolution": 64,
  "fingerprint_rate_per_min": 60,
  "fingerprint_burst": 10
}
`
	if err := os.WriteFile(cfgPath, []byte(legacyJSON), 0o600); err != nil {
		t.Fatalf("WriteFile legacy config: %v", err)
	}

	cfg, err := LoadOrCreate(cfgPath)
	if err != nil {
		t.Fatalf("LoadOrCreate: %v", err)
	}
	if cfg.ConfigVersion != CurrentConfigVersion {
		t.Fatalf("ConfigVersion = %d, ожидалось %d", cfg.ConfigVersion, CurrentConfigVersion)
	}
	if cfg.MinTexelResolution != 1 {
		t.Fatalf("MinTexelResolution = %d, ожидалось 1 после миграции", cfg.MinTexelResolution)
	}
	if cfg.FingerprintRatePerMin != 120 || cfg.FingerprintBurst != 24 {
		t.Fatalf("лимиты отпечатков не мигрировались: rate=%d burst=%d", cfg.FingerprintRatePerMin, cfg.FingerprintBurst)
	}
	if cfg.ListenAddr != "0.0.0.0:9090" {
		t.Fatalf("пользовательский listen_addr потерян: %s", cfg.ListenAddr)
	}

	// Повторная загрузка при актуальном CurrentConfigVersion не должна затирать ручные правки админа.
	v5JSON := `{
  "config_version": 5,
  "mode": "relay",
  "min_texel_resolution": 2,
  "max_texel_resolution": 64,
  "fingerprint_rate_per_min": 90,
  "fingerprint_burst": 15,
  "trusted_proxies": [],
  "relay_max_clients_per_node_per_ip": 6,
  "max_pre_auth_conns": 20,
  "max_bytes_per_player": 1048576,
  "max_deleted_drawings_per_player": 12,
  "max_deleted_bytes_per_player": 524288,
  "deleted_retention_days": 7,
  "max_layers_per_block": 16,
  "max_snapshot_bytes_per_subscribe": 8388608,
  "fingerprint_consensus_players": 3,
  "max_backends_per_server": 32
}
`
	if err := os.WriteFile(cfgPath, []byte(v5JSON), 0o600); err != nil {
		t.Fatalf("WriteFile v5 config: %v", err)
	}
	reloaded, err := LoadOrCreate(cfgPath)
	if err != nil {
		t.Fatalf("LoadOrCreate v5: %v", err)
	}
	if reloaded.MinTexelResolution != 2 || reloaded.FingerprintRatePerMin != 90 || reloaded.FingerprintBurst != 15 || reloaded.Mode != ModeRelay ||
		reloaded.MaxBytesPerPlayer != 1048576 || reloaded.MaxLayersPerBlock != 16 || reloaded.FingerprintConsensusPlayers != 3 ||
		len(reloaded.TrustedProxies) != 0 || reloaded.RelayMaxClientsPerNodePerIP != 6 || reloaded.MaxPreAuthConns != 20 {
		t.Fatalf("ручные настройки v5 перезаписаны при загрузке: %+v", reloaded)
	}
}

func TestEnvOverridesForModeRelayAndRcon(t *testing.T) {
	t.Setenv("GRAFFITI_MODE", "standalone")
	t.Setenv("GRAFFITI_RCON_ENABLED", "true")
	t.Setenv("GRAFFITI_RCON_PASSWORD", "secret-pass")
	t.Setenv("GRAFFITI_RCON_LISTEN_ADDR", "127.0.0.1:25585")

	cfg, err := LoadOrCreate(filepath.Join(t.TempDir(), "config.json"))
	if err != nil {
		t.Fatalf("LoadOrCreate with env: %v", err)
	}
	if cfg.Mode != ModeStandalone || !cfg.RconEnabled || cfg.RconPassword != "secret-pass" || cfg.RconListenAddr != "127.0.0.1:25585" {
		t.Fatalf("unexpected env config: %+v", cfg)
	}
}

func TestUtf8BomInConfigAndRegistration(t *testing.T) {
	dir := t.TempDir()
	cfgPath := filepath.Join(dir, "config.json")
	bomJSON := append([]byte{0xEF, 0xBB, 0xBF}, []byte(`{
  "config_version": 3,
  "mode": "node",
  "registration": {
    "node_name": "Windows Node",
    "contact": "@winhost",
    "purpose": "Home hosting test",
    "audience": "Friends"
  }
}`)...)
	if err := os.WriteFile(cfgPath, bomJSON, 0o600); err != nil {
		t.Fatalf("WriteFile bom config: %v", err)
	}
	cfg, err := LoadOrCreate(cfgPath)
	if err != nil {
		t.Fatalf("LoadOrCreate with UTF-8 BOM failed: %v", err)
	}
	if cfg.ListenAddr != "127.0.0.1:8080" || cfg.Registration.NodeName != "Windows Node" {
		t.Fatalf("unexpected BOM config: %+v", cfg)
	}
	reg, err := ReloadRegistration(cfg, cfgPath)
	if err != nil || reg.NodeName != "Windows Node" {
		t.Fatalf("ReloadRegistration = %+v, %v", reg, err)
	}
	if _, vErr := reg.Validate(); vErr != nil {
		t.Fatalf("ReloadRegistration failed validation: %v", vErr)
	}

	// Reject Minecraft § color formatting codes and Unicode Bidi controls.
	badSection := NodeRegistration{NodeName: "§cEvil", Contact: "@a", Purpose: "Test ok", Audience: "Friends"}
	if _, err := badSection.Validate(); err == nil {
		t.Fatal("expected § formatting character in node_name to be rejected")
	}
	badBidi := NodeRegistration{NodeName: "Safe\u202EName", Contact: "@a", Purpose: "Test ok", Audience: "Friends"}
	if _, err := badBidi.Validate(); err == nil {
		t.Fatal("expected Unicode Bidi RLO in node_name to be rejected")
	}
	if clean := SanitizeDisplayText("§4Fake\u202EName§l!"); clean != "FakeName!" {
		t.Fatalf("SanitizeDisplayText = %q, want %q", clean, "FakeName!")
	}
}

func TestValidateRejectsInvalidBounds(t *testing.T) {
	cases := []struct {
		name   string
		mutate func(*Config)
	}{
		{name: "zero auth challenge ttl", mutate: func(c *Config) { c.AuthChallengeTTLSeconds = 0 }},
		{name: "zero subscribe radius", mutate: func(c *Config) { c.MaxSubscribeRadiusChunks = 0 }},
		{name: "zero snapshots per msg", mutate: func(c *Config) { c.MaxSnapshotsPerMessage = 0 }},
		{name: "zero fingerprints", mutate: func(c *Config) { c.MaxFingerprintsPerMsg = 0 }},
		{name: "overflow uint16 fingerprints", mutate: func(c *Config) { c.MaxFingerprintsPerMsg = 65536 }},
		{name: "invalid mode", mutate: func(c *Config) { c.Mode = "bogus" }},
		{name: "rcon missing password", mutate: func(c *Config) { c.RconEnabled = true; c.RconPassword = "" }},
		{name: "rcon short password", mutate: func(c *Config) { c.RconEnabled = true; c.RconPassword = "short" }},
		{name: "rcon non-loopback without allow remote", mutate: func(c *Config) {
			c.RconEnabled = true
			c.RconPassword = "longpassword1"
			c.RconListenAddr = "0.0.0.0:25575"
		}},
		{name: "invalid trusted proxy cidr", mutate: func(c *Config) { c.TrustedProxies = []string{"not-an-ip"} }},
		{name: "zero max pre auth conns", mutate: func(c *Config) { c.MaxPreAuthConns = 0 }},
		{name: "zero per node per ip", mutate: func(c *Config) { c.RelayMaxClientsPerNodePerIP = 0 }},
		{name: "zero max bytes per player", mutate: func(c *Config) { c.MaxBytesPerPlayer = 0 }},
		{name: "zero max layers per block", mutate: func(c *Config) { c.MaxLayersPerBlock = 0 }},
		{name: "zero max snapshot bytes", mutate: func(c *Config) { c.MaxSnapshotBytesPerSubscribe = 0 }},
		{name: "zero fingerprint consensus", mutate: func(c *Config) { c.FingerprintConsensusPlayers = 0 }},
		{name: "oversized max message bytes", mutate: func(c *Config) { c.MaxMessageBytes = 32 * 1024 * 1024 }},
		{name: "invalid mojang session url", mutate: func(c *Config) { c.MojangSessionBaseURL = "ftp://bad" }},
		{name: "whitespace relay target", mutate: func(c *Config) { c.RelayTarget = "evil host" }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := Default()
			tc.mutate(&cfg)
			if err := cfg.validate(); err == nil {
				t.Fatalf("expected validate() error for case %q", tc.name)
			}
		})
	}
}

func TestLoadReadOnlyModeRelayDefaultsAndDynamicDataDir(t *testing.T) {
	missingPath := filepath.Join(t.TempDir(), "missing.json")
	if _, err := LoadReadOnly(missingPath); err == nil {
		t.Fatal("expected LoadReadOnly on missing config.json to fail without creating file")
	}
	if _, statErr := os.Stat(missingPath); !os.IsNotExist(statErr) {
		t.Fatalf("LoadReadOnly must not create config.json, statErr=%v", statErr)
	}

	dir := t.TempDir()
	cfgPath := filepath.Join(dir, "config.json")
	relayCfg, err := LoadOrCreateWithOptions(cfgPath, LoadOptions{
		ModeOverride:  ModeRelay,
		CreateMissing: true,
	})
	if err != nil {
		t.Fatalf("LoadOrCreateWithOptions relay: %v", err)
	}
	if relayCfg.ListenAddr != "0.0.0.0:8080" || relayCfg.MaxSnapshotBytesPerSubscribe != 16*1024*1024 {
		t.Fatalf("unexpected relay defaults: listen=%q snapshotCap=%d", relayCfg.ListenAddr, relayCfg.MaxSnapshotBytesPerSubscribe)
	}

	// Relocating GRAFFITI_DATA_DIR must recompute derived paths because starter config.json omits them.
	newDataDir := filepath.Join(t.TempDir(), "custom-data")
	t.Setenv("GRAFFITI_DATA_DIR", newDataDir)
	reloaded, err := LoadReadOnly(cfgPath)
	if err != nil {
		t.Fatalf("LoadReadOnly after GRAFFITI_DATA_DIR change: %v", err)
	}
	if reloaded.DBPath != filepath.Join(newDataDir, "graffiti.db") ||
		reloaded.ControlSocketPath != filepath.Join(newDataDir, "ctl", "graffiti-ctl.sock") {
		t.Fatalf("derived paths did not follow updated GRAFFITI_DATA_DIR: db=%q ctl=%q",
			reloaded.DBPath, reloaded.ControlSocketPath)
	}
}

func TestRelayAndPreAuthEnvOverrides(t *testing.T) {
	t.Setenv("GRAFFITI_RELAY_DEFAULT_MAX_CLIENTS", "96")
	t.Setenv("GRAFFITI_RELAY_MAX_TOTAL_CLIENTS", "1024")
	t.Setenv("GRAFFITI_RELAY_MAX_CLIENTS_PER_IP", "24")
	t.Setenv("GRAFFITI_RELAY_MAX_CLIENTS_PER_NODE_PER_IP", "6")
	t.Setenv("GRAFFITI_RELAY_FORWARD_REAL_IP", "true")
	t.Setenv("GRAFFITI_MAX_PRE_AUTH_CONNS", "48")

	cfg, err := LoadOrCreate(filepath.Join(t.TempDir(), "config.json"))
	if err != nil {
		t.Fatalf("LoadOrCreate: %v", err)
	}
	if cfg.RelayDefaultMaxClients != 96 ||
		cfg.RelayMaxTotalClients != 1024 ||
		cfg.RelayMaxClientsPerIP != 24 ||
		cfg.RelayMaxClientsPerNodePerIP != 6 ||
		!cfg.RelayForwardRealIP ||
		cfg.MaxPreAuthConns != 48 {
		t.Fatalf("unexpected env overrides: %+v", cfg)
	}
}
