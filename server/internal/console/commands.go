package console

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"graffiti-server/internal/auth"
	"graffiti-server/internal/e2e"
	"graffiti-server/internal/mirrors"
	"graffiti-server/internal/mojang"
	"graffiti-server/internal/relay"
	"graffiti-server/internal/storage"
	"graffiti-server/internal/ws"
)

// Executor выполняет консольные команды сервера (через stdin, RCON и ctl-сокет).
type Executor struct {
	whitelist  *auth.WhitelistStore
	admins     *auth.AdminStore
	mirrors    *mirrors.Store
	store      *storage.Store
	mojang     *mojang.Client
	hub        *ws.Hub
	relayStore *relay.Store
	relaySrv   *relay.Server
	nodeClient *relay.NodeClient
	dataDir    string
	stopFn     func()
}

// NewExecutor создаёт единый обработчик административных команд для узла/автономного режима.
func NewExecutor(
	whitelist *auth.WhitelistStore,
	admins *auth.AdminStore,
	mirrorsStore *mirrors.Store,
	store *storage.Store,
	mojangClient *mojang.Client,
	hub *ws.Hub,
	stopFn func(),
) *Executor {
	return &Executor{
		whitelist: whitelist,
		admins:    admins,
		mirrors:   mirrorsStore,
		store:     store,
		mojang:    mojangClient,
		hub:       hub,
		stopFn:    stopFn,
	}
}

// SetRelayBackend подключает управление очередью и списком узлов в --mode=relay.
func (e *Executor) SetRelayBackend(store *relay.Store, srv *relay.Server) {
	e.relayStore = store
	e.relaySrv = srv
}

// SetNodeClient подключает команды управления релеем в --mode=node.
func (e *Executor) SetNodeClient(nc *relay.NodeClient) {
	e.nodeClient = nc
}

// SetDataDir задаёт каталог данных сервера для размещения снимков по умолчанию командой backup.
func (e *Executor) SetDataDir(dir string) {
	e.dataDir = strings.TrimSpace(dir)
}

// Execute разбирает и выполняет одну команду, возвращая текст ответа для пользователя.
func (e *Executor) Execute(ctx context.Context, args []string) (string, error) {
	if len(args) == 0 {
		return "", nil
	}

	switch strings.ToLower(args[0]) {
	case "help", "?":
		return e.helpText(), nil
	case "stop", "quit", "exit":
		if e.stopFn != nil {
			go e.stopFn()
		}
		return "Graceful server shutdown initiated...", nil
	case "node":
		return e.execNode(ctx, args[1:])
	case "relay":
		return e.execRelayClient(ctx, args[1:])
	case "whitelist":
		if e.whitelist == nil {
			return "", errors.New("whitelist commands are unavailable in --mode=relay")
		}
		return e.execWhitelist(ctx, args[1:])
	case "admin":
		if e.admins == nil {
			return "", errors.New("admin commands are unavailable in --mode=relay")
		}
		return e.execAdmin(ctx, args[1:])
	case "mirror":
		if e.mirrors == nil {
			return "", errors.New("mirror commands are unavailable in --mode=relay")
		}
		return e.execMirror(args[1:])
	case "backend":
		if e.store == nil {
			return "", errors.New("backend commands are unavailable in --mode=relay")
		}
		return e.execBackend(ctx, args[1:])
	case "restore":
		return e.execRestore(ctx, args[1:])
	case "backup":
		return e.execBackup(ctx, args[1:])
	default:
		return "", fmt.Errorf("unknown command %q (type help)", args[0])
	}
}

func (e *Executor) lookupMojangProfile(ctx context.Context, username string) (mojang.Profile, error) {
	reqCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	prof, err := e.mojang.LookupUUID(reqCtx, username)
	if err != nil {
		if errors.Is(err, mojang.ErrNotFound) {
			return mojang.Profile{}, fmt.Errorf("player %q not found in Mojang API", username)
		}
		return mojang.Profile{}, fmt.Errorf("Mojang API request failed: %w", err)
	}
	return prof, nil
}

