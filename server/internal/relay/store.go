package relay

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"

	"graffiti-server/internal/config"
	"graffiti-server/internal/e2e"
)

const (
	StatusPending  = "pending"
	StatusApproved = "approved"
	StatusRejected = "rejected"
	StatusBanned   = "banned"

	defaultMaxPendingPerIP = 3
	defaultPendingTTL      = 72 * time.Hour
	roomCodeCacheTTL       = 10 * time.Second
	roomCodeCacheMax       = 2048
	lastSeenWriteThrottle  = 5 * time.Minute
)

var (
	ErrNotFound          = errors.New("node not found")
	ErrAmbiguous         = errors.New("ambiguous node selector")
	ErrQueueFull         = errors.New("relay pending queue is full")
	ErrTooManyPendingIP  = errors.New("too many pending applications from your IP")
	ErrDraftHashMismatch = errors.New("draft hash mismatch: application changed before approve")
	ErrBanned            = errors.New("node is banned from relay")
	ErrNoPending         = errors.New("node has no pending application or update")
)

// CooldownError сообщает, сколько времени осталось до разрешённой повторной подачи заявки.
type CooldownError struct {
	RetryAfter time.Duration
}

func (e *CooldownError) Error() string {
	return fmt.Sprintf("application cooldown active; retry in %s", e.RetryAfter.Round(time.Second))
}

// NodeRecord представляет полную запись узла в relay.db.
type NodeRecord struct {
	NodeID           string
	PublicKey        []byte
	Status           string
	Code             string
	Approved         config.NodeRegistration
	ApprovedAtMs     int64
	ApprovedIP       string
	Draft            config.NodeRegistration
	DraftHash        string
	DraftSubmittedMs int64
	DraftIP          string
	HasPendingUpdate bool
	RejectReason     string
	BanReason        string
	MaxClients       int
	LastSubmitAtMs   int64
	LastRejectedAtMs int64
	LastSeenAtMs     int64
	CreatedAtMs      int64
	UpdatedAtMs      int64
}

// AuditEntry — одна строка истории событий узла в таблице node_audit.
type AuditEntry struct {
	ID          int64
	NodeID      string
	Action      string
	Actor       string
	DetailsJSON string
	RemoteIP    string
	CreatedAtMs int64
}

// ApproveResult описывает результат одобрения первичной заявки или обновления.
type ApproveResult struct {
	Record    NodeRecord
	WasUpdate bool
}

type cachedRoomCode struct {
	rec       NodeRecord
	found     bool
	expiresAt time.Time
}

// Store управляет SQLite-базой состояния релея (`relay.db`).
type Store struct {
	db         *sql.DB
	roDB       *sql.DB
	hmacSecret []byte

	codeCacheMu sync.RWMutex
	codeCache   map[string]cachedRoomCode

	lastSeenMu  sync.Mutex
	lastSeenMem map[string]int64
}

// OpenStore открывает relay.db, настраивает WAL, применяет схему и загружает/создаёт секрет HMAC IP.
func OpenStore(ctx context.Context, dbPath string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o700); err != nil {
		return nil, fmt.Errorf("create relay db dir: %w", err)
	}
	dsn := e2e.BuildSQLiteURIDSN(dbPath, "_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)&_pragma=foreign_keys(ON)&_pragma=busy_timeout(5000)")
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open relay sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)

	if err := db.PingContext(ctx); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("ping relay sqlite: %w", err)
	}
	if runtime.GOOS != "windows" && dbPath != ":memory:" && !strings.HasPrefix(dbPath, "file::memory:") {
		_ = os.Chmod(dbPath, 0o600)
	}
	for _, p := range []string{
		"PRAGMA journal_mode = WAL;",
		"PRAGMA synchronous = NORMAL;",
		"PRAGMA foreign_keys = ON;",
		"PRAGMA busy_timeout = 5000;",
	} {
		if _, err := db.ExecContext(ctx, p); err != nil {
			_ = db.Close()
			return nil, fmt.Errorf("apply %q: %w", p, err)
		}
	}

	if err := applyRelayMigrations(ctx, db); err != nil {
		_ = db.Close()
		return nil, err
	}
	secret, err := ensureHMACSecret(ctx, db)
	if err != nil {
		_ = db.Close()
		return nil, err
	}
	nowMs := time.Now().UnixMilli()
	_ = purgeExpiredPendingDB(ctx, db, nowMs)
	_ = purgeOldAuditDB(ctx, db, nowMs)
	roDB, err := e2e.OpenReadOnlySQLite(ctx, dbPath)
	if err != nil {
		_ = db.Close()
		return nil, err
	}
	return &Store{
		db:          db,
		roDB:        roDB,
		hmacSecret:  secret,
		codeCache:   make(map[string]cachedRoomCode),
		lastSeenMem: make(map[string]int64),
	}, nil
}

func (s *Store) readDB() *sql.DB {
	if s.roDB != nil {
		return s.roDB
	}
	return s.db
}

func (s *Store) invalidateRoomCache() {
	s.codeCacheMu.Lock()
	s.codeCache = make(map[string]cachedRoomCode)
	s.codeCacheMu.Unlock()
}

// Close выполняет checkpoint WAL и закрывает relay.db.
func (s *Store) Close() error {
	var firstErr error
	if s.roDB != nil {
		if err := s.roDB.Close(); err != nil && firstErr == nil {
			firstErr = err
		}
	}
	if s.db == nil {
		return firstErr
	}
	_, _ = s.db.Exec("PRAGMA wal_checkpoint(TRUNCATE);")
	if err := s.db.Close(); err != nil && firstErr == nil {
		firstErr = err
	}
	return firstErr
}

