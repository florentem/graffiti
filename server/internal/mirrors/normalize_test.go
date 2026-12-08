package mirrors

import (
	"fmt"
	"path/filepath"
	"testing"
)

func TestNormalizeAddress(t *testing.T) {
	cases := []struct {
		in      string
		want    string
		wantErr bool
	}{
		{"Play.Pepeland.NET", "play.pepeland.net:25565", false},
		{"play.pepeland.net.", "play.pepeland.net:25565", false},
		{"PLAY.PEPELAND.NET.:25565", "play.pepeland.net:25565", false},
		{"play.pepeland.net:25566", "play.pepeland.net:25566", false},
		{"127.0.0.1", "127.0.0.1:25565", false},
		{"[::1]", "[::1]:25565", false},
		{"[::1]:25577", "[::1]:25577", false},
		{"[0:0:0:0:0:0:0:1]:25565", "[::1]:25565", false},
		{"[::ffff:1.2.3.4]:25565", "1.2.3.4:25565", false},
		{"::1", "[::1]:25565", false},
		{"", "", true},
		{"bad host", "", true},
		{"example.com:99999", "", true},
	}

	for _, tc := range cases {
		got, err := NormalizeAddress(tc.in)
		if tc.wantErr {
			if err == nil {
				t.Fatalf("NormalizeAddress(%q) ожидалась ошибка, получено %q", tc.in, got)
			}
			continue
		}
		if err != nil {
			t.Fatalf("NormalizeAddress(%q) ошибка: %v", tc.in, err)
		}
		if got != tc.want {
			t.Fatalf("NormalizeAddress(%q) = %q, ожидалось %q", tc.in, got, tc.want)
		}
	}
}

func TestStoreAddRemoveReload(t *testing.T) {
	path := filepath.Join(t.TempDir(), "mirrors.json")
	s, err := NewStore(path)
	if err != nil {
		t.Fatalf("NewStore: %v", err)
	}

	added, err := s.Add("pepeland", []string{"Pepeland.NET.", "alt.pepeland.net:25566"})
	if err != nil {
		t.Fatalf("Add: %v", err)
	}
	if len(added) != 2 {
		t.Fatalf("ожидалось 2 добавленных зеркала, получено %d", len(added))
	}

	srv, norm, ok := s.Resolve("PEPELAND.NET:25565")
	if !ok || srv != "pepeland" || norm != "pepeland.net:25565" {
		t.Fatalf("Resolve вернул ok=%v srv=%q norm=%q", ok, srv, norm)
	}

	// Повторная загрузка с диска.
	s2, err := NewStore(path)
	if err != nil {
		t.Fatalf("reload NewStore: %v", err)
	}
	if srv2, _, ok2 := s2.Resolve("alt.pepeland.net:25566"); !ok2 || srv2 != "pepeland" {
		t.Fatalf("после перезагрузки зеркало потеряно: ok=%v srv=%q", ok2, srv2)
	}

	removed, err := s2.Remove("pepeland", []string{"all"}, true)
	if err != nil || len(removed) != 2 {
		t.Fatalf("Remove all: removed=%v err=%v", removed, err)
	}
	if _, _, ok3 := s2.Resolve("pepeland.net:25565"); ok3 {
		t.Fatal("зеркало должно быть удалено")
	}

	tooMany := make([]string, MaxAddressesPerServer+1)
	for i := range tooMany {
		tooMany[i] = fmt.Sprintf("m%d.pepeland.net:25565", i)
	}
	if _, err := s2.Add("pepeland", tooMany); err == nil {
		t.Fatalf("expected error adding > %d mirror addresses to one server", MaxAddressesPerServer)
	}
}