func formatPlayerEntries(title, emptyMsg string, entries []auth.PlayerEntry, noteFn func(auth.PlayerEntry) string) string {
	if len(entries) == 0 {
		return emptyMsg
	}
	var b strings.Builder
	fmt.Fprintf(&b, "%s (%d):\n", title, len(entries))
	for _, item := range entries {
		note := ""
		if noteFn != nil {
			note = noteFn(item)
		}
		fmt.Fprintf(&b, "  - %s (%s)%s\n", item.Name, item.UUID, note)
	}
	return strings.TrimRight(b.String(), "\n")
}

func (e *Executor) execWhitelist(ctx context.Context, args []string) (string, error) {
	if len(args) == 0 {
		return "", errors.New("usage: whitelist <add|remove|list> ...")
	}
	switch strings.ToLower(args[0]) {
	case "add":
		if len(args) != 2 {
			return "", errors.New("usage: whitelist add <username>")
		}
		target := strings.TrimSpace(args[1])
		if !e2e.IsStrictMinecraftUsername(target) {
			return "", fmt.Errorf("invalid Minecraft username %q (expected 1..16 chars: A-Z, a-z, 0-9, _)", args[1])
		}
		prof, err := e.lookupMojangProfile(ctx, target)
		if err != nil {
			return "", err
		}
		entry, created, err := e.whitelist.Add(prof.UUID, prof.Name)
		if err != nil {
			return "", err
		}
		if created {
			return fmt.Sprintf("Added to whitelist: %s (%s)", entry.Name, entry.UUID), nil
		}
		return fmt.Sprintf("Updated in whitelist: %s (%s)", entry.Name, entry.UUID), nil

	case "remove":
		if len(args) != 2 {
			return "", errors.New("usage: whitelist remove <username>")
		}
		entry, ok, err := e.whitelist.RemoveByName(args[1])
		if err != nil {
			return "", err
		}
		if !ok {
			return "", fmt.Errorf("player %q is not in whitelist", args[1])
		}
		kicked := 0
		if e.hub != nil {
			kicked = e.hub.KickUUID(entry.UUID, "removed from whitelist")
		}
		return fmt.Sprintf("Removed from whitelist: %s (%s), disconnected sessions: %d", entry.Name, entry.UUID, kicked), nil

	case "list":
		return formatPlayerEntries("Whitelist", "Whitelist is empty.", e.whitelist.List(), nil), nil

	default:
		return "", errors.New("usage: whitelist <add|remove|list> ...")
	}
}

func (e *Executor) execAdmin(ctx context.Context, args []string) (string, error) {
	if len(args) == 0 {
		return "", errors.New("usage: admin <add|remove|list> ...")
	}
	switch strings.ToLower(args[0]) {
	case "add":
		if len(args) != 2 {
			return "", errors.New("usage: admin add <username>")
		}
		target := strings.TrimSpace(args[1])
		if !e2e.IsStrictMinecraftUsername(target) {
			return "", fmt.Errorf("invalid Minecraft username %q (expected 1..16 chars: A-Z, a-z, 0-9, _)", args[1])
		}
		prof, err := e.lookupMojangProfile(ctx, target)
		if err != nil {
			return "", err
		}
		entry, created, err := e.admins.Add(prof.UUID, prof.Name)
		if err != nil {
			return "", err
		}
		notified := 0
		if e.hub != nil {
			notified = e.hub.NotifyRoleChanged(entry.UUID, true)
		}
		inWhitelist := false
		if e.whitelist != nil {
			_, inWhitelist = e.whitelist.IsAllowed(entry.UUID)
		}
		status := "Updated admin"
		if created {
			status = "Added admin"
		}
		note := ""
		if !inWhitelist {
			note = " [pending whitelist entry]"
		}
		return fmt.Sprintf("%s: %s (%s), notified active sessions: %d%s",
			status, entry.Name, entry.UUID, notified, note), nil

	case "remove":
		if len(args) != 2 {
			return "", errors.New("usage: admin remove <username>")
		}
		entry, ok, err := e.admins.RemoveByName(args[1])
		if err != nil {
			return "", err
		}
		if !ok {
			return "", fmt.Errorf("admin %q not found", args[1])
		}
		notified := 0
		if e.hub != nil {
			notified = e.hub.NotifyRoleChanged(entry.UUID, false)
		}
		return fmt.Sprintf("Removed admin: %s (%s), notified active sessions: %d",
			entry.Name, entry.UUID, notified), nil

	case "list":
		return formatPlayerEntries("Admins", "Admin list is empty.", e.admins.List(), func(item auth.PlayerEntry) string {
			if e.whitelist != nil {
				if _, ok := e.whitelist.IsAllowed(item.UUID); !ok {
					return " [pending whitelist]"
				}
			}
			return ""
		}), nil

	default:
		return "", errors.New("usage: admin <add|remove|list> ...")
	}
}