// BackupTo создаёт консистентный hot-снимок relay.db через VACUUM INTO.
func (s *Store) BackupTo(ctx context.Context, destPath string) error {
	if s == nil {
		return errors.New("relay store is nil")
	}
	return e2e.BackupSQLite(ctx, s.db, destPath)
}

// PurgeMaintenance удаляет просроченные pending-заявки (>72ч) и устаревшие записи аудита (>90д).
func (s *Store) PurgeMaintenance(ctx context.Context) error {
	if s == nil || s.db == nil {
		return nil
	}
	nowMs := time.Now().UnixMilli()
	var firstErr error
	if err := purgeExpiredPendingDB(ctx, s.db, nowMs); err != nil {
		firstErr = err
	}
	if err := purgeOldAuditDB(ctx, s.db, nowMs); err != nil && firstErr == nil {
		firstErr = err
	}
	return firstErr
}

// HMACSecret возвращает копию 32-байтного секрета релея для HMAC-хэширования IP клиентов.
func (s *Store) HMACSecret() []byte {
	out := make([]byte, len(s.hmacSecret))
	copy(out, s.hmacSecret)
	return out
}

func applyRelayMigrations(ctx context.Context, db *sql.DB) error {
	stmts := []string{
		`CREATE TABLE IF NOT EXISTS relay_meta (
			key TEXT PRIMARY KEY,
			value BLOB NOT NULL
		);`,
		`CREATE TABLE IF NOT EXISTS nodes (
			node_id TEXT PRIMARY KEY,
			public_key BLOB NOT NULL UNIQUE,
			status TEXT NOT NULL,
			code TEXT,
			approved_node_name TEXT NOT NULL DEFAULT '',
			approved_contact TEXT NOT NULL DEFAULT '',
			approved_purpose TEXT NOT NULL DEFAULT '',
			approved_audience TEXT NOT NULL DEFAULT '',
			approved_at_ms INTEGER NOT NULL DEFAULT 0,
			approved_ip TEXT NOT NULL DEFAULT '',
			draft_node_name TEXT NOT NULL DEFAULT '',
			draft_contact TEXT NOT NULL DEFAULT '',
			draft_purpose TEXT NOT NULL DEFAULT '',
			draft_audience TEXT NOT NULL DEFAULT '',
			draft_hash TEXT NOT NULL DEFAULT '',
			draft_submitted_at_ms INTEGER NOT NULL DEFAULT 0,
			draft_ip TEXT NOT NULL DEFAULT '',
			draft_limit_ip TEXT NOT NULL DEFAULT '',
			has_pending_update INTEGER NOT NULL DEFAULT 0,
			reject_reason TEXT NOT NULL DEFAULT '',
			ban_reason TEXT NOT NULL DEFAULT '',
			max_clients INTEGER NOT NULL DEFAULT 64,
			last_submit_at_ms INTEGER NOT NULL DEFAULT 0,
			last_rejected_at_ms INTEGER NOT NULL DEFAULT 0,
			last_seen_at_ms INTEGER NOT NULL DEFAULT 0,
			created_at_ms INTEGER NOT NULL,
			updated_at_ms INTEGER NOT NULL
		);`,
		`CREATE UNIQUE INDEX IF NOT EXISTS idx_nodes_code ON nodes(code) WHERE code IS NOT NULL AND code != '';`,
		`CREATE INDEX IF NOT EXISTS idx_nodes_status ON nodes(status);`,
		`CREATE TABLE IF NOT EXISTS node_audit (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			node_id TEXT NOT NULL,
			action TEXT NOT NULL,
			actor TEXT NOT NULL,
			details_json TEXT NOT NULL,
			remote_ip TEXT NOT NULL DEFAULT '',
			created_at_ms INTEGER NOT NULL
		);`,
		`CREATE INDEX IF NOT EXISTS idx_node_audit_node_id ON node_audit(node_id, id DESC);`,
	}
	for _, stmt := range stmts {
		if _, err := db.ExecContext(ctx, stmt); err != nil {
			return fmt.Errorf("relay migration failed: %w", err)
		}
	}
	if err := ensureNodeColumn(ctx, db, "draft_limit_ip", "TEXT NOT NULL DEFAULT ''"); err != nil {
		return err
	}
	if _, err := db.ExecContext(ctx, `CREATE INDEX IF NOT EXISTS idx_nodes_draft_limit_ip ON nodes(status, draft_limit_ip);`); err != nil {
		return fmt.Errorf("relay index migration failed: %w", err)
	}
	return nil
}

func ensureNodeColumn(ctx context.Context, db *sql.DB, colName, colDef string) error {
	rows, err := db.QueryContext(ctx, `PRAGMA table_info(nodes);`)
	if err != nil {
		return fmt.Errorf("inspect nodes columns: %w", err)
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, colType string
		var notNull, pk int
		var dflt sql.NullString
		if err := rows.Scan(&cid, &name, &colType, &notNull, &dflt, &pk); err != nil {
			return err
		}
		if name == colName {
			return nil
		}
	}
	if err := rows.Err(); err != nil {
		return err
	}
	_, err = db.ExecContext(ctx, fmt.Sprintf(`ALTER TABLE nodes ADD COLUMN %s %s;`, colName, colDef))
	return err
}

func ensureHMACSecret(ctx context.Context, db *sql.DB) ([]byte, error) {
	var secret []byte
	err := db.QueryRowContext(ctx, `SELECT value FROM relay_meta WHERE key = 'hmac_secret'`).Scan(&secret)
	if err == nil && len(secret) == 32 {
		return secret, nil
	}
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return nil, fmt.Errorf("read relay_meta hmac_secret: %w", err)
	}
	secret = make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		return nil, fmt.Errorf("generate hmac_secret: %w", err)
	}
	if _, err := db.ExecContext(ctx, `INSERT OR REPLACE INTO relay_meta(key, value) VALUES ('hmac_secret', ?)`, secret); err != nil {
		return nil, fmt.Errorf("persist hmac_secret: %w", err)
	}
	return secret, nil
}

