package auth

import (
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
}
