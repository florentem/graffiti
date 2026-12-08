package auth

import (
	"os"
	"path/filepath"
	"testing"
)

func TestAdminStoreIndependentOfWhitelistAndPersists(t *testing.T) {
	dir := t.TempDir()
	wl, err := NewWhitelistStore(filepath.Join(dir, "whitelist.json"))
	if err != nil {
		t.Fatalf("NewWhitelistStore: %v", err)
	}
	adminsPath := filepath.Join(dir, "admins.json")
	admins, err := NewAdminStore(adminsPath)
	if err != nil {
		t.Fatalf("NewAdminStore: %v", err)
	}

	uuid := "11111111-1111-1111-1111-111111111111"
	entry, created, err := admins.Add(uuid, "Alex")
	if err != nil {
		t.Fatalf("admins.Add: %v", err)
	}
	if !created || entry.Name != "Alex" {
		t.Fatalf("неожиданный результат Add: created=%v entry=%+v", created, entry)
	}
	if !admins.IsAdmin(uuid) {
		t.Fatal("Alex должен быть администратором")
	}
	if _, inWL := wl.IsAllowed(uuid); inWL {
		t.Fatal("AdminStore не должен автоматически добавлять игрока в whitelist")
	}

	// Перезагрузка с диска + обновление ника.
	reloaded, err := NewAdminStore(adminsPath)
	if err != nil {
		t.Fatalf("reload NewAdminStore: %v", err)
	}
	if !reloaded.IsAdmin(uuid) {
		t.Fatal("после перезагрузки Alex должен оставаться администратором")
	}
	if err := reloaded.RefreshName(uuid, "AlexRenamed"); err != nil {
		t.Fatalf("RefreshName: %v", err)
	}
	list := reloaded.List()
	if len(list) != 1 || list[0].Name != "AlexRenamed" {
		t.Fatalf("ожидалось обновление ника, получено %+v", list)
	}

	removed, ok, err := reloaded.RemoveByName("alexrenamed")
	if err != nil || !ok || removed.UUID != uuid {
		t.Fatalf("RemoveByName: ok=%v err=%v removed=%+v", ok, err, removed)
	}
	if reloaded.IsAdmin(uuid) {
		t.Fatal("права администратора должны быть сняты после удаления")
	}

	// Verify Add/RefreshName rolls back in-memory maps cleanly if persistence fails.
	errPath := filepath.Join(t.TempDir(), "store.json")
	wlRollback, err := NewWhitelistStore(errPath)
	if err != nil {
		t.Fatalf("NewWhitelistStore: %v", err)
	}
	u1 := "11111111-1111-1111-1111-111111111111"
	u2 := "22222222-2222-2222-2222-222222222222"
	if _, _, err := wlRollback.Add(u1, "SharedName"); err != nil {
		t.Fatalf("Add u1: %v", err)
	}
	// Replace store.json with a non-empty directory so atomic os.Rename fails portably across OS/UID.
	if err := os.Remove(errPath); err == nil {
		_ = os.MkdirAll(filepath.Join(errPath, "blocker"), 0o700)
	}
	if err := wlRollback.RefreshName(u1, "RenamedFail"); err == nil {
		t.Fatal("expected RefreshName persistence failure")
	}
	if got, ok := wlRollback.IsAllowed(u1); !ok || got.Name != "SharedName" {
		t.Fatalf("expected rolled-back name SharedName after RefreshName error, got %+v", got)
	}
	if _, _, err := wlRollback.Add(u2, "SharedName"); err == nil {
		t.Fatal("expected Add u2 persistence failure")
	}
	if got, ok := wlRollback.IsAllowed(u2); ok {
		t.Fatalf("expected rolled-back u2 entry after Add error, got %+v", got)
	}
	wlRollback.s.mu.RLock()
	owner := wlRollback.s.byName["sharedname"]
	wlRollback.s.mu.RUnlock()
	if owner != u1 {
		t.Fatalf("expected byName[\"sharedname\"] preserved for %s, got %q", u1, owner)
	}
}