// SubmitApplication регистрирует первичную заявку или заявку на обновление уже одобренного узла.
func (s *Store) SubmitApplication(
	ctx context.Context,
	pubKey []byte,
	reg config.NodeRegistration,
	remoteIP string,
	maxPendingQueue int,
	defaultMaxClients int,
	cooldown time.Duration,
) (NodeRecord, bool, error) {
	validReg, err := reg.Validate()
	if err != nil {
		return NodeRecord{}, false, err
	}
	if len(pubKey) != 32 {
		return NodeRecord{}, false, errors.New("invalid Ed25519 public key length")
	}
	nodeID := e2e.DeriveNodeID(pubKey)
	regHash := validReg.Hash()
	nowMs := time.Now().UnixMilli()
	limitIP := e2e.NormalizeIPLimitKey(remoteIP)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return NodeRecord{}, false, err
	}
	defer func() { _ = tx.Rollback() }()

	if err := purgeExpiredPendingTx(ctx, tx, nowMs); err != nil {
		return NodeRecord{}, false, err
	}

	rec, exists, err := getNodeByIDTx(ctx, tx, nodeID)
	if err != nil {
		return NodeRecord{}, false, err
	}

	if !exists {
		pendingCnt, err := countNewPendingTx(ctx, tx)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if maxPendingQueue > 0 && pendingCnt >= maxPendingQueue {
			return NodeRecord{}, false, ErrQueueFull
		}
		ipPendingCnt, err := countPendingByIPTx(ctx, tx, limitIP)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if ipPendingCnt >= defaultMaxPendingPerIP {
			return NodeRecord{}, false, ErrTooManyPendingIP
		}
		if defaultMaxClients <= 0 {
			defaultMaxClients = 64
		}
		_, err = tx.ExecContext(ctx, `
			INSERT INTO nodes(
				node_id, public_key, status, code,
				draft_node_name, draft_contact, draft_purpose, draft_audience,
				draft_hash, draft_submitted_at_ms, draft_ip, draft_limit_ip, has_pending_update,
				max_clients, last_submit_at_ms, last_seen_at_ms, created_at_ms, updated_at_ms
			) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?)`,
			nodeID, pubKey, StatusPending,
			validReg.NodeName, validReg.Contact, validReg.Purpose, validReg.Audience,
			regHash, nowMs, remoteIP, limitIP, defaultMaxClients, nowMs, nowMs, nowMs, nowMs,
		)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if err := insertAuditTx(ctx, tx, nodeID, "submitted", "node", map[string]any{
			"new": validReg,
		}, remoteIP, nowMs); err != nil {
			return NodeRecord{}, false, err
		}
		rec, _, err = getNodeByIDTx(ctx, tx, nodeID)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if err := tx.Commit(); err != nil {
			return NodeRecord{}, false, err
		}
		s.invalidateRoomCache()
		return rec, true, nil
	}

	if rec.Status == StatusBanned {
		return rec, false, fmt.Errorf("%w: %s", ErrBanned, rec.BanReason)
	}

	if rec.Status == StatusApproved {
		// Если данные в точности совпадают с уже одобренными, сбрасываем возможный старый черновик.
		if regHash == rec.Approved.Hash() {
			if rec.HasPendingUpdate {
				if _, err := tx.ExecContext(ctx, `
					UPDATE nodes SET has_pending_update = 0, updated_at_ms = ? WHERE node_id = ?`,
					nowMs, nodeID); err != nil {
					return NodeRecord{}, false, err
				}
				rec.HasPendingUpdate = false
			}
			if err := tx.Commit(); err != nil {
				return NodeRecord{}, false, err
			}
			s.invalidateRoomCache()
			return rec, false, nil
		}
		if rec.HasPendingUpdate && rec.DraftHash == regHash {
			return rec, false, tx.Commit()
		}
		if err := checkCooldown(nowMs, maxInt64(rec.LastSubmitAtMs, rec.LastRejectedAtMs), cooldown); err != nil {
			return rec, false, err
		}
		if !rec.HasPendingUpdate {
			// Обновления одобренных узлов изолированы отдельной квотой от спама новых ключей.
			updCap := maxPendingQueue
			if updCap < 64 {
				updCap = 64
			}
			updCnt, err := countUpdatePendingTx(ctx, tx)
			if err != nil {
				return NodeRecord{}, false, err
			}
			if updCnt >= updCap {
				return NodeRecord{}, false, ErrQueueFull
			}
		}
		_, err = tx.ExecContext(ctx, `
			UPDATE nodes SET
				draft_node_name = ?, draft_contact = ?, draft_purpose = ?, draft_audience = ?,
				draft_hash = ?, draft_submitted_at_ms = ?, draft_ip = ?, draft_limit_ip = ?,
				has_pending_update = 1, reject_reason = '', last_submit_at_ms = ?, last_seen_at_ms = ?, updated_at_ms = ?
			WHERE node_id = ?`,
			validReg.NodeName, validReg.Contact, validReg.Purpose, validReg.Audience,
			regHash, nowMs, remoteIP, limitIP, nowMs, nowMs, nowMs, nodeID,
		)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if err := insertAuditTx(ctx, tx, nodeID, "update_submitted", "node", map[string]any{
			"old": rec.Approved,
			"new": validReg,
		}, remoteIP, nowMs); err != nil {
			return NodeRecord{}, false, err
		}
		rec, _, err = getNodeByIDTx(ctx, tx, nodeID)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if err := tx.Commit(); err != nil {
			return NodeRecord{}, false, err
		}
		s.invalidateRoomCache()
		return rec, true, nil
	}

	// Статусы pending или rejected.
	if rec.DraftHash == regHash && rec.Status == StatusPending {
		return rec, false, tx.Commit()
	}
	effectiveCooldown := cooldown
	if rec.Status == StatusPending && effectiveCooldown > 30*time.Second {
		effectiveCooldown = 30 * time.Second
	}
	if err := checkCooldown(nowMs, maxInt64(rec.LastSubmitAtMs, rec.LastRejectedAtMs), effectiveCooldown); err != nil {
		return rec, false, err
	}
	if rec.Status == StatusRejected {
		pendingCnt, err := countNewPendingTx(ctx, tx)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if maxPendingQueue > 0 && pendingCnt >= maxPendingQueue {
			return NodeRecord{}, false, ErrQueueFull
		}
		ipPendingCnt, err := countPendingByIPTx(ctx, tx, limitIP)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if ipPendingCnt >= defaultMaxPendingPerIP {
			return NodeRecord{}, false, ErrTooManyPendingIP
		}
	}

	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET
			status = ?, draft_node_name = ?, draft_contact = ?, draft_purpose = ?, draft_audience = ?,
			draft_hash = ?, draft_submitted_at_ms = ?, draft_ip = ?, draft_limit_ip = ?,
			has_pending_update = 0, reject_reason = '', last_submit_at_ms = ?, last_seen_at_ms = ?, updated_at_ms = ?
		WHERE node_id = ?`,
		StatusPending, validReg.NodeName, validReg.Contact, validReg.Purpose, validReg.Audience,
		regHash, nowMs, remoteIP, limitIP, nowMs, nowMs, nowMs, nodeID,
	)
	if err != nil {
		return NodeRecord{}, false, err
	}
	if err := insertAuditTx(ctx, tx, nodeID, "submitted", "node", map[string]any{
		"previous_status": rec.Status,
		"old":             rec.Draft,
		"new":             validReg,
	}, remoteIP, nowMs); err != nil {
		return NodeRecord{}, false, err
	}
	rec, _, err = getNodeByIDTx(ctx, tx, nodeID)
	if err != nil {
		return NodeRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return NodeRecord{}, false, err
	}
	s.invalidateRoomCache()
	return rec, true, nil
}

// TouchAndGetStatus периодически обновляет last_seen_at_ms (не чаще раз в 5 минут после первого касания) и возвращает статус узла.
func (s *Store) TouchAndGetStatus(ctx context.Context, nodeID string) (NodeRecord, error) {
	nowMs := time.Now().UnixMilli()
	rec, ok, err := getNodeByIDQuery(ctx, s.readDB(), strings.ToLower(strings.TrimSpace(nodeID)))
	if err != nil {
		return NodeRecord{}, err
	}
	if !ok {
		return NodeRecord{}, ErrNotFound
	}

	shouldWrite := false
	s.lastSeenMu.Lock()
	if len(s.lastSeenMem) >= 4096 {
		s.lastSeenMem = make(map[string]int64)
	}
	lastSaved, seen := s.lastSeenMem[rec.NodeID]
	if !seen || nowMs-lastSaved >= int64(lastSeenWriteThrottle/time.Millisecond) {
		s.lastSeenMem[rec.NodeID] = nowMs
		shouldWrite = true
	}
	s.lastSeenMu.Unlock()

	if shouldWrite {
		if _, err := s.db.ExecContext(ctx, `UPDATE nodes SET last_seen_at_ms = ? WHERE node_id = ?`, nowMs, rec.NodeID); err != nil {
			return NodeRecord{}, err
		}
		rec.LastSeenAtMs = nowMs
	}
	return rec, nil
}

// GetByNodeID возвращает узел по точному node_id.
func (s *Store) GetByNodeID(ctx context.Context, nodeID string) (NodeRecord, bool, error) {
	return getNodeByIDQuery(ctx, s.readDB(), strings.ToLower(strings.TrimSpace(nodeID)))
}

// GetByRoomCode возвращает одобренный узел по короткому коду комнаты (с коротким in-memory кэшем).
func (s *Store) GetByRoomCode(ctx context.Context, code string) (NodeRecord, bool, error) {
	norm, err := e2e.NormalizeRoomCode(code)
	if err != nil {
		return NodeRecord{}, false, nil
	}
	now := time.Now()
	s.codeCacheMu.RLock()
	if cached, ok := s.codeCache[norm]; ok && now.Before(cached.expiresAt) {
		s.codeCacheMu.RUnlock()
		return cached.rec, cached.found, nil
	}
	s.codeCacheMu.RUnlock()

	row := s.readDB().QueryRowContext(ctx, selectNodeBase+` WHERE code = ? AND status = ?`, norm, StatusApproved)
	rec, err := scanNodeRow(row)
	if errors.Is(err, sql.ErrNoRows) {
		s.putRoomCache(norm, NodeRecord{}, false, now.Add(roomCodeCacheTTL))
		return NodeRecord{}, false, nil
	}
	if err != nil {
		return NodeRecord{}, false, err
	}
	s.putRoomCache(norm, rec, true, now.Add(roomCodeCacheTTL))
	return rec, true, nil
}

func (s *Store) putRoomCache(normCode string, rec NodeRecord, found bool, exp time.Time) {
	s.codeCacheMu.Lock()
	if len(s.codeCache) >= roomCodeCacheMax {
		now := time.Now()
		for k, v := range s.codeCache {
			if !now.Before(v.expiresAt) {
				delete(s.codeCache, k)
			}
		}
		if len(s.codeCache) >= roomCodeCacheMax {
			s.codeCache = make(map[string]cachedRoomCode)
		}
	}
	s.codeCache[normCode] = cachedRoomCode{rec: rec, found: found, expiresAt: exp}
	s.codeCacheMu.Unlock()
}

// ResolveSelector находит узел по коду комнаты, точному node_id или уникальному префиксу node_id (>= 4 символов).
func (s *Store) ResolveSelector(ctx context.Context, selector string) (NodeRecord, error) {
	trimmed := strings.TrimSpace(selector)
	if trimmed == "" {
		return NodeRecord{}, ErrNotFound
	}
	if normCode, err := e2e.NormalizeRoomCode(trimmed); err == nil {
		if rec, ok, err := s.GetByRoomCode(ctx, normCode); err != nil {
			return NodeRecord{}, err
		} else if ok {
			return rec, nil
		}
	}

	lower := strings.ToLower(trimmed)
	if rec, ok, err := getNodeByIDQuery(ctx, s.db, lower); err != nil {
		return NodeRecord{}, err
	} else if ok {
		return rec, nil
	}

	if len(lower) < 4 || !isHexPrefix(lower) {
		return NodeRecord{}, ErrNotFound
	}
	rows, err := s.readDB().QueryContext(ctx, selectNodeBase+` WHERE node_id LIKE ? ESCAPE '\'`, escapeLikePrefix(lower)+"%")
	if err != nil {
		return NodeRecord{}, err
	}
	defer rows.Close()

	var matched []NodeRecord
	for rows.Next() {
		rec, err := scanNodeRows(rows)
		if err != nil {
			return NodeRecord{}, err
		}
		matched = append(matched, rec)
	}
	if err := rows.Err(); err != nil {
		return NodeRecord{}, err
	}
	switch len(matched) {
	case 0:
		return NodeRecord{}, ErrNotFound
	case 1:
		return matched[0], nil
	default:
		return NodeRecord{}, fmt.Errorf("%w (%d matches for %q)", ErrAmbiguous, len(matched), trimmed)
	}
}

