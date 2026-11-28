package main

import (
	"context"
	"crypto/tls"
	"flag"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/config"
	"graffiti-server/internal/console"
	"graffiti-server/internal/logging"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

func main() {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "ctl":
			os.Exit(runCtl(os.Args[2:]))
		case "healthcheck":
			os.Exit(runHealthcheck(os.Args[2:]))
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
		cfg, err := config.LoadOrCreate(*configPath)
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

func runHealthcheck(args []string) int {
	fs := flag.NewFlagSet("healthcheck", flag.ContinueOnError)
	configPath := fs.String("config", "", "path to config.json")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	cfg, err := config.LoadOrCreate(*configPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "healthcheck config error: %v\n", err)
		return 1
	}

	_, port, err := net.SplitHostPort(cfg.ListenAddr)
	if err != nil {
		port = "8080"
	}
	scheme := "http"
	transport := &http.Transport{}
	if cfg.TLSEnabled {
		scheme = "https"
		transport.TLSClientConfig = &tls.Config{InsecureSkipVerify: true} // Local loopback healthcheck.
	}

	client := &http.Client{
		Timeout:   3 * time.Second,
		Transport: transport,
	}
	resp, err := client.Get(fmt.Sprintf("%s://127.0.0.1:%s/healthz", scheme, port))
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
	if err := fs.Parse(args); err != nil {
		return 2
	}

	cfg, err := config.LoadOrCreate(*configPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "Failed to initialize configuration: %v\n", err)
		return 1
	}

	log := logging.NewLogger(cfg.LogLevel)
	log.Info("starting graffiti-server",
		"listen", cfg.ListenAddr,
		"data_dir", cfg.DataDir,
		"log_level", cfg.LogLevel,
	)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()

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
	if err := hub.Start(); err != nil {
		log.Error("failed to start WebSocket server", "err", err)
		_ = store.Close()
		return 1
	}

	exec := console.NewExecutor(whitelist, admins, mirrorsStore, store, mojangClient, hub, stop)
	ctlSrv, err := console.StartControlServer(ctx, cfg.ControlSocketPath, exec, log)
	if err != nil {
		log.Error("failed to start control socket", "err", err)
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = hub.Shutdown(shutdownCtx)
		cancel()
		_ = store.Close()
		return 1
	}

	console.StartStdin(ctx, exec, log)

	<-ctx.Done()
	log.Info("shutdown signal received, flushing data and closing connections...")

	ctlSrv.Close()

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	if err := hub.Shutdown(shutdownCtx); err != nil {
		log.Warn("error shutting down WebSocket server", "err", err)
	}
	cancel()

	if err := store.Close(); err != nil {
		log.Error("error closing database", "err", err)
		return 1
	}

	log.Info("server stopped cleanly")
	return 0
}
