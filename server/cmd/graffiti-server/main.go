package main

import (
	"context"
	"crypto/tls"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/coder/websocket"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/console"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/relay"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

// version is injected at build time via -ldflags="-X main.version=...".
var version = "dev"

func main() {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "--version", "-version", "version":
			fmt.Println(version)
			return
		case "ctl":
			os.Exit(runCtl(os.Args[2:]))
		case "healthcheck":
			os.Exit(runHealthcheck(os.Args[2:]))
		case "resubmit":
			os.Exit(runResubmit(os.Args[2:]))
		case "serve":
			os.Exit(runServer(os.Args[2:]))
		}
	}
	os.Exit(runServer(os.Args[1:]))
}

func runCtl(args []string) int {
	fs := flag.NewFlagSet("ctl", flag.ContinueOnError)
	configPath := fs.String("config", "", "path to config.json")
	socketPath := fs.String("socket", "", "path to control Unix socket")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	sock := *socketPath
	if sock == "" {
		cfg, err := config.LoadReadOnly(*configPath)
		if err != nil {
			fmt.Fprintf(os.Stderr, "Failed to load config: %v\n", err)
			return 1
		}
		sock = cfg.ControlSocketPath
	}

	out, err := console.SendControlCommand(sock, fs.Args())
	if err != nil {
		fmt.Fprintf(os.Stderr, "Error: %v\n", err)
		return 1
	}
	if out != "" {
		fmt.Println(out)
	}
	return 0
}

func runResubmit(args []string) int {
	fs := flag.NewFlagSet("resubmit", flag.ContinueOnError)
	configPath := fs.String("config", "", "path to config.json")
	socketPath := fs.String("socket", "", "path to control Unix socket")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	cfg, err := config.LoadOrCreate(*configPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "Failed to load config: %v\n", err)
		return 1
	}
	sock := *socketPath
	if sock == "" {
		sock = cfg.ControlSocketPath
	}
	if out, err := console.SendControlCommand(sock, []string{"relay", "resubmit"}); err == nil {
		if out != "" {
			fmt.Println(out)
		}
		return 0
	}

	identity, err := e2e.LoadOrCreateIdentity(cfg.NodeKeyPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "Failed to load node identity: %v\n", err)
		return 1
	}
	log := logging.NewLogger(cfg.LogLevel)
	nc := relay.NewNodeClient(cfg, *configPath, identity, log, nil, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	out, err := nc.SubmitOrUpdate(ctx, true)
	if err != nil {
		fmt.Fprintf(os.Stderr, "Resubmit failed: %v\n", err)
		return 1
	}
	fmt.Println(out)
	return 0
}

func runHealthcheck(args []string) int {
	fs := flag.NewFlagSet("healthcheck", flag.ContinueOnError)
	configPath := fs.String("config", "", "path to config.json")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	cfg, err := config.LoadReadOnly(*configPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "healthcheck config error: %v\n", err)
		return 1
	}

	transport := &http.Transport{}
	if cfg.TLSEnabled {
		transport.TLSClientConfig = &tls.Config{InsecureSkipVerify: true} // Local loopback healthcheck.
	}

	client := &http.Client{
		Timeout:   3 * time.Second,
		Transport: transport,
	}
	resp, err := client.Get(healthcheckURL(cfg.ListenAddr, cfg.TLSEnabled))
	if err != nil {
		fmt.Fprintf(os.Stderr, "healthcheck failed: %v\n", err)
		return 1
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		fmt.Fprintf(os.Stderr, "healthcheck status: %d\n", resp.StatusCode)
		return 1
	}
	return 0
}