// Approve одобряет первичную заявку (генерируя 6-символьный код) или применяет pending_update существующего узла.
// Если передан expectedHash (не короче 8 hex-символов), сверяет его с актуальным draft_hash внутри транзакции (защита от TOCTOU).
func (s *Store) Approve(ctx context.Context, selector, expectedHash string) (ApproveResult, error) {
	resolved, err := s.ResolveSelector(ctx, selector)
	if err != nil {
		return ApproveResult{}, err
	}

	nowMs := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return ApproveResult{}, err
	}
	defer func() { _ = tx.Rollback() }()

	rec, exists, err := getNodeByIDTx(ctx, tx, resolved.NodeID)
	if err != nil {
		return ApproveResult{}, err
	}
	if !exists {
		return ApproveResult{}, ErrNotFound
	}
	if rec.Status == StatusBanned {
		return ApproveResult{}, fmt.Errorf("%w (unban first)", ErrBanned)
	}
	if hashFilter := strings.ToLower(strings.TrimSpace(expectedHash)); hashFilter != "" {
		if len(hashFilter) < 8 || !strings.HasPrefix(strings.ToLower(rec.DraftHash), hashFilter) {
			return ApproveResult{}, ErrDraftHashMismatch
		}
	}

	if rec.Status == StatusApproved {
		if !rec.HasPendingUpdate {
			return ApproveResult{}, ErrNoPending
		}
		_, err = tx.ExecContext(ctx, `
			UPDATE nodes SET
				approved_node_name = draft_node_name,
				approved_contact = draft_contact,
				approved_purpose = draft_purpose,
				approved_audience = draft_audience,
				approved_at_ms = ?,
				approved_ip = draft_ip,
				has_pending_update = 0,
				reject_reason = '',
				updated_at_ms = ?
			WHERE node_id = ?`,
			nowMs, nowMs, rec.NodeID,
		)
		if err != nil {
			return ApproveResult{}, err
		}
		if err := insertAuditTx(ctx, tx, rec.NodeID, "update_approved", "admin", map[string]any{
			"old":  rec.Approved,
			"new":  rec.Draft,
			"code": rec.Code,
		}, "", nowMs); err != nil {
			return ApproveResult{}, err
		}
		updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
		if err != nil {
			return ApproveResult{}, err
		}
		if err := tx.Commit(); err != nil {
			return ApproveResult{}, err
		}
		s.invalidateRoomCache()
		return ApproveResult{Record: updated, WasUpdate: true}, nil
	}

	if rec.Status != StatusPending || rec.Draft.IsEmpty() {
		return ApproveResult{}, ErrNoPending
	}

	code, err := generateUniqueCodeTx(ctx, tx)
	if err != nil {
		return ApproveResult{}, err
	}
	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET
			status = ?, code = ?,
			approved_node_name = draft_node_name,
			approved_contact = draft_contact,
			approved_purpose = draft_purpose,
			approved_audience = draft_audience,
			approved_at_ms = ?,
			approved_ip = draft_ip,
			has_pending_update = 0,
			reject_reason = '',
			updated_at_ms = ?
		WHERE node_id = ?`,
		StatusApproved, code, nowMs, nowMs, rec.NodeID,
	)
	if err != nil {
		return ApproveResult{}, err
	}
	if err := insertAuditTx(ctx, tx, rec.NodeID, "approved", "admin", map[string]any{
		"code":     code,
		"approved": rec.Draft,
	}, "", nowMs); err != nil {
		return ApproveResult{}, err
	}
	updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
	if err != nil {
		return ApproveResult{}, err
	}
	if err := tx.Commit(); err != nil {
		return ApproveResult{}, err
	}
	s.invalidateRoomCache()
	return ApproveResult{Record: updated, WasUpdate: false}, nil
}

// Reject отклоняет ожидающую заявку или заявку на обновление (не останавливая уже одобренный узел).
func (s *Store) Reject(ctx context.Context, selector, reason string) (NodeRecord, bool, error) {
	resolved, err := s.ResolveSelector(ctx, selector)
	if err != nil {
		return NodeRecord{}, false, err
	}
	reason = strings.TrimSpace(reason)
	if reason == "" {
		reason = "rejected by relay administrator"
	}
	nowMs := time.Now().UnixMilli()

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return NodeRecord{}, false, err
	}
	defer func() { _ = tx.Rollback() }()

	rec, exists, err := getNodeByIDTx(ctx, tx, resolved.NodeID)
	if err != nil {
		return NodeRecord{}, false, err
	}
	if !exists {
		return NodeRecord{}, false, ErrNotFound
	}

	if rec.Status == StatusApproved {
		if !rec.HasPendingUpdate {
			return NodeRecord{}, false, ErrNoPending
		}
		_, err = tx.ExecContext(ctx, `
			UPDATE nodes SET
				has_pending_update = 0,
				reject_reason = ?,
				last_rejected_at_ms = ?,
				updated_at_ms = ?
			WHERE node_id = ?`,
			reason, nowMs, nowMs, rec.NodeID,
		)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if err := insertAuditTx(ctx, tx, rec.NodeID, "update_rejected", "admin", map[string]any{
			"reason":   reason,
			"rejected": rec.Draft,
		}, "", nowMs); err != nil {
			return NodeRecord{}, false, err
		}
		updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
		if err != nil {
			return NodeRecord{}, false, err
		}
		if err := tx.Commit(); err != nil {
			return NodeRecord{}, false, err
		}
		s.invalidateRoomCache()
		return updated, true, nil
	}

	if rec.Status != StatusPending {
		return NodeRecord{}, false, ErrNoPending
	}
	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET
			status = ?, code = NULL, reject_reason = ?, last_rejected_at_ms = ?, updated_at_ms = ?
		WHERE node_id = ?`,
		StatusRejected, reason, nowMs, nowMs, rec.NodeID,
	)
	if err != nil {
		return NodeRecord{}, false, err
	}
	if err := insertAuditTx(ctx, tx, rec.NodeID, "rejected", "admin", map[string]any{
		"reason":   reason,
		"rejected": rec.Draft,
	}, "", nowMs); err != nil {
		return NodeRecord{}, false, err
	}
	updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
	if err != nil {
		return NodeRecord{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return NodeRecord{}, false, err
	}
	s.invalidateRoomCache()
	return updated, false, nil
}

