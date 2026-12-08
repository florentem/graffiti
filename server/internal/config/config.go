package config

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"unicode"

	"graffiti-server/internal/e2e"
)

// CurrentConfigVersion задаёт актуальную версию формата config.json для автоматической миграции.
const CurrentConfigVersion = 5

// Режимы работы единого бинарника graffiti-server.
const (
	ModeNode       = "node"
	ModeRelay      = "relay"
	ModeStandalone = "standalone"
)

// DefaultRelayURL задаёт адрес центрального релея Graffiti по умолчанию.
const DefaultRelayURL = "wss://grfft.mooo.com:8443"

// NodeRegistration содержит анкету узла для первичной заявки и обновлений на релее.
type NodeRegistration struct {
	NodeName string `json:"node_name"`
	Contact  string `json:"contact"`
	Purpose  string `json:"purpose"`
	Audience string `json:"audience"`
}

// Config содержит все настройки Go-сервера граффити.
type Config struct {
	ConfigVersion                int              `json:"config_version"`
	Mode                         string           `json:"mode"`
	ListenAddr                   string           `json:"listen_addr"`
	TLSEnabled                   bool             `json:"tls_enabled"`
	TLSCertFile                  string           `json:"tls_cert_file"`
	TLSKeyFile                   string           `json:"tls_key_file"`
	DataDir                      string           `json:"data_dir,omitempty"`
	DBPath                       string           `json:"db_path,omitempty"`
	RelayDBPath                  string           `json:"relay_db_path,omitempty"`
	NodeKeyPath                  string           `json:"node_key_path,omitempty"`
	NodeStatePath                string           `json:"node_state_path,omitempty"`
	WhitelistPath                string           `json:"whitelist_path,omitempty"`
	AdminsPath                   string           `json:"admins_path,omitempty"`
	MirrorsPath                  string           `json:"mirrors_path,omitempty"`
	ControlSocketPath            string           `json:"control_socket_path,omitempty"`
	LogLevel                     string           `json:"log_level"`
	RelayURL                     string           `json:"relay_url"`
	Registration                 NodeRegistration `json:"registration"`
	RelayDefaultMaxClients       int              `json:"relay_default_max_clients"`
	RelayMaxPendingNodes         int              `json:"relay_max_pending_nodes"`
	RelayMaxTotalClients         int              `json:"relay_max_total_clients"`
	RelayMaxClientsPerIP         int              `json:"relay_max_clients_per_ip"`
	RelayMaxClientsPerNodePerIP  int              `json:"relay_max_clients_per_node_per_ip"`
	RelaySubmitCooldownSeconds   int              `json:"relay_submit_cooldown_seconds"`
	RelayPollIntervalSeconds     int              `json:"relay_poll_interval_seconds"`
	RelayForwardRealIP           bool             `json:"relay_forward_real_ip"`
	RelayPublicHost              string           `json:"relay_public_host,omitempty"`
	RelayTarget                  string           `json:"relay_target,omitempty"`
	TrustedProxies               []string         `json:"trusted_proxies"`
	MaxPreAuthConns              int              `json:"max_pre_auth_conns"`
	RconEnabled                  bool             `json:"rcon_enabled"`
	RconListenAddr               string           `json:"rcon_listen_addr"`
	RconPassword                 string           `json:"rcon_password"`
	RconAllowRemote              bool             `json:"rcon_allow_remote"`
	SessionTTLSeconds            int              `json:"session_ttl_seconds"`
	SessionMaxAgeSeconds         int              `json:"session_max_age_seconds"`
	AuthChallengeTTLSeconds      int              `json:"auth_challenge_ttl_seconds"`
	MojangSessionBaseURL         string           `json:"mojang_session_base_url"`
	MojangAPIBaseURL             string           `json:"mojang_api_base_url"`
	MojangCacheTTLSeconds        int              `json:"mojang_cache_ttl_seconds"`
	MaxMessageBytes              int64            `json:"max_message_bytes"`
	MaxLayersPerDrawing          int              `json:"max_layers_per_drawing"`
	MaxTexelsPerDrawing          int              `json:"max_texels_per_drawing"`
	MaxDrawingsPerPlayer         int              `json:"max_drawings_per_player"`
	MaxTexelsPerPlayer           int64            `json:"max_texels_per_player"`
	MaxBytesPerPlayer            int64            `json:"max_bytes_per_player"`
	MaxDeletedDrawingsPerPlayer  int              `json:"max_deleted_drawings_per_player"`
	MaxDeletedBytesPerPlayer     int64            `json:"max_deleted_bytes_per_player"`
	DeletedRetentionDays         int              `json:"deleted_retention_days"`
	MaxLayersPerFace             int              `json:"max_layers_per_face"`
	MaxLayersPerBlock            int              `json:"max_layers_per_block"`
	MinTexelResolution           int              `json:"min_texel_resolution"`
	MaxTexelResolution           int              `json:"max_texel_resolution"`
	MaxSubscribeRadiusChunks     int              `json:"max_subscribe_radius_chunks"`
	MaxSnapshotsPerMessage       int              `json:"max_snapshots_per_message"`
	MaxSnapshotBytesPerSubscribe int64            `json:"max_snapshot_bytes_per_subscribe"`
	MaxFingerprintsPerMsg        int              `json:"max_fingerprints_per_msg"`
	FingerprintMatchThreshold    int              `json:"fingerprint_match_threshold"`
	FingerprintMismatchThreshold int              `json:"fingerprint_mismatch_threshold"`
	FingerprintConsensusPlayers  int              `json:"fingerprint_consensus_players"`
	MaxBackendsPerServer         int              `json:"max_backends_per_server"`
	WorldContextRatePerMin       int              `json:"world_context_rate_per_min"`
	WorldContextBurst            int              `json:"world_context_burst"`
	CreateRatePerMin             int              `json:"create_rate_per_min"`
	CreateBurst                  int              `json:"create_burst"`
	FingerprintRatePerMin        int              `json:"fingerprint_rate_per_min"`
	FingerprintBurst             int              `json:"fingerprint_burst"`
}

