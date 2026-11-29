package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// CurrentConfigVersion задаёт актуальную версию формата config.json для автоматической миграции.
const CurrentConfigVersion = 2

// Config содержит все настройки Go-сервера граффити.
type Config struct {
	ConfigVersion              int    `json:"config_version"`
	ListenAddr                 string `json:"listen_addr"`
	TLSEnabled                 bool   `json:"tls_enabled"`
	TLSCertFile                string `json:"tls_cert_file"`
	TLSKeyFile                 string `json:"tls_key_file"`
	DataDir                    string `json:"data_dir"`
	DBPath                     string `json:"db_path"`
	WhitelistPath              string `json:"whitelist_path"`
	AdminsPath                 string `json:"admins_path"`
	MirrorsPath                string `json:"mirrors_path"`
	ControlSocketPath          string `json:"control_socket_path"`
	LogLevel                   string `json:"log_level"`
	SessionTTLSeconds          int    `json:"session_ttl_seconds"`
	SessionMaxAgeSeconds       int    `json:"session_max_age_seconds"`
	AuthChallengeTTLSeconds    int    `json:"auth_challenge_ttl_seconds"`
	MojangSessionBaseURL       string `json:"mojang_session_base_url"`
	MojangAPIBaseURL           string `json:"mojang_api_base_url"`
	MojangCacheTTLSeconds      int    `json:"mojang_cache_ttl_seconds"`
	MaxMessageBytes            int64  `json:"max_message_bytes"`
	MaxLayersPerDrawing        int    `json:"max_layers_per_drawing"`
	MaxTexelsPerDrawing        int    `json:"max_texels_per_drawing"`
	MaxDrawingsPerPlayer       int    `json:"max_drawings_per_player"`
	MaxTexelsPerPlayer         int64  `json:"max_texels_per_player"`
	MaxLayersPerFace           int    `json:"max_layers_per_face"`
	MinTexelResolution         int    `json:"min_texel_resolution"`
	MaxTexelResolution         int    `json:"max_texel_resolution"`
	MaxSubscribeRadiusChunks   int    `json:"max_subscribe_radius_chunks"`
	MaxSnapshotsPerMessage     int    `json:"max_snapshots_per_message"`
	MaxFingerprintsPerMsg      int    `json:"max_fingerprints_per_msg"`
	FingerprintMatchThreshold  int    `json:"fingerprint_match_threshold"`
	FingerprintMismatchThreshold int  `json:"fingerprint_mismatch_threshold"`
	WorldContextRatePerMin     int    `json:"world_context_rate_per_min"`
	WorldContextBurst          int    `json:"world_context_burst"`
	CreateRatePerMin           int    `json:"create_rate_per_min"`
	CreateBurst                int    `json:"create_burst"`
	FingerprintRatePerMin      int    `json:"fingerprint_rate_per_min"`
	FingerprintBurst           int    `json:"fingerprint_burst"`
}

// Default возвращает конфигурацию по умолчанию со щедрыми лимитами (см. README).
func Default() Config {
	return Config{
		ConfigVersion:                CurrentConfigVersion,
		ListenAddr:                   "0.0.0.0:8080",
		TLSEnabled:                   false,
		DataDir:                      "./data",
		LogLevel:                     "info",
		SessionTTLSeconds:            1800,
		SessionMaxAgeSeconds:         43200,
		AuthChallengeTTLSeconds:      30,
		MojangSessionBaseURL:         "https://sessionserver.mojang.com",
		MojangAPIBaseURL:             "https://api.mojang.com",
		MojangCacheTTLSeconds:        300,
		MaxMessageBytes:              1048576,
		MaxLayersPerDrawing:          512,
		MaxTexelsPerDrawing:          65536,
		MaxDrawingsPerPlayer:         500,
		MaxTexelsPerPlayer:           2000000,
		MaxLayersPerFace:             8,
		MinTexelResolution:           1,
		MaxTexelResolution:           64,
		MaxSubscribeRadiusChunks:     64,
		MaxSnapshotsPerMessage:       512,
		MaxFingerprintsPerMsg:        64,
		FingerprintMatchThreshold:    10,
		FingerprintMismatchThreshold: 100,
		WorldContextRatePerMin:       30,
		WorldContextBurst:            5,
		CreateRatePerMin:             12,
		CreateBurst:                  3,
		FingerprintRatePerMin:        120,
		FingerprintBurst:             24,
	}
}