// Revoke отзывает одобрение узла, очищает его код и переводит в rejected.
func (s *Store) Revoke(ctx context.Context, selector, reason string) (NodeRecord, error) {
	resolved, err := s.ResolveSelector(ctx, selector)
	if err != nil {
		return NodeRecord{}, err
	}
	reason = strings.TrimSpace(reason)
	if reason == "" {
		reason = "access revoked by relay administrator"
	}
	nowMs := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return NodeRecord{}, err
	}
	defer func() { _ = tx.Rollback() }()

	rec, exists, err := getNodeByIDTx(ctx, tx, resolved.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if !exists {
		return NodeRecord{}, ErrNotFound
	}

	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET
			status = ?, code = NULL, has_pending_update = 0,
			reject_reason = ?, last_rejected_at_ms = ?, updated_at_ms = ?
		WHERE node_id = ?`,
		StatusRejected, reason, nowMs, nowMs, rec.NodeID,
	)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := insertAuditTx(ctx, tx, rec.NodeID, "revoked", "admin", map[string]any{
		"reason":   reason,
		"old_code": rec.Code,
	}, "", nowMs); err != nil {
		return NodeRecord{}, err
	}
	updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := tx.Commit(); err != nil {
		return NodeRecord{}, err
	}
	s.invalidateRoomCache()
	return updated, nil
}

// Ban блокирует узел навсегда (до Unban) и удаляет его код.
func (s *Store) Ban(ctx context.Context, selector, reason string) (NodeRecord, error) {
	resolved, err := s.ResolveSelector(ctx, selector)
	if err != nil {
		return NodeRecord{}, err
	}
	reason = strings.TrimSpace(reason)
	if reason == "" {
		reason = "banned by relay administrator"
	}
	nowMs := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return NodeRecord{}, err
	}
	defer func() { _ = tx.Rollback() }()

	rec, exists, err := getNodeByIDTx(ctx, tx, resolved.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if !exists {
		return NodeRecord{}, ErrNotFound
	}

	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET
			status = ?, code = NULL, has_pending_update = 0, ban_reason = ?, updated_at_ms = ?
		WHERE node_id = ?`,
		StatusBanned, reason, nowMs, rec.NodeID,
	)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := insertAuditTx(ctx, tx, rec.NodeID, "banned", "admin", map[string]any{
		"reason":   reason,
		"old_code": rec.Code,
	}, "", nowMs); err != nil {
		return NodeRecord{}, err
	}
	updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := tx.Commit(); err != nil {
		return NodeRecord{}, err
	}
	s.invalidateRoomCache()
	return updated, nil
}

