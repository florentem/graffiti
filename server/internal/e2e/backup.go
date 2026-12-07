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

// BackupSQLite creates a consistent hot snapshot of a WAL-enabled SQLite database via VACUUM INTO.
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
	if info, statErr := os.Stat(absDest); statErr == nil {
		if info.IsDir() {
			return fmt.Errorf("backup destination %q is a directory", absDest)
		}
		return fmt.Errorf("backup destination %q already exists", absDest)
	} else if !errors.Is(statErr, os.ErrNotExist) {
		return fmt.Errorf("stat backup destination %q: %w", absDest, statErr)
	}

	if err := os.MkdirAll(filepath.Dir(absDest), 0o755); err != nil {
		return fmt.Errorf("create backup directory: %w", err)
	}
	if _, err := db.ExecContext(ctx, "VACUUM INTO ?", absDest); err != nil {
		return fmt.Errorf("sqlite vacuum into %q: %w", absDest, err)
	}
	if err := os.Chmod(absDest, 0o600); err != nil {
		return fmt.Errorf("chmod backup %q: %w", absDest, err)
	}
	return nil
}