// Default возвращает конфигурацию по умолчанию со щедрыми лимитами (см. README).
func Default() Config {
	return Config{
		ConfigVersion:                CurrentConfigVersion,
		Mode:                         ModeNode,
		ListenAddr:                   "127.0.0.1:8080",
		TLSEnabled:                   false,
		DataDir:                      "./data",
		LogLevel:                     "info",
		RelayURL:                     DefaultRelayURL,
		RelayDefaultMaxClients:       64,
		RelayMaxPendingNodes:         100,
		RelayMaxTotalClients:         512,
		RelayMaxClientsPerIP:         16,
		RelayMaxClientsPerNodePerIP:  4,
		RelaySubmitCooldownSeconds:   300,
		RelayPollIntervalSeconds:     30,
		RelayForwardRealIP:           false,
		TrustedProxies:               e2e.DefaultTrustedProxies(),
		MaxPreAuthConns:              32,
		RconEnabled:                  false,
		RconListenAddr:               "127.0.0.1:25575",
		RconPassword:                 "",
		RconAllowRemote:              false,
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
		MaxBytesPerPlayer:            32 * 1024 * 1024,
		MaxDeletedDrawingsPerPlayer:  50,
		MaxDeletedBytesPerPlayer:     16 * 1024 * 1024,
		DeletedRetentionDays:         14,
		MaxLayersPerFace:             8,
		MaxLayersPerBlock:            24,
		MinTexelResolution:           1,
		MaxTexelResolution:           64,
		MaxSubscribeRadiusChunks:     64,
		MaxSnapshotsPerMessage:       512,
		MaxSnapshotBytesPerSubscribe: 16 * 1024 * 1024,
		MaxFingerprintsPerMsg:        64,
		FingerprintMatchThreshold:    10,
		FingerprintMismatchThreshold: 100,
		FingerprintConsensusPlayers:  2,
		MaxBackendsPerServer:         64,
		WorldContextRatePerMin:       30,
		WorldContextBurst:            5,
		CreateRatePerMin:             12,
		CreateBurst:                  3,
		FingerprintRatePerMin:        120,
		FingerprintBurst:             24,
	}
}

// LoadOptions configures how config.json is loaded or created.
type LoadOptions struct {
	ModeOverride  string
	CreateMissing bool
}

// ResolveConfigPath determines the effective path to config.json using explicit path,
// GRAFFITI_CONFIG_PATH, GRAFFITI_DATA_DIR, or "./data/config.json".
func ResolveConfigPath(configPath string) string {
	dataDir := "./data"
	if envDataDir := strings.TrimSpace(os.Getenv("GRAFFITI_DATA_DIR")); envDataDir != "" {
		dataDir = envDataDir
	} else if configPath != "" {
		dataDir = filepath.Dir(configPath)
	}
	if configPath != "" {
		return configPath
	}
	if envPath := strings.TrimSpace(os.Getenv("GRAFFITI_CONFIG_PATH")); envPath != "" {
		return envPath
	}
	return filepath.Join(dataDir, "config.json")
}

