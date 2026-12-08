package storage

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	_ "modernc.org/sqlite"

	"graffiti-server/internal/e2e"
)

// Store оборачивает подключение к SQLite и предоставляет операции хранения граффити и бэкендов.
type Store struct {
	db   *sql.DB
	roDB *sql.DB
}

// Open открывает базу SQLite, включает WAL и применяет миграции схемы.
func Open(ctx context.Context, dbPath string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o700); err != nil {
		return nil, fmt.Errorf("create database directory: %w", err)
	}

	dsn := e2e.BuildSQLiteURIDSN(dbPath, "_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)&_pragma=foreign_keys(ON)&_pragma=busy_timeout(5000)")
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open SQLite: %w", err)
	}

	// Сериализуем операции через одно соединение во избежание SQLITE_BUSY при параллельной записи.
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)

	if err := db.PingContext(ctx); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("ping SQLite: %w", err)
	}
	if runtime.GOOS != "windows" && dbPath != ":memory:" && !strings.HasPrefix(dbPath, "file::memory:") {
		_ = os.Chmod(dbPath, 0o600)
	}

	// Явно применяем PRAGMA на случай игнорирования параметров DSN драйвером.
	pragmas := []string{
		"PRAGMA journal_mode = WAL;",
		"PRAGMA synchronous = NORMAL;",
		"PRAGMA foreign_keys = ON;",
		"PRAGMA busy_timeout = 5000;",
	}
	for _, p := range pragmas {
		if _, err := db.ExecContext(ctx, p); err != nil {
			_ = db.Close()
			return nil, fmt.Errorf("apply %q: %w", p, err)
		}
	}

	if err := applyMigrations(ctx, db); err != nil {
		_ = db.Close()
		return nil, err
	}

	roDB, err := e2e.OpenReadOnlySQLite(ctx, dbPath)
	if err != nil {
		_ = db.Close()
		return nil, err
	}

	return &Store{db: db, roDB: roDB}, nil
}

func (s *Store) readDB() *sql.DB {
	if s.roDB != nil {
		return s.roDB
	}
	return s.db
}

// Close выполняет checkpoint WAL-журнала и корректно закрывает БД.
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

// BackupTo создаёт консистентный hot-снимок SQLite-базы узла через VACUUM INTO.
func (s *Store) BackupTo(ctx context.Context, destPath string) error {
	if s == nil {
		return fmt.Errorf("storage store is nil")
	}
	return e2e.BackupSQLite(ctx, s.db, destPath)
}