func (e *Executor) execMirror(args []string) (string, error) {
	if len(args) == 0 {
		return "", errors.New("usage: mirror <add|remove|list> ...")
	}
	switch strings.ToLower(args[0]) {
	case "add":
		serverName, ips, err := parseMirrorFlags(args[1:])
		if err != nil {
			return "", fmt.Errorf("%w\nusage: mirror add --server <name> --ip <address> [<address> ...]", err)
		}
		if len(ips) == 0 {
			return "", errors.New("specify at least one --ip <address>")
		}
		added, err := e.mirrors.Add(serverName, ips)
		if err != nil {
			return "", err
		}
		if len(added) == 0 {
			return fmt.Sprintf("All specified mirrors are already bound to server %q.", serverName), nil
		}
		return fmt.Sprintf("Added mirrors for %q: %s", serverName, strings.Join(added, ", ")), nil

	case "remove":
		serverName, ips, err := parseMirrorFlags(args[1:])
		if err != nil {
			return "", fmt.Errorf("%w\nusage: mirror remove --server <name> --ip <address> [<address> ...] | --ip all", err)
		}
		if len(ips) == 0 {
			return "", errors.New("specify --ip <address> or --ip all")
		}
		removeAll := len(ips) == 1 && strings.EqualFold(ips[0], "all")
		removed, err := e.mirrors.Remove(serverName, ips, removeAll)
		if err != nil {
			return "", err
		}
		if len(removed) == 0 {
			return fmt.Sprintf("No matching mirrors found for server %q.", serverName), nil
		}
		invalidated := 0
		if e.hub != nil {
			invalidated = e.hub.InvalidateMirrors(removed)
		}
		return fmt.Sprintf("Removed mirrors from %q: %s (reset active clients: %d)",
			serverName, strings.Join(removed, ", "), invalidated), nil

	case "list":
		all := e.mirrors.List()
		if len(all) == 0 {
			return "No mirrors configured.", nil
		}
		names := make([]string, 0, len(all))
		for n := range all {
			names = append(names, n)
		}
		sort.Strings(names)
		var b strings.Builder
		fmt.Fprintf(&b, "Logical servers (%d):\n", len(names))
		for _, n := range names {
			fmt.Fprintf(&b, "  - %s: %s\n", n, strings.Join(all[n], ", "))
		}
		return strings.TrimRight(b.String(), "\n"), nil

	default:
		return "", errors.New("usage: mirror <add|remove|list> ...")
	}
}