// LoadReadOnly loads config.json without creating a new file when missing.
func LoadReadOnly(configPath string) (*Config, error) {
	return LoadOrCreateWithOptions(configPath, LoadOptions{CreateMissing: false})
}

// LoadOrCreate загружает конфигурацию из файла или создаёт файл со значениями по умолчанию,
// затем применяет переопределения из переменных окружения.
func LoadOrCreate(configPath string) (*Config, error) {
	return LoadOrCreateWithOptions(configPath, LoadOptions{CreateMissing: true})
}

// LoadOrCreateWithOptions loads config.json (optionally creating a clean starter file if missing),
// applies environment overrides and ModeOverride, fills derived in-memory paths, and validates bounds.
func LoadOrCreateWithOptions(configPath string, opts LoadOptions) (*Config, error) {
	cfg := Default()
	dataDirHint := ""
	if envDataDir := strings.TrimSpace(os.Getenv("GRAFFITI_DATA_DIR")); envDataDir != "" {
		dataDirHint = envDataDir
	} else if configPath != "" {
		dataDirHint = filepath.Dir(configPath)
	}
	resolvedPath := ResolveConfigPath(configPath)

	listenSetInFile := false
	raw, err := os.ReadFile(resolvedPath)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) || !opts.CreateMissing {
			return nil, fmt.Errorf("read %s: %w", resolvedPath, err)
		}
		if err := os.MkdirAll(filepath.Dir(resolvedPath), 0o700); err != nil {
			return nil, fmt.Errorf("create config directory: %w", err)
		}
		// Keep derived paths unset in the starter config.json so GRAFFITI_DATA_DIR changes remain dynamic.
		starter := Default()
		starter.DataDir = ""
		if envMode := strings.TrimSpace(os.Getenv("GRAFFITI_MODE")); envMode != "" {
			starter.Mode = strings.ToLower(envMode)
		}
		if trimmedMode := strings.ToLower(strings.TrimSpace(opts.ModeOverride)); trimmedMode != "" {
			starter.Mode = trimmedMode
		}
		if strings.EqualFold(starter.Mode, ModeRelay) {
			starter.ListenAddr = "0.0.0.0:8080"
		}
		if err := writeJSONAtomic(resolvedPath, &starter); err != nil {
			return nil, fmt.Errorf("write default %s: %w", resolvedPath, err)
		}
		cfg = starter
	} else {
		raw = bytes.TrimPrefix(raw, []byte{0xEF, 0xBB, 0xBF})
		var rawFields map[string]json.RawMessage
		if uErr := json.Unmarshal(raw, &rawFields); uErr == nil {
			if val, exists := rawFields["listen_addr"]; exists && len(bytes.TrimSpace(val)) > 0 && string(bytes.TrimSpace(val)) != `""` && string(bytes.TrimSpace(val)) != "null" {
				listenSetInFile = true
			}
		}
		cfg.ConfigVersion = 0
		if err := json.Unmarshal(raw, &cfg); err != nil {
			return nil, fmt.Errorf("parse %s: %w", resolvedPath, err)
		}
		if cfg.migrateIfNeeded() {
			if err := writeJSONAtomic(resolvedPath, &cfg); err != nil {
				return nil, fmt.Errorf("write migrated %s: %w", resolvedPath, err)
			}
		}
	}

	if cfg.DataDir == "" && dataDirHint != "" {
		cfg.DataDir = dataDirHint
	}
	cfg.applyEnv()
	if trimmedMode := strings.ToLower(strings.TrimSpace(opts.ModeOverride)); trimmedMode != "" {
		cfg.Mode = trimmedMode
	}
	listenSetInEnv := strings.TrimSpace(os.Getenv("GRAFFITI_LISTEN_ADDR")) != ""
	if !listenSetInFile && !listenSetInEnv {
		if strings.EqualFold(strings.TrimSpace(cfg.Mode), ModeRelay) {
			cfg.ListenAddr = "0.0.0.0:8080"
		} else {
			cfg.ListenAddr = "127.0.0.1:8080"
		}
	}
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
	if c.ConfigVersion < 2 {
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
	}
	// Миграция к v3 (архитектура relay/node + RCON).
	def := Default()
	if strings.TrimSpace(c.Mode) == "" {
		c.Mode = def.Mode
	}
	if strings.TrimSpace(c.RelayURL) == "" {
		c.RelayURL = def.RelayURL
	}
	if c.RelayDefaultMaxClients <= 0 {
		c.RelayDefaultMaxClients = def.RelayDefaultMaxClients
	}
	if c.RelayMaxPendingNodes <= 0 {
		c.RelayMaxPendingNodes = def.RelayMaxPendingNodes
	}
	if c.RelayMaxTotalClients <= 0 {
		c.RelayMaxTotalClients = def.RelayMaxTotalClients
	}
	if c.RelayMaxClientsPerIP <= 0 {
		c.RelayMaxClientsPerIP = def.RelayMaxClientsPerIP
	}
	if c.RelaySubmitCooldownSeconds < 0 {
		c.RelaySubmitCooldownSeconds = def.RelaySubmitCooldownSeconds
	}
	if c.RelayPollIntervalSeconds <= 0 {
		c.RelayPollIntervalSeconds = def.RelayPollIntervalSeconds
	}
	if strings.TrimSpace(c.RconListenAddr) == "" {
		c.RconListenAddr = def.RconListenAddr
	}
	// Миграция к v4 (байтовые квоты, автоочистка корзины, лимит слоёв на блок, кворум отпечатков).
	if c.MaxBytesPerPlayer <= 0 {
		c.MaxBytesPerPlayer = def.MaxBytesPerPlayer
	}
	if c.MaxDeletedDrawingsPerPlayer <= 0 {
		c.MaxDeletedDrawingsPerPlayer = def.MaxDeletedDrawingsPerPlayer
	}
	if c.MaxDeletedBytesPerPlayer <= 0 {
		c.MaxDeletedBytesPerPlayer = def.MaxDeletedBytesPerPlayer
	}
	if c.DeletedRetentionDays <= 0 {
		c.DeletedRetentionDays = def.DeletedRetentionDays
	}
	if c.MaxLayersPerBlock <= 0 {
		c.MaxLayersPerBlock = def.MaxLayersPerBlock
	}
	if c.MaxSnapshotBytesPerSubscribe <= 0 {
		c.MaxSnapshotBytesPerSubscribe = def.MaxSnapshotBytesPerSubscribe
	}
	if c.FingerprintConsensusPlayers <= 0 {
		c.FingerprintConsensusPlayers = def.FingerprintConsensusPlayers
	}
	if c.MaxBackendsPerServer <= 0 {
		c.MaxBackendsPerServer = def.MaxBackendsPerServer
	}
	// Миграция к v5 (доверенные прокси, лимит потоков на узел с одного IP, pre-auth потолок).
	if c.ConfigVersion < 5 && c.TrustedProxies == nil {
		c.TrustedProxies = def.TrustedProxies
	}
	if c.RelayMaxClientsPerNodePerIP <= 0 {
		c.RelayMaxClientsPerNodePerIP = def.RelayMaxClientsPerNodePerIP
	}
	if c.MaxPreAuthConns <= 0 {
		c.MaxPreAuthConns = def.MaxPreAuthConns
	}
	c.ConfigVersion = CurrentConfigVersion
	return true
}