// LoadOrCreate загружает конфигурацию из файла или создаёт файл со значениями по умолчанию,
// затем применяет переопределения из переменных окружения.
func LoadOrCreate(configPath string) (*Config, error) {
	cfg := Default()
	if envDataDir := strings.TrimSpace(os.Getenv("GRAFFITI_DATA_DIR")); envDataDir != "" {
		cfg.DataDir = envDataDir
	}

	if configPath == "" {
		if envPath := strings.TrimSpace(os.Getenv("GRAFFITI_CONFIG_PATH")); envPath != "" {
			configPath = envPath
		} else {
			configPath = filepath.Join(cfg.DataDir, "config.json")
		}
	}

	raw, err := os.ReadFile(configPath)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return nil, fmt.Errorf("read %s: %w", configPath, err)
		}
		if err := os.MkdirAll(filepath.Dir(configPath), 0o755); err != nil {
			return nil, fmt.Errorf("create config directory: %w", err)
		}
		cfg.fillDerivedPaths()
		if err := writeJSONAtomic(configPath, &cfg); err != nil {
			return nil, fmt.Errorf("write default %s: %w", configPath, err)
		}
	} else {
		cfg.ConfigVersion = 0
		if err := json.Unmarshal(raw, &cfg); err != nil {
			return nil, fmt.Errorf("parse %s: %w", configPath, err)
		}
		if cfg.migrateIfNeeded() {
			if err := writeJSONAtomic(configPath, &cfg); err != nil {
				return nil, fmt.Errorf("write migrated %s: %w", configPath, err)
			}
		}
	}

	cfg.applyEnv()
	cfg.fillDerivedPaths()
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	return &cfg, nil
}

func (c *Config) migrateIfNeeded() bool {
	if c.ConfigVersion >= CurrentConfigVersion {
		return false
	}
	// Миграция с legacy-конфига этапов 1–4: допускаем 3D-поднаборы текстур (напр. 4x16 забор) и частую загрузку чанков.
	if c.MinTexelResolution > 1 {
		c.MinTexelResolution = 1
	}
	if c.FingerprintRatePerMin < 120 {
		c.FingerprintRatePerMin = 120
	}
	if c.FingerprintBurst < 24 {
		c.FingerprintBurst = 24
	}
	c.ConfigVersion = CurrentConfigVersion
	return true
}

func (c *Config) fillDerivedPaths() {
	if c.DataDir == "" {
		c.DataDir = "./data"
	}
	if c.DBPath == "" {
		c.DBPath = filepath.Join(c.DataDir, "graffiti.db")
	}
	if c.WhitelistPath == "" {
		c.WhitelistPath = filepath.Join(c.DataDir, "whitelist.json")
	}
	if c.AdminsPath == "" {
		c.AdminsPath = filepath.Join(c.DataDir, "admins.json")
	}
	if c.MirrorsPath == "" {
		c.MirrorsPath = filepath.Join(c.DataDir, "mirrors.json")
	}
	if c.ControlSocketPath == "" {
		c.ControlSocketPath = filepath.Join(c.DataDir, "graffiti-ctl.sock")
	}
}

func (c *Config) applyEnv() {
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_LISTEN_ADDR")); v != "" {
		c.ListenAddr = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_DATA_DIR")); v != "" {
		c.DataDir = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_DB_PATH")); v != "" {
		c.DBPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_WHITELIST_PATH")); v != "" {
		c.WhitelistPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_ADMINS_PATH")); v != "" {
		c.AdminsPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_MIRRORS_PATH")); v != "" {
		c.MirrorsPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_CONTROL_SOCKET")); v != "" {
		c.ControlSocketPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_LOG_LEVEL")); v != "" {
		c.LogLevel = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_TLS_ENABLED")); v != "" {
		if b, err := strconv.ParseBool(v); err == nil {
			c.TLSEnabled = b
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_TLS_CERT")); v != "" {
		c.TLSCertFile = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_TLS_KEY")); v != "" {
		c.TLSKeyFile = v
	}
}

func (c *Config) validate() error {
	if c.ListenAddr == "" {
		return errors.New("listen_addr cannot be empty")
	}
	if c.TLSEnabled && (c.TLSCertFile == "" || c.TLSKeyFile == "") {
		return errors.New("tls_cert_file and tls_key_file must be set when tls_enabled=true")
	}
	if c.SessionTTLSeconds <= 0 || c.SessionMaxAgeSeconds < c.SessionTTLSeconds {
		return errors.New("invalid session_ttl_seconds / session_max_age_seconds")
	}
	if c.AuthChallengeTTLSeconds <= 0 {
		return errors.New("auth_challenge_ttl_seconds must be > 0")
	}
	if c.MaxMessageBytes < 1024 || c.MaxLayersPerDrawing <= 0 || c.MaxTexelsPerDrawing <= 0 {
		return errors.New("invalid message or drawing size limits")
	}
	if c.MaxDrawingsPerPlayer <= 0 || c.MaxTexelsPerPlayer <= 0 || c.MaxLayersPerFace <= 0 {
		return errors.New("invalid per-player or per-surface limits")
	}
	if c.MinTexelResolution <= 0 || c.MaxTexelResolution < c.MinTexelResolution {
		return errors.New("invalid min_texel_resolution / max_texel_resolution")
	}
	if c.MaxSubscribeRadiusChunks <= 0 {
		return errors.New("max_subscribe_radius_chunks must be > 0")
	}
	if c.MaxSnapshotsPerMessage <= 0 {
		return errors.New("max_snapshots_per_message must be > 0")
	}
	if c.MaxFingerprintsPerMsg <= 0 || c.MaxFingerprintsPerMsg > 65535 {
		return errors.New("max_fingerprints_per_msg must be between 1 and 65535")
	}
	return nil
}

func writeJSONAtomic(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	data = append(data, '\n')
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".tmp-*.json")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	defer func() { _ = os.Remove(tmpPath) }()
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpPath, path)
}
