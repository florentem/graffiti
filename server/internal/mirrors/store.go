package mirrors

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

type fileFormat struct {
	Servers map[string][]string `json:"servers"`
}

// Store управляет соответствием нормализованных адресов (зеркал) логическим серверам в mirrors.json.
type Store struct {
	mu      sync.RWMutex
	path    string
	servers map[string][]string // serverName -> отсортированный список нормализованных адресов
	reverse map[string]string   // normalizedAddr -> serverName
}

// NewStore загружает mirrors.json или создаёт пустое хранилище на диске.
func NewStore(path string) (*Store, error) {
	s := &Store{
		path:    path,
		servers: make(map[string][]string),
		reverse: make(map[string]string),
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *Store) load() error {
	raw, err := os.ReadFile(s.path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			if err := os.MkdirAll(filepath.Dir(s.path), 0o755); err != nil {
				return err
			}
			return s.saveLocked()
		}
		return err
	}

	raw = bytes.TrimPrefix(raw, []byte{0xEF, 0xBB, 0xBF})
	var data fileFormat
	if err := json.Unmarshal(raw, &data); err != nil {
		return fmt.Errorf("parse %s: %w", s.path, err)
	}

	s.servers = make(map[string][]string)
	s.reverse = make(map[string]string)
	for srvName, addrs := range data.Servers {
		name := strings.TrimSpace(srvName)
		if name == "" {
			continue
		}
		uniq := make(map[string]struct{}, len(addrs))
		var normalizedList []string
		for _, a := range addrs {
			norm, err := NormalizeAddress(a)
			if err != nil {
				return fmt.Errorf("mirror %q of server %q: %w", a, name, err)
			}
			if owner, exists := s.reverse[norm]; exists && owner != name {
				return fmt.Errorf("mirror conflict %s: assigned to servers %s and %s", norm, owner, name)
			}
			if _, seen := uniq[norm]; !seen {
				uniq[norm] = struct{}{}
				normalizedList = append(normalizedList, norm)
				s.reverse[norm] = name
			}
		}
		sort.Strings(normalizedList)
		s.servers[name] = normalizedList
	}
	return nil
}

// Resolve нормализует адрес клиента и возвращает логическое имя сервера.
func (s *Store) Resolve(rawAddr string) (serverName string, normalizedAddr string, ok bool) {
	norm, err := NormalizeAddress(rawAddr)
	if err != nil {
		return "", "", false
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	name, exists := s.reverse[norm]
	return name, norm, exists
}

// MaxAddressesPerServer bounds how many normalized addresses can map to a single logical server.
const MaxAddressesPerServer = 64

// Add добавляет одно или несколько зеркал логическому серверу (создаёт его при отсутствии).
func (s *Store) Add(serverName string, rawAddrs []string) ([]string, error) {
	name := strings.TrimSpace(serverName)
	if name == "" {
		return nil, errors.New("server name cannot be empty")
	}
	if len(rawAddrs) == 0 {
		return nil, errors.New("no addresses specified")
	}

	normalized := make([]string, 0, len(rawAddrs))
	for _, a := range rawAddrs {
		norm, err := NormalizeAddress(a)
		if err != nil {
			return nil, err
		}
		normalized = append(normalized, norm)
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	for _, norm := range normalized {
		if owner, exists := s.reverse[norm]; exists && owner != name {
			return nil, fmt.Errorf("address %s is already bound to server %q", norm, owner)
		}
	}

	existing := s.servers[name]
	set := make(map[string]struct{}, len(existing)+len(normalized))
	for _, e := range existing {
		set[e] = struct{}{}
	}
	pendingNew := 0
	for _, norm := range normalized {
		if _, ok := set[norm]; !ok {
			pendingNew++
		}
	}
	if len(set)+pendingNew > MaxAddressesPerServer {
		return nil, fmt.Errorf("server %q cannot exceed %d mirror addresses", name, MaxAddressesPerServer)
	}
	var added []string
	for _, norm := range normalized {
		if _, ok := set[norm]; !ok {
			set[norm] = struct{}{}
			s.reverse[norm] = name
			added = append(added, norm)
		}
	}

	updated := make([]string, 0, len(set))
	for addr := range set {
		updated = append(updated, addr)
	}
	sort.Strings(updated)
	s.servers[name] = updated

	if err := s.saveLocked(); err != nil {
		// Откатываем в памяти при ошибке записи.
		for _, norm := range added {
			delete(s.reverse, norm)
		}
		if len(existing) == 0 {
			delete(s.servers, name)
		} else {
			s.servers[name] = existing
		}
		return nil, err
	}
	return added, nil
}

// Remove удаляет указанные адреса (или все при removeAll=true) у логического сервера.
// Возвращает список реально удалённых нормализованных адресов.
func (s *Store) Remove(serverName string, rawAddrs []string, removeAll bool) ([]string, error) {
	name := strings.TrimSpace(serverName)
	if name == "" {
		return nil, errors.New("server name cannot be empty")
	}

	var targets map[string]struct{}
	if !removeAll {
		if len(rawAddrs) == 0 {
			return nil, errors.New("specify --ip <address> or --ip all")
		}
		targets = make(map[string]struct{}, len(rawAddrs))
		for _, a := range rawAddrs {
			norm, err := NormalizeAddress(a)
			if err != nil {
				return nil, err
			}
			targets[norm] = struct{}{}
		}
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	existing, ok := s.servers[name]
	if !ok {
		return nil, fmt.Errorf("logical server %q not found", name)
	}

	var removed []string
	var kept []string
	for _, addr := range existing {
		if removeAll {
			removed = append(removed, addr)
			continue
		}
		if _, match := targets[addr]; match {
			removed = append(removed, addr)
		} else {
			kept = append(kept, addr)
		}
	}

	if len(removed) == 0 {
		return nil, nil
	}

	for _, addr := range removed {
		delete(s.reverse, addr)
	}
	if len(kept) == 0 {
		delete(s.servers, name)
	} else {
		s.servers[name] = kept
	}

	if err := s.saveLocked(); err != nil {
		for _, addr := range removed {
			s.reverse[addr] = name
		}
		s.servers[name] = existing
		return nil, err
	}
	return removed, nil
}

// List возвращает копию карты серверов и их зеркал.
func (s *Store) List() map[string][]string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make(map[string][]string, len(s.servers))
	for k, v := range s.servers {
		cp := make([]string, len(v))
		copy(cp, v)
		out[k] = cp
	}
	return out
}

func (s *Store) saveLocked() error {
	payload := fileFormat{Servers: s.servers}
	raw, err := json.MarshalIndent(payload, "", "  ")
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".tmp-mirrors-*.json")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	defer func() { _ = os.Remove(tmpPath) }()
	if _, err := tmp.Write(raw); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpPath, s.path)
}