func (c *Config) fillDerivedPaths() {
	if c.DataDir == "" {
		c.DataDir = "./data"
	}
	c.Mode = strings.ToLower(strings.TrimSpace(c.Mode))
	if c.Mode == "" {
		c.Mode = ModeNode
	}
	c.RelayURL = strings.TrimRight(strings.TrimSpace(c.RelayURL), "/")
	if c.RelayURL == "" {
		c.RelayURL = DefaultRelayURL
	}
	if c.DBPath == "" {
		c.DBPath = filepath.Join(c.DataDir, "graffiti.db")
	}
	if c.RelayDBPath == "" {
		c.RelayDBPath = filepath.Join(c.DataDir, "relay.db")
	}
	if c.NodeKeyPath == "" {
		c.NodeKeyPath = filepath.Join(c.DataDir, "node.key")
	}
	if c.NodeStatePath == "" {
		c.NodeStatePath = filepath.Join(c.DataDir, "node_state.json")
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
		c.ControlSocketPath = filepath.Join(c.DataDir, "ctl", "graffiti-ctl.sock")
	}
	if strings.TrimSpace(c.RconListenAddr) == "" {
		c.RconListenAddr = "127.0.0.1:25575"
	}
}

func (c *Config) applyEnv() {
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_MODE")); v != "" {
		c.Mode = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_LISTEN_ADDR")); v != "" {
		c.ListenAddr = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_DATA_DIR")); v != "" {
		c.DataDir = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_DB_PATH")); v != "" {
		c.DBPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_DB_PATH")); v != "" {
		c.RelayDBPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_KEY_PATH")); v != "" {
		c.NodeKeyPath = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_URL")); v != "" {
		c.RelayURL = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_NAME")); v != "" {
		c.Registration.NodeName = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_CONTACT")); v != "" {
		c.Registration.Contact = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_PURPOSE")); v != "" {
		c.Registration.Purpose = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_NODE_AUDIENCE")); v != "" {
		c.Registration.Audience = v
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
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_PUBLIC_HOST")); v != "" {
		c.RelayPublicHost = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_TARGET")); v != "" {
		c.RelayTarget = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_DEFAULT_MAX_CLIENTS")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			c.RelayDefaultMaxClients = n
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_MAX_TOTAL_CLIENTS")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			c.RelayMaxTotalClients = n
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_MAX_CLIENTS_PER_IP")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			c.RelayMaxClientsPerIP = n
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_MAX_CLIENTS_PER_NODE_PER_IP")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			c.RelayMaxClientsPerNodePerIP = n
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RELAY_FORWARD_REAL_IP")); v != "" {
		if b, err := strconv.ParseBool(v); err == nil {
			c.RelayForwardRealIP = b
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_MAX_PRE_AUTH_CONNS")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			c.MaxPreAuthConns = n
		}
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
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RCON_ENABLED")); v != "" {
		if b, err := strconv.ParseBool(v); err == nil {
			c.RconEnabled = b
		}
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RCON_LISTEN_ADDR")); v != "" {
		c.RconListenAddr = v
	}
	if v := os.Getenv("GRAFFITI_RCON_PASSWORD"); v != "" {
		c.RconPassword = v
	}
	if v := strings.TrimSpace(os.Getenv("GRAFFITI_RCON_ALLOW_REMOTE")); v != "" {
		if b, err := strconv.ParseBool(v); err == nil {
			c.RconAllowRemote = b
		}
	}
	if v, ok := os.LookupEnv("GRAFFITI_TRUSTED_PROXIES"); ok {
		trimmed := strings.TrimSpace(v)
		if strings.EqualFold(trimmed, "none") || trimmed == "-" || trimmed == "" {
			c.TrustedProxies = []string{}
		} else {
			parts := strings.Split(trimmed, ",")
			out := make([]string, 0, len(parts))
			for _, p := range parts {
				if tp := strings.TrimSpace(p); tp != "" {
					out = append(out, tp)
				}
			}
			c.TrustedProxies = out
		}
	}
}