// Unban снимает бан, возвращая узел в rejected для возможной переподачи.
func (s *Store) Unban(ctx context.Context, selector string) (NodeRecord, error) {
	resolved, err := s.ResolveSelector(ctx, selector)
	if err != nil {
		return NodeRecord{}, err
	}
	nowMs := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return NodeRecord{}, err
	}
	defer func() { _ = tx.Rollback() }()

	rec, exists, err := getNodeByIDTx(ctx, tx, resolved.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if !exists {
		return NodeRecord{}, ErrNotFound
	}
	if rec.Status != StatusBanned {
		return NodeRecord{}, errors.New("node is not banned")
	}

	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET status = ?, ban_reason = '', updated_at_ms = ? WHERE node_id = ?`,
		StatusRejected, nowMs, rec.NodeID,
	)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := insertAuditTx(ctx, tx, rec.NodeID, "unbanned", "admin", map[string]any{}, "", nowMs); err != nil {
		return NodeRecord{}, err
	}
	updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := tx.Commit(); err != nil {
		return NodeRecord{}, err
	}
	s.invalidateRoomCache()
	return updated, nil
}

// SetMaxClients обновляет лимит одновременных игроков для узла.
func (s *Store) SetMaxClients(ctx context.Context, selector string, maxClients int) (NodeRecord, error) {
	if maxClients <= 0 || maxClients > 4096 {
		return NodeRecord{}, errors.New("max_clients must be between 1 and 4096")
	}
	resolved, err := s.ResolveSelector(ctx, selector)
	if err != nil {
		return NodeRecord{}, err
	}
	nowMs := time.Now().UnixMilli()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return NodeRecord{}, err
	}
	defer func() { _ = tx.Rollback() }()

	rec, exists, err := getNodeByIDTx(ctx, tx, resolved.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if !exists {
		return NodeRecord{}, ErrNotFound
	}

	_, err = tx.ExecContext(ctx, `
		UPDATE nodes SET max_clients = ?, updated_at_ms = ? WHERE node_id = ?`,
		maxClients, nowMs, rec.NodeID,
	)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := insertAuditTx(ctx, tx, rec.NodeID, "limit_changed", "admin", map[string]any{
		"old_max_clients": rec.MaxClients,
		"new_max_clients": maxClients,
	}, "", nowMs); err != nil {
		return NodeRecord{}, err
	}
	updated, _, err := getNodeByIDTx(ctx, tx, rec.NodeID)
	if err != nil {
		return NodeRecord{}, err
	}
	if err := tx.Commit(); err != nil {
		return NodeRecord{}, err
	}
	s.invalidateRoomCache()
	return updated, nil
}

// ListNodes возвращает список узлов (с опциональным фильтром статуса).
func (s *Store) ListNodes(ctx context.Context, statusFilter string) ([]NodeRecord, error) {
	var (
		rows *sql.Rows
		err  error
	)
	filter := strings.ToLower(strings.TrimSpace(statusFilter))
	if filter == "" || filter == "all" {
		rows, err = s.readDB().QueryContext(ctx, selectNodeBase+` ORDER BY updated_at_ms DESC`)
	} else {
		rows, err = s.readDB().QueryContext(ctx, selectNodeBase+` WHERE status = ? ORDER BY updated_at_ms DESC`, filter)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []NodeRecord
	for rows.Next() {
		rec, err := scanNodeRows(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}

// ListPending возвращает как новые заявки (status='pending'), так и ожидающие обновления одобренных узлов.
func (s *Store) ListPending(ctx context.Context) ([]NodeRecord, error) {
	_ = purgeExpiredPendingDB(ctx, s.db, time.Now().UnixMilli())
	rows, err := s.readDB().QueryContext(ctx,
		selectNodeBase+` WHERE status = ? OR has_pending_update = 1 ORDER BY draft_submitted_at_ms ASC`,
		StatusPending,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []NodeRecord
	for rows.Next() {
		rec, err := scanNodeRows(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}

// ListAudit возвращает последние записи аудита по узлу.
func (s *Store) ListAudit(ctx context.Context, nodeID string, limit int) ([]AuditEntry, error) {
	if limit <= 0 {
		limit = 20
	}
	rows, err := s.readDB().QueryContext(ctx, `
		SELECT id, node_id, action, actor, details_json, remote_ip, created_at_ms
		FROM node_audit WHERE node_id = ? ORDER BY id DESC LIMIT ?`,
		nodeID, limit,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []AuditEntry
	for rows.Next() {
		var e AuditEntry
		if err := rows.Scan(&e.ID, &e.NodeID, &e.Action, &e.Actor, &e.DetailsJSON, &e.RemoteIP, &e.CreatedAtMs); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

const selectNodeBase = `
	SELECT
		node_id, public_key, status, COALESCE(code, ''),
		approved_node_name, approved_contact, approved_purpose, approved_audience,
		approved_at_ms, approved_ip,
		draft_node_name, draft_contact, draft_purpose, draft_audience,
		draft_hash, draft_submitted_at_ms, draft_ip,
		has_pending_update, reject_reason, ban_reason, max_clients,
		last_submit_at_ms, last_rejected_at_ms, last_seen_at_ms,
		created_at_ms, updated_at_ms
	FROM nodes`

type rowScanner interface {
	Scan(dest ...any) error
}

func scanNodeRow(r rowScanner) (NodeRecord, error) {
	var rec NodeRecord
	var pendingUpd int
	err := r.Scan(
		&rec.NodeID, &rec.PublicKey, &rec.Status, &rec.Code,
		&rec.Approved.NodeName, &rec.Approved.Contact, &rec.Approved.Purpose, &rec.Approved.Audience,
		&rec.ApprovedAtMs, &rec.ApprovedIP,
		&rec.Draft.NodeName, &rec.Draft.Contact, &rec.Draft.Purpose, &rec.Draft.Audience,
		&rec.DraftHash, &rec.DraftSubmittedMs, &rec.DraftIP,
		&pendingUpd, &rec.RejectReason, &rec.BanReason, &rec.MaxClients,
		&rec.LastSubmitAtMs, &rec.LastRejectedAtMs, &rec.LastSeenAtMs,
		&rec.CreatedAtMs, &rec.UpdatedAtMs,
	)
	rec.HasPendingUpdate = pendingUpd != 0
	return rec, err
}

func scanNodeRows(rows *sql.Rows) (NodeRecord, error) {
	return scanNodeRow(rows)
}

func getNodeByIDQuery(ctx context.Context, db *sql.DB, nodeID string) (NodeRecord, bool, error) {
	rec, err := scanNodeRow(db.QueryRowContext(ctx, selectNodeBase+` WHERE node_id = ?`, nodeID))
	if errors.Is(err, sql.ErrNoRows) {
		return NodeRecord{}, false, nil
	}
	if err != nil {
		return NodeRecord{}, false, err
	}
	return rec, true, nil
}

func getNodeByIDTx(ctx context.Context, tx *sql.Tx, nodeID string) (NodeRecord, bool, error) {
	rec, err := scanNodeRow(tx.QueryRowContext(ctx, selectNodeBase+` WHERE node_id = ?`, nodeID))
	if errors.Is(err, sql.ErrNoRows) {
		return NodeRecord{}, false, nil
	}
	if err != nil {
		return NodeRecord{}, false, err
	}
	return rec, true, nil
}

func countNewPendingTx(ctx context.Context, tx *sql.Tx) (int, error) {
	var n int
	err := tx.QueryRowContext(ctx,
		`SELECT COUNT(*) FROM nodes WHERE status = ?`,
		StatusPending,
	).Scan(&n)
	return n, err
}

func countUpdatePendingTx(ctx context.Context, tx *sql.Tx) (int, error) {
	var n int
	err := tx.QueryRowContext(ctx,
		`SELECT COUNT(*) FROM nodes WHERE status = ? AND has_pending_update = 1`,
		StatusApproved,
	).Scan(&n)
	return n, err
}

func countPendingByIPTx(ctx context.Context, tx *sql.Tx, limitIP string) (int, error) {
	var n int
	err := tx.QueryRowContext(ctx,
		`SELECT COUNT(*) FROM nodes WHERE status = ? AND draft_limit_ip = ?`,
		StatusPending, limitIP,
	).Scan(&n)
	return n, err
}

const auditRetention = 90 * 24 * time.Hour

func purgeExpiredPendingTx(ctx context.Context, tx *sql.Tx, nowMs int64) error {
	cutoff := nowMs - int64(defaultPendingTTL/time.Millisecond)
	_, err := tx.ExecContext(ctx, `
		DELETE FROM nodes
		WHERE status = ? AND approved_at_ms = 0 AND draft_submitted_at_ms > 0 AND draft_submitted_at_ms < ?`,
		StatusPending, cutoff,
	)
	return err
}

func purgeExpiredPendingDB(ctx context.Context, db *sql.DB, nowMs int64) error {
	if db == nil {
		return nil
	}
	cutoff := nowMs - int64(defaultPendingTTL/time.Millisecond)
	_, err := db.ExecContext(ctx, `
		DELETE FROM nodes
		WHERE status = ? AND approved_at_ms = 0 AND draft_submitted_at_ms > 0 AND draft_submitted_at_ms < ?`,
		StatusPending, cutoff,
	)
	return err
}

func purgeOldAuditDB(ctx context.Context, db *sql.DB, nowMs int64) error {
	if db == nil {
		return nil
	}
	cutoff := nowMs - int64(auditRetention/time.Millisecond)
	_, err := db.ExecContext(ctx, `
		DELETE FROM node_audit
		WHERE (created_at_ms > 0 AND created_at_ms < ?)
		   OR node_id NOT IN (SELECT node_id FROM nodes)`,
		cutoff,
	)
	return err
}

func isHexPrefix(s string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

func escapeLikePrefix(s string) string {
	return strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`).Replace(s)
}