func runServer(args []string) int {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	configPath := fs.String("config", "", "path to config.json")
	modeFlag := fs.String("mode", "", "server mode: node, relay, or standalone")
	resubmitFlag := fs.Bool("resubmit", false, "submit updated node registration from config.json on startup")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	trimmedMode := strings.ToLower(strings.TrimSpace(*modeFlag))
	if trimmedMode != "" {
		switch trimmedMode {
		case config.ModeNode, config.ModeRelay, config.ModeStandalone:
		default:
			fmt.Fprintf(os.Stderr, "Invalid --mode %q (expected node, relay, or standalone)\n", trimmedMode)
			return 2
		}
	}

	cfg, err := config.LoadOrCreateWithOptions(*configPath, config.LoadOptions{
		ModeOverride:  trimmedMode,
		CreateMissing: true,
	})
	if err != nil {
		fmt.Fprintf(os.Stderr, "Failed to initialize configuration: %v\n", err)
		return 1
	}

	log := logging.NewLogger(cfg.LogLevel)
	log.Info("starting graffiti-server",
		"version", version,
		"mode", cfg.Mode,
		"listen", cfg.ListenAddr,
		"data_dir", cfg.DataDir,
		"log_level", cfg.LogLevel,
	)

	if cfg.RconEnabled && cfg.RconPassword != "" && runtime.GOOS != "windows" {
		resolvedCfgPath := config.ResolveConfigPath(*configPath)
		if info, statErr := os.Stat(resolvedCfgPath); statErr == nil && (info.Mode().Perm()&0o077) != 0 {
			log.Warn("config file containing rcon_password has permissive POSIX permissions; consider chmod 600",
				"path", resolvedCfgPath,
				"mode", fmt.Sprintf("%04o", info.Mode().Perm()),
			)
		}
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()

	if cfg.Mode == config.ModeRelay {
		return runRelayMode(ctx, stop, cfg, log)
	}
	return runNodeOrStandaloneMode(ctx, stop, cfg, *configPath, *resubmitFlag, log)
}

func runRelayMode(ctx context.Context, stop context.CancelFunc, cfg *config.Config, log *slog.Logger) int {
	relayStore, err := relay.OpenStore(ctx, cfg.RelayDBPath)
	if err != nil {
		log.Error("failed to open relay database", "err", err)
		return 1
	}

	relaySrv := relay.NewServer(cfg, log, relayStore)
	if err := relaySrv.Start(); err != nil {
		log.Error("failed to start relay server", "err", err)
		_ = relayStore.Close()
		return 1
	}

	exec := console.NewExecutor(nil, nil, nil, nil, nil, nil, stop)
	exec.SetRelayBackend(relayStore, relaySrv)
	exec.SetDataDir(cfg.DataDir)

	return serveConsoleAndWait(ctx, cfg, exec, log, func() {
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		if err := relaySrv.Shutdown(shutdownCtx); err != nil {
			log.Warn("error shutting down relay server", "err", err)
		}
		cancel()
		if err := relayStore.Close(); err != nil {
			log.Error("error closing relay database", "err", err)
		}
	})
}

func runNodeOrStandaloneMode(
	ctx context.Context,
	stop context.CancelFunc,
	cfg *config.Config,
	configPath string,
	resubmitOnStart bool,
	log *slog.Logger,
) int {
	store, err := storage.Open(ctx, cfg.DBPath)
	if err != nil {
		log.Error("failed to open database", "err", err)
		return 1
	}

	whitelist, err := auth.NewWhitelistStore(cfg.WhitelistPath)
	if err != nil {
		log.Error("failed to load whitelist", "err", err)
		_ = store.Close()
		return 1
	}

	admins, err := auth.NewAdminStore(cfg.AdminsPath)
	if err != nil {
		log.Error("failed to load admins", "err", err)
		_ = store.Close()
		return 1
	}

	mirrorsStore, err := mirrors.NewStore(cfg.MirrorsPath)
	if err != nil {
		log.Error("failed to load mirrors", "err", err)
		_ = store.Close()
		return 1
	}

	identity, err := e2e.LoadOrCreateIdentity(cfg.NodeKeyPath)
	if err != nil {
		log.Error("failed to load node identity", "err", err)
		_ = store.Close()
		return 1
	}
	log.Info("node E2E identity ready", "node_id", identity.NodeID)

	sessions := auth.NewSessionStore(
		time.Duration(cfg.SessionTTLSeconds)*time.Second,
		time.Duration(cfg.SessionMaxAgeSeconds)*time.Second,
	)
	mojangClient := mojang.NewClient(
		cfg.MojangSessionBaseURL,
		cfg.MojangAPIBaseURL,
		time.Duration(cfg.MojangCacheTTLSeconds)*time.Second,
	)

	hub := ws.NewHub(cfg, log, store, whitelist, admins, sessions, mirrorsStore, mojangClient)
	hub.SetIdentity(identity)
	hubStarted := true
	if err := hub.Start(); err != nil {
		if cfg.Mode == config.ModeNode {
			hubStarted = false
			log.Warn("local HTTP healthcheck port unavailable; continuing without local HTTP listener in node mode",
				"addr", cfg.ListenAddr, "err", err)
		} else {
			log.Error("failed to start HTTP/WebSocket server", "err", err)
			_ = store.Close()
			return 1
		}
	}

	exec := console.NewExecutor(whitelist, admins, mirrorsStore, store, mojangClient, hub, stop)
	exec.SetDataDir(cfg.DataDir)

	var bgWG sync.WaitGroup
	if cfg.DeletedRetentionDays > 0 {
		retentionMs := int64(cfg.DeletedRetentionDays) * 24 * 3600 * 1000
		if n, pErr := store.PurgeExpiredDeletedDrawings(ctx, retentionMs); pErr != nil {
			log.Warn("initial deleted drawing purge failed", "err", pErr)
		} else if n > 0 {
			log.Info("purged expired deleted drawings on startup", "count", n)
		}
		bgWG.Add(1)
		go func() {
			defer bgWG.Done()
			ticker := time.NewTicker(10 * time.Minute)
			defer ticker.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					if n, pErr := store.PurgeExpiredDeletedDrawings(ctx, retentionMs); pErr != nil {
						log.Warn("periodic deleted drawing purge failed", "err", pErr)
					} else if n > 0 {
						log.Info("purged expired deleted drawings", "count", n)
					}
				}
			}
		}()
	}

	if cfg.Mode == config.ModeNode {
		nc := relay.NewNodeClient(
			cfg,
			configPath,
			identity,
			log,
			func(sCtx context.Context, vs *relay.VirtualStream) {
				hub.ServeStream(sCtx, &virtualStreamConn{vs: vs}, vs.ClientAddr)
			},
			func(meta relay.NodeMetadataUpdate) {
				hub.SetNodeMetadata(meta.Code, meta.NodeName, meta.MaxClients)
			},
		)
		initMeta := nc.SnapshotMeta()
		hub.SetNodeMetadata(initMeta.Code, initMeta.NodeName, initMeta.MaxClients)
		exec.SetNodeClient(nc)

		if resubmitOnStart {
			rCtx, rCancel := context.WithTimeout(ctx, 20*time.Second)
			msg, rErr := nc.SubmitOrUpdate(rCtx, true)
			rCancel()
			if rErr != nil {
				log.Warn("startup --resubmit failed", "err", rErr)
			} else {
				log.Info("startup --resubmit result", "message", msg)
			}
		}
		bgWG.Add(1)
		go func() {
			defer bgWG.Done()
			nc.Run(ctx)
		}()
	}

	return serveConsoleAndWait(ctx, cfg, exec, log, func() {
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		if err := hub.Shutdown(shutdownCtx); err != nil {
			log.Warn("error shutting down WebSocket server", "err", err)
		}
		cancel()
		bgWaitDone := make(chan struct{})
		go func() {
			bgWG.Wait()
			close(bgWaitDone)
		}()
		select {
		case <-bgWaitDone:
		case <-time.After(10 * time.Second):
			log.Warn("timed out waiting for background node/purge goroutines during shutdown")
		}
		if !hubStarted {
			log.Debug("hub HTTP listener was inactive during shutdown; active relay streams drained")
		}
		if err := store.Close(); err != nil {
			log.Error("error closing database", "err", err)
		}
	})
}