func (e *Executor) execBackend(ctx context.Context, args []string) (string, error) {
	if len(args) == 0 {
		return "", errors.New("usage: backend <list|rename|merge> ...")
	}
	switch strings.ToLower(args[0]) {
	case "list":
		var serverFilter string
		rest := args[1:]
		for i := 0; i < len(rest); i++ {
			arg := rest[i]
			if arg == "--server" && i+1 < len(rest) {
				serverFilter = rest[i+1]
				i++
			} else if strings.HasPrefix(arg, "--server=") {
				serverFilter = strings.TrimPrefix(arg, "--server=")
			} else {
				return "", errors.New("usage: backend list [--server <name>]")
			}
		}
		items, err := e.store.ListBackends(ctx, serverFilter)
		if err != nil {
			return "", err
		}
		if len(items) == 0 {
			return "No backends found.", nil
		}
		var b strings.Builder
		fmt.Fprintf(&b, "Backends (%d):\n", len(items))
		for _, it := range items {
			fmt.Fprintf(&b, "  - id=%d name=%q server=%q seed=%d drawings=%d fingerprints=%d\n",
				it.ID, it.Name, it.ServerName, it.BiomeZoomSeed, it.DrawingsCount, it.FingerprintsCount)
		}
		return strings.TrimRight(b.String(), "\n"), nil

	case "rename":
		if len(args) != 3 {
			return "", errors.New("usage: backend rename <id> <name>")
		}
		id, err := strconv.ParseInt(args[1], 10, 64)
		if err != nil {
			return "", fmt.Errorf("invalid backend id %q", args[1])
		}
		if err := e.store.RenameBackend(ctx, id, args[2]); err != nil {
			return "", err
		}
		return fmt.Sprintf("Backend %d renamed to %q.", id, args[2]), nil

	case "merge":
		if len(args) != 3 {
			return "", errors.New("usage: backend merge <source_id> <target_id>")
		}
		srcID, err := strconv.ParseInt(args[1], 10, 64)
		if err != nil {
			return "", fmt.Errorf("invalid source_id %q", args[1])
		}
		dstID, err := strconv.ParseInt(args[2], 10, 64)
		if err != nil {
			return "", fmt.Errorf("invalid target_id %q", args[2])
		}
		moved, err := e.store.MergeBackends(ctx, srcID, dstID)
		if err != nil {
			return "", err
		}
		targetName, err := e.store.GetBackendName(ctx, dstID)
		if err != nil {
			targetName = fmt.Sprintf("backend-%d", dstID)
		}
		notified := 0
		if e.hub != nil {
			notified = e.hub.NotifyBackendMerged(srcID, dstID, targetName)
		}
		return fmt.Sprintf("Merged backend %d into %d (%q): moved drawings=%d, updated clients=%d.",
			srcID, dstID, targetName, moved, notified), nil

	default:
		return "", errors.New("usage: backend <list|rename|merge> ...")
	}
}

func parseMirrorFlags(args []string) (serverName string, ips []string, err error) {
	mode := ""
	for i := 0; i < len(args); i++ {
		a := args[i]
		switch {
		case a == "--server":
			if i+1 >= len(args) {
				return "", nil, errors.New("missing value for --server")
			}
			serverName = args[i+1]
			i++
			mode = ""
		case strings.HasPrefix(a, "--server="):
			serverName = strings.TrimPrefix(a, "--server=")
			mode = ""
		case a == "--ip":
			mode = "ip"
		case strings.HasPrefix(a, "--ip="):
			val := strings.TrimPrefix(a, "--ip=")
			if val != "" {
				ips = append(ips, val)
			}
			mode = "ip"
		case strings.HasPrefix(a, "--"):
			return "", nil, fmt.Errorf("unknown flag %q", a)
		default:
			if mode != "ip" {
				return "", nil, fmt.Errorf("unexpected argument %q", a)
			}
			ips = append(ips, a)
		}
	}
	if strings.TrimSpace(serverName) == "" {
		return "", nil, errors.New("missing --server <name>")
	}
	return serverName, ips, nil
}

// SplitArgs разбирает строку команды с поддержкой одинарных и двойных кавычек.
func SplitArgs(line string) ([]string, error) {
	var args []string
	var cur strings.Builder
	inToken := false
	var quote rune

	for _, r := range line {
		switch {
		case quote != 0:
			if r == quote {
				quote = 0
			} else {
				cur.WriteRune(r)
			}
		case r == '"' || r == '\'':
			quote = r
			inToken = true
		case r == ' ' || r == '\t' || r == '\r' || r == '\n':
			if inToken {
				args = append(args, cur.String())
				cur.Reset()
				inToken = false
			}
		default:
			cur.WriteRune(r)
			inToken = true
		}
	}
	if quote != 0 {
		return nil, errors.New("unclosed quote in command")
	}
	if inToken {
		args = append(args, cur.String())
	}
	return args, nil
}