func (c *Config) validate() error {
	switch c.Mode {
	case ModeNode, ModeRelay, ModeStandalone:
	default:
		return fmt.Errorf("invalid mode %q (expected node, relay, or standalone)", c.Mode)
	}
	if c.ListenAddr == "" {
		return errors.New("listen_addr cannot be empty")
	}
	if c.TLSEnabled && (c.TLSCertFile == "" || c.TLSKeyFile == "") {
		return errors.New("tls_cert_file and tls_key_file must be set when tls_enabled=true")
	}
	if trimmedTarget := strings.TrimSpace(c.RelayTarget); trimmedTarget != "" {
		if err := validateHostOrURL("relay_target", trimmedTarget); err != nil {
			return err
		}
	}
	if err := validateHTTPBaseURL("mojang_session_base_url", c.MojangSessionBaseURL); err != nil {
		return err
	}
	if err := validateHTTPBaseURL("mojang_api_base_url", c.MojangAPIBaseURL); err != nil {
		return err
	}
	if c.Mode == ModeNode {
		lowerRelay := strings.ToLower(c.RelayURL)
		if !strings.HasPrefix(lowerRelay, "ws://") && !strings.HasPrefix(lowerRelay, "wss://") {
			return errors.New("relay_url must start with ws:// or wss://")
		}
	}
	if c.RelayDefaultMaxClients <= 0 || c.RelayMaxPendingNodes <= 0 || c.RelayMaxTotalClients <= 0 ||
		c.RelayMaxClientsPerIP <= 0 || c.RelayMaxClientsPerNodePerIP <= 0 || c.MaxPreAuthConns <= 0 {
		return errors.New("relay and pre-auth connection limits must be > 0")
	}
	if _, err := e2e.ParseTrustedProxies(c.TrustedProxies); err != nil {
		return err
	}
	if c.RelaySubmitCooldownSeconds < 0 || c.RelayPollIntervalSeconds <= 0 {
		return errors.New("invalid relay cooldown or poll interval")
	}
	if c.RconEnabled {
		if len(strings.TrimSpace(c.RconPassword)) < 8 {
			return errors.New("rcon_password must be at least 8 characters when rcon_enabled=true")
		}
		if !c.RconAllowRemote && !e2e.IsLoopbackHost(c.RconListenAddr) {
			return fmt.Errorf("refusing non-loopback rcon_listen_addr %q without rcon_allow_remote=true", c.RconListenAddr)
		}
	}
	if c.SessionTTLSeconds <= 0 || c.SessionMaxAgeSeconds < c.SessionTTLSeconds {
		return errors.New("invalid session_ttl_seconds / session_max_age_seconds")
	}
	if c.AuthChallengeTTLSeconds <= 0 {
		return errors.New("auth_challenge_ttl_seconds must be > 0")
	}
	if c.MaxMessageBytes < 1024 || c.MaxMessageBytes > 16*1024*1024 || c.MaxLayersPerDrawing <= 0 || c.MaxTexelsPerDrawing <= 0 {
		return errors.New("invalid message or drawing size limits")
	}
	if c.MaxDrawingsPerPlayer <= 0 || c.MaxTexelsPerPlayer <= 0 || c.MaxLayersPerFace <= 0 ||
		c.MaxBytesPerPlayer <= 0 || c.MaxDeletedDrawingsPerPlayer <= 0 || c.MaxDeletedBytesPerPlayer <= 0 ||
		c.DeletedRetentionDays <= 0 || c.MaxLayersPerBlock <= 0 {
		return errors.New("invalid per-player or per-surface limits")
	}
	if c.MinTexelResolution <= 0 || c.MaxTexelResolution < c.MinTexelResolution {
		return errors.New("invalid min_texel_resolution / max_texel_resolution")
	}
	if c.MaxSubscribeRadiusChunks <= 0 {
		return errors.New("max_subscribe_radius_chunks must be > 0")
	}
	if c.MaxSnapshotsPerMessage <= 0 || c.MaxSnapshotBytesPerSubscribe <= 0 {
		return errors.New("max_snapshots_per_message and max_snapshot_bytes_per_subscribe must be > 0")
	}
	if c.MaxFingerprintsPerMsg <= 0 || c.MaxFingerprintsPerMsg > 65535 {
		return errors.New("max_fingerprints_per_msg must be between 1 and 65535")
	}
	if c.FingerprintConsensusPlayers <= 0 || c.MaxBackendsPerServer <= 0 {
		return errors.New("fingerprint_consensus_players and max_backends_per_server must be > 0")
	}
	return nil
}