func generateUniqueCodeTx(ctx context.Context, tx *sql.Tx) (string, error) {
	for attempt := 0; attempt < 64; attempt++ {
		code, err := e2e.GenerateRoomCode()
		if err != nil {
			return "", err
		}
		var exists int
		err = tx.QueryRowContext(ctx, `SELECT 1 FROM nodes WHERE code = ? LIMIT 1`, code).Scan(&exists)
		if errors.Is(err, sql.ErrNoRows) {
			return code, nil
		}
		if err != nil {
			return "", err
		}
	}
	return "", errors.New("failed to allocate unique room code after 64 tries")
}

func insertAuditTx(ctx context.Context, tx *sql.Tx, nodeID, action, actor string, details any, remoteIP string, nowMs int64) error {
	raw, err := json.Marshal(details)
	if err != nil {
		raw = []byte("{}")
	}
	_, err = tx.ExecContext(ctx, `
		INSERT INTO node_audit(node_id, action, actor, details_json, remote_ip, created_at_ms)
		VALUES (?, ?, ?, ?, ?, ?)`,
		nodeID, action, actor, string(raw), remoteIP, nowMs,
	)
	return err
}

func checkCooldown(nowMs, lastMs int64, cooldown time.Duration) error {
	if cooldown <= 0 || lastMs <= 0 {
		return nil
	}
	elapsed := time.Duration(nowMs-lastMs) * time.Millisecond
	if elapsed < cooldown {
		return &CooldownError{RetryAfter: cooldown - elapsed}
	}
	return nil
}

func maxInt64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