func (e *Executor) helpText() string {
	if e.relayStore != nil {
		return strings.TrimSpace(`Available relay commands:
  node pending
  node list [pending|approved|rejected|banned|all]
  node info <node_id|code>
  node approve <node_id|code> [draft_hash]
  node reject <node_id|code> [reason...]
  node revoke <node_id|code> [reason...]
  node ban <node_id|code> [reason...]
  node unban <node_id>
  node set-limit <node_id|code> <max_clients>
  backup [path]
  help
  stop`)
	}
	base := `Available commands:
  whitelist add <username>
  whitelist remove <username>
  whitelist list
  admin add <username>
  admin remove <username>
  admin list
  mirror add --server <name> --ip <address> [<address> ...]
  mirror remove --server <name> --ip <address> [<address> ...] | --ip all
  mirror list
  backend list [--server <name>]
  backend rename <id> <name>
  backend merge <source_id> <target_id>
  restore [list]     (last 10 deleted drawings, all worlds)
  restore <id>|last
  backup [path]`
	if e.nodeClient != nil {
		base += `
  relay status
  relay resubmit`
	}
	return strings.TrimSpace(base + `
  help
  stop`)
}

func (e *Executor) execBackup(ctx context.Context, args []string) (string, error) {
	if len(args) > 1 {
		return "", errors.New("usage: backup [path]")
	}
	prefix := ""
	switch {
	case e.relayStore != nil:
		prefix = "relay"
	case e.store != nil:
		prefix = "graffiti"
	default:
		return "", errors.New("backup requires an initialized database store")
	}

	if strings.TrimSpace(e.dataDir) == "" {
		return "", errors.New("backup requires configured data_dir")
	}
	absBackupsDir, err := filepath.Abs(filepath.Join(e.dataDir, "backups"))
	if err != nil {
		return "", fmt.Errorf("resolve backups directory: %w", err)
	}

	destPath := ""
	if len(args) == 1 {
		rawArg := strings.TrimSpace(args[0])
		if rawArg == "" || rawArg == "." || rawArg == ".." {
			return "", errors.New("invalid backup path")
		}
		if filepath.IsAbs(rawArg) {
			destPath = rawArg
		} else {
			destPath = filepath.Join(absBackupsDir, rawArg)
		}
	} else {
		stamp := time.Now().UTC().Format("20060102-150405")
		destPath = filepath.Join(absBackupsDir, fmt.Sprintf("%s-%s.db", prefix, stamp))
		if _, err := os.Lstat(destPath); err == nil {
			for i := 2; i < 1000; i++ {
				cand := filepath.Join(absBackupsDir, fmt.Sprintf("%s-%s-%d.db", prefix, stamp, i))
				if _, cErr := os.Lstat(cand); errors.Is(cErr, os.ErrNotExist) {
					destPath = cand
					break
				}
			}
		}
	}

	absPath, err := filepath.Abs(destPath)
	if err != nil {
		return "", fmt.Errorf("resolve backup path: %w", err)
	}
	rel, err := filepath.Rel(absBackupsDir, absPath)
	if err != nil || rel == "." || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) || filepath.IsAbs(rel) {
		return "", fmt.Errorf("backup destination must stay inside %s", absBackupsDir)
	}
	if err := ensureNoSymlinkEscape(absBackupsDir, absPath); err != nil {
		return "", err
	}

	opCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()

	if e.relayStore != nil {
		if err := e.relayStore.BackupTo(opCtx, absPath); err != nil {
			return "", err
		}
		return fmt.Sprintf("Relay database hot backup written to %s", absPath), nil
	}
	if err := e.store.BackupTo(opCtx, absPath); err != nil {
		return "", err
	}
	return fmt.Sprintf("Node database hot backup written to %s", absPath), nil
}