func serveConsoleAndWait(
	ctx context.Context,
	cfg *config.Config,
	exec *console.Executor,
	log *slog.Logger,
	cleanup func(),
) int {
	ctlSrv, err := console.StartControlServer(ctx, cfg.ControlSocketPath, exec, log)
	if err != nil {
		if runtime.GOOS == "windows" {
			log.Warn("Unix control socket unavailable on Windows; use terminal stdin or RCON instead", "err", err)
		} else {
			log.Error("failed to start control socket", "err", err)
			cleanup()
			return 1
		}
	}

	var rconSrv *console.RconServer
	if cfg.RconEnabled {
		rconSrv, err = console.StartRconServer(ctx, cfg.RconListenAddr, cfg.RconPassword, cfg.RconAllowRemote, exec, log)
		if err != nil {
			log.Error("failed to start RCON server", "err", err)
			if ctlSrv != nil {
				ctlSrv.Close()
			}
			cleanup()
			return 1
		}
	}

	console.StartStdin(ctx, exec, log)

	<-ctx.Done()
	log.Info("shutdown signal received, flushing data and closing connections...")

	if rconSrv != nil {
		rconSrv.Close()
	}
	if ctlSrv != nil {
		ctlSrv.Close()
	}
	cleanup()
	log.Info("server stopped cleanly")
	return 0
}

type virtualStreamConn struct {
	vs *relay.VirtualStream
}

func (a *virtualStreamConn) ReadFrame(ctx context.Context) ([]byte, error) {
	return a.vs.ReadFrame(ctx)
}

func (a *virtualStreamConn) WriteFrame(ctx context.Context, data []byte) error {
	return a.vs.WriteFrame(ctx, data)
}

func (a *virtualStreamConn) Close(code websocket.StatusCode, reason string) error {
	return a.vs.Close(uint16(code), reason)
}

func (a *virtualStreamConn) CloseNow() error {
	return a.vs.Close(uint16(websocket.StatusGoingAway), "closed")
}

func healthcheckURL(listenAddr string, tlsEnabled bool) string {
	scheme := "http"
	if tlsEnabled {
		scheme = "https"
	}
	host, port, err := net.SplitHostPort(strings.TrimSpace(listenAddr))
	if err != nil || strings.TrimSpace(port) == "" {
		port = "8080"
		host = "127.0.0.1"
	} else {
		cleanHost := strings.TrimPrefix(strings.TrimSuffix(strings.TrimSpace(host), "]"), "[")
		if cleanHost == "" || cleanHost == "0.0.0.0" {
			host = "127.0.0.1"
		} else if cleanHost == "::" {
			host = "::1"
		} else if addr, pErr := netip.ParseAddr(cleanHost); pErr == nil && addr.IsUnspecified() {
			if addr.Unmap().Is6() {
				host = "::1"
			} else {
				host = "127.0.0.1"
			}
		} else {
			host = cleanHost
		}
	}
	return fmt.Sprintf("%s://%s/healthz", scheme, net.JoinHostPort(host, port))
}