func validateHTTPBaseURL(name, raw string) error {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return fmt.Errorf("%s cannot be empty", name)
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return fmt.Errorf("invalid %s %q: %w", name, raw, err)
	}
	scheme := strings.ToLower(strings.TrimSpace(u.Scheme))
	if (scheme != "http" && scheme != "https") || strings.TrimSpace(u.Host) == "" {
		return fmt.Errorf("%s must be an http:// or https:// URL with a host", name)
	}
	return nil
}

func validateHostOrURL(name, raw string) error {
	if strings.IndexFunc(raw, func(r rune) bool { return unicode.IsControl(r) || unicode.IsSpace(r) }) >= 0 {
		return fmt.Errorf("%s cannot contain whitespace or control characters", name)
	}
	if strings.Contains(raw, "://") {
		u, err := url.Parse(raw)
		if err != nil || strings.TrimSpace(u.Host) == "" {
			return fmt.Errorf("invalid %s URL %q", name, raw)
		}
		switch strings.ToLower(u.Scheme) {
		case "ws", "wss", "http", "https":
			return nil
		default:
			return fmt.Errorf("unsupported %s scheme %q", name, u.Scheme)
		}
	}
	if strings.ContainsAny(raw, "/?#") {
		return fmt.Errorf("%s host cannot contain path or query separators", name)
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
	if err := tmp.Chmod(0o600); err != nil {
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