func ensureNoSymlinkEscape(baseDir, targetPath string) error {
	if info, statErr := os.Lstat(targetPath); statErr == nil && info.Mode()&os.ModeSymlink != 0 {
		return fmt.Errorf("backup destination %s cannot be a symlink", targetPath)
	}
	realBase := baseDir
	if resolved, err := filepath.EvalSymlinks(baseDir); err == nil {
		realBase = resolved
	} else if !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("resolve backups symlink base: %w", err)
	} else {
		parentResolved, pErr := resolveNearestExistingDir(filepath.Dir(baseDir))
		if pErr != nil {
			return pErr
		}
		realBase = filepath.Join(parentResolved, filepath.Base(baseDir))
	}
	realParent, err := resolveNearestExistingDir(filepath.Dir(targetPath))
	if err != nil {
		return err
	}
	rel, err := filepath.Rel(realBase, realParent)
	if err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(os.PathSeparator)) && !filepath.IsAbs(rel) {
		return nil
	}
	// If baseDir did not exist yet, target parent resolving to the same parent of baseDir is also expected.
	if _, statErr := os.Stat(baseDir); errors.Is(statErr, os.ErrNotExist) && realParent == filepath.Dir(realBase) {
		return nil
	}
	return fmt.Errorf("backup path escapes backups directory %s via symlink", baseDir)
}

func resolveNearestExistingDir(dir string) (string, error) {
	cur := dir
	var tail []string
	for {
		if resolved, err := filepath.EvalSymlinks(cur); err == nil {
			out := resolved
			for i := len(tail) - 1; i >= 0; i-- {
				out = filepath.Join(out, tail[i])
			}
			return out, nil
		} else if !errors.Is(err, os.ErrNotExist) {
			return "", err
		}
		parent := filepath.Dir(cur)
		if parent == cur {
			return dir, nil
		}
		tail = append(tail, filepath.Base(cur))
		cur = parent
	}
}

// execRestore — журнал удалений по всем мирам и восстановление с правами администратора.
func (e *Executor) execRestore(ctx context.Context, args []string) (string, error) {
	if e.hub == nil {
		return "", errors.New("restore requires a running server")
	}
	filter := storage.DeletedFilter{AnyWorld: true}
	if len(args) == 0 || strings.EqualFold(args[0], "list") {
		list, names, err := e.hub.ListDeleted(ctx, filter)
		if err != nil {
			return "", err
		}
		if len(list) == 0 {
			return "No deleted drawings.", nil
		}
		var b strings.Builder
		b.WriteString("Last deleted drawings (newest first):")
		for i, d := range list {
			centerX := (int64(d.MinX) + int64(d.MaxX)) / 2
			centerY := (int64(d.MinY) + int64(d.MaxY)) / 2
			centerZ := (int64(d.MinZ) + int64(d.MaxZ)) / 2
			sizeX := int64(d.MaxX) - int64(d.MinX) + 1
			sizeY := int64(d.MaxY) - int64(d.MinY) + 1
			sizeZ := int64(d.MaxZ) - int64(d.MinZ) + 1
			fmt.Fprintf(&b, "\n  #%d seq=%d by %s, deleted by %s %s ago | backend %d %s | center (%d, %d, %d), %dx%dx%d blocks, %d layers",
				d.ID, d.Seq, d.AuthorName, names[i], time.Since(time.UnixMilli(d.DeletedAt)).Round(time.Second),
				d.BackendID, d.DimensionID,
				centerX, centerY, centerZ,
				sizeX, sizeY, sizeZ, d.Layers)
		}
		b.WriteString("\nRestore with: restore <id>")
		return b.String(), nil
	}

	var drawingID int64
	if strings.EqualFold(args[0], "last") {
		list, _, err := e.hub.ListDeleted(ctx, filter)
		if err != nil {
			return "", err
		}
		if len(list) == 0 {
			return "", errors.New("no deleted drawings")
		}
		drawingID = list[0].ID
	} else {
		id, err := strconv.ParseInt(args[0], 10, 64)
		if err != nil || id <= 0 {
			return "", errors.New("usage: restore [list] | restore <id> | restore last")
		}
		drawingID = id
	}
	res, err := e.hub.RestoreDrawing(ctx, storage.RestoreDrawingParams{
		DrawingID: drawingID, RequesterUUID: "console", Admin: true, AnyWorld: true,
	})
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("Restored drawing #%d by %s (seq %d, %d layers) and pushed it to online players.",
		res.DrawingID, res.AuthorName, res.Seq, len(res.StoredLayers)), nil
}
