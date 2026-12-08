package e2e

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// BuildSQLiteURIDSN safely constructs a file: URI DSN for SQLite, escaping path characters (?, #, %)
// and normalizing path separators across platforms.
func BuildSQLiteURIDSN(dbPath, query string) string {
	trimmed := strings.TrimSpace(dbPath)
	slashed := filepath.ToSlash(trimmed)
	replacer := strings.NewReplacer("%", "%25", "?", "%3F", "#", "%23")
	escaped := replacer.Replace(slashed)
	if query == "" {
		return "file:" + escaped
	}
	return "file:" + escaped + "?" + query
}

// BackupSQLite creates a consistent hot snapshot of a WAL-enabled SQLite database via VACUUM INTO.
// The snapshot is staged in a private 0700 temp directory with 0600 permissions before atomic rename.
func BackupSQLite(ctx context.Context, db *sql.DB, destPath string) error {
	if db == nil {
		return errors.New("database is not open")
	}
	trimmed := strings.TrimSpace(destPath)
	if trimmed == "" {
		return errors.New("backup destination path cannot be empty")
	}
	absDest, err := filepath.Abs(trimmed)
	if err != nil {
		return fmt.Errorf("resolve backup path %q: %w", trimmed, err)
	}
	if info, statErr := os.Lstat(absDest); statErr == nil {
		if info.IsDir() {
			return fmt.Errorf("backup destination %q is a directory", absDest)
		}
		return fmt.Errorf("backup destination %q already exists", absDest)
	} else if !errors.Is(statErr, os.ErrNotExist) {
		return fmt.Errorf("stat backup destination %q: %w", absDest, statErr)
	}

	destDir := filepath.Dir(absDest)
	if err := os.MkdirAll(destDir, 0o700); err != nil {
		return fmt.Errorf("create backup directory: %w", err)
	}
	tmpDir, err := os.MkdirTemp(destDir, ".graffiti-backup-*")
	if err != nil {
		return fmt.Errorf("create staging backup directory: %w", err)
	}
	defer func() { _ = os.RemoveAll(tmpDir) }()

	tmpFile := filepath.Join(tmpDir, "snapshot.db")
	if _, err := db.ExecContext(ctx, "VACUUM INTO ?", tmpFile); err != nil {
		return fmt.Errorf("sqlite vacuum into %q: %w", absDest, err)
	}
	if err := os.Chmod(tmpFile, 0o600); err != nil {
		return fmt.Errorf("chmod backup %q: %w", absDest, err)
	}
	// Re-check destination before moving to avoid clobbering a file or symlink created concurrently.
	if _, statErr := os.Lstat(absDest); statErr == nil {
		return fmt.Errorf("backup destination %q already exists", absDest)
	} else if !errors.Is(statErr, os.ErrNotExist) {
		return fmt.Errorf("stat backup destination %q: %w", absDest, statErr)
	}
	if err := os.Rename(tmpFile, absDest); err != nil {
		return fmt.Errorf("move backup into %q: %w", absDest, err)
	}
	return nil
}

// OpenReadOnlySQLite opens a concurrent read-only pool over an initialized WAL SQLite database.
func OpenReadOnlySQLite(ctx context.Context, dbPath string) (*sql.DB, error) {
	trimmed := strings.TrimSpace(dbPath)
	if trimmed == "" || trimmed == ":memory:" || strings.HasPrefix(trimmed, "file::memory:") {
		return nil, nil
	}
	dsn := BuildSQLiteURIDSN(trimmed, "mode=ro&_pragma=query_only(ON)&_pragma=foreign_keys(ON)&_pragma=busy_timeout(5000)")
	roDB, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open read-only SQLite: %w", err)
	}
	roDB.SetMaxOpenConns(4)
	roDB.SetMaxIdleConns(4)
	if err := roDB.PingContext(ctx); err != nil {
		_ = roDB.Close()
		return nil, fmt.Errorf("ping read-only SQLite: %w", err)
	}
	return roDB, nil
}
