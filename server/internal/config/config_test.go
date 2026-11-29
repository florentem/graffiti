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

	// Повторная загрузка при актуальном config_version=2 не должна затирать ручные правки админа.
	v2JSON := `{
  "config_version": 2,
  "min_texel_resolution": 2,
  "max_texel_resolution": 64,
  "fingerprint_rate_per_min": 90,
  "fingerprint_burst": 15
}
`
	if err := os.WriteFile(cfgPath, []byte(v2JSON), 0o600); err != nil {
		t.Fatalf("WriteFile v2 config: %v", err)
	}
	reloaded, err := LoadOrCreate(cfgPath)
	if err != nil {
		t.Fatalf("LoadOrCreate v2: %v", err)
	}
	if reloaded.MinTexelResolution != 2 || reloaded.FingerprintRatePerMin != 90 || reloaded.FingerprintBurst != 15 {
		t.Fatalf("ручные настройки v2 перезаписаны при загрузке: %+v", reloaded)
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
