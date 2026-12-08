package auth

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
	"time"

	"graffiti-server/internal/mojang"
)

// PlayerEntry описывает запись игрока (в whitelist.json или admins.json).
type PlayerEntry struct {
	UUID      string `json:"uuid"`
	Name      string `json:"name"`
	AddedAt   int64  `json:"added_at"`
	UpdatedAt int64  `json:"updated_at"`
}

type playerListFile struct {
	Entries []PlayerEntry `json:"entries"`
}

type playerListStore struct {
	mu         sync.RWMutex
	path       string
	label      string
	tmpPattern string
	byUUID     map[string]PlayerEntry
	byName     map[string]string // lowercase name -> canonical uuid
}

func newPlayerListStore(path, label, tmpPattern string) (*playerListStore, error) {
	s := &playerListStore{
		path:       path,
		label:      label,
		tmpPattern: tmpPattern,
		byUUID:     make(map[string]PlayerEntry),
		byName:     make(map[string]string),
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *playerListStore) load() error {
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
	var data playerListFile
	if err := json.Unmarshal(raw, &data); err != nil {
		return fmt.Errorf("parse %s: %w", s.path, err)
	}
	s.byUUID = make(map[string]PlayerEntry, len(data.Entries))
	s.byName = make(map[string]string, len(data.Entries))
	for _, e := range data.Entries {
		canonUUID, _, err := mojang.FormatUUID(e.UUID)
		if err != nil {
			return fmt.Errorf("%s %q: %w", s.label, e.UUID, err)
		}
		e.UUID = canonUUID
		s.byUUID[canonUUID] = e
		if e.Name != "" {
			s.byName[strings.ToLower(e.Name)] = canonUUID
		}
	}
	return nil
}

// Add добавляет игрока (или обновляет его ник, если UUID уже есть в списке).
func (s *playerListStore) Add(uuid, name string) (PlayerEntry, bool, error) {
	canonUUID, _, err := mojang.FormatUUID(uuid)
	if err != nil {
		return PlayerEntry{}, false, err
	}
	cleanName := strings.TrimSpace(name)
	if cleanName == "" {
		return PlayerEntry{}, false, errors.New("empty player username")
	}

	now := time.Now().Unix()

	s.mu.Lock()
	defer s.mu.Unlock()

	prev, existed := s.byUUID[canonUUID]
	entry := PlayerEntry{
		UUID:      canonUUID,
		Name:      cleanName,
		AddedAt:   now,
		UpdatedAt: now,
	}
	if existed {
		entry.AddedAt = prev.AddedAt
		if prev.Name != "" {
			oldKey := strings.ToLower(prev.Name)
			if owner, ok := s.byName[oldKey]; ok && owner == canonUUID {
				delete(s.byName, oldKey)
			}
		}
	}

	newKey := strings.ToLower(cleanName)
	prevNameOwner, hadPrevNameOwner := s.byName[newKey]

	s.byUUID[canonUUID] = entry
	s.byName[newKey] = canonUUID

	if err := s.saveLocked(); err != nil {
		if existed {
			s.byUUID[canonUUID] = prev
		} else {
			delete(s.byUUID, canonUUID)
		}
		if hadPrevNameOwner {
			s.byName[newKey] = prevNameOwner
		} else {
			delete(s.byName, newKey)
		}
		if existed && prev.Name != "" {
			s.byName[strings.ToLower(prev.Name)] = canonUUID
		}
		return PlayerEntry{}, false, err
	}
	return entry, !existed, nil
}

// RemoveByName удаляет игрока из списка по нику (без учёта регистра) или по UUID.
func (s *playerListStore) RemoveByName(nameOrUUID string) (PlayerEntry, bool, error) {
	trimmed := strings.TrimSpace(nameOrUUID)
	if trimmed == "" {
		return PlayerEntry{}, false, errors.New("empty player username")
	}
	key := strings.ToLower(trimmed)

	s.mu.Lock()
	defer s.mu.Unlock()

	uuid, ok := s.byName[key]
	if !ok {
		if canonUUID, _, err := mojang.FormatUUID(trimmed); err == nil {
			if _, exists := s.byUUID[canonUUID]; exists {
				uuid = canonUUID
				ok = true
			}
		}
	}
	if !ok {
		return PlayerEntry{}, false, nil
	}
	entry := s.byUUID[uuid]
	delete(s.byUUID, uuid)
	if entry.Name != "" {
		delete(s.byName, strings.ToLower(entry.Name))
	}

	if err := s.saveLocked(); err != nil {
		s.byUUID[uuid] = entry
		if entry.Name != "" {
			s.byName[strings.ToLower(entry.Name)] = uuid
		}
		return PlayerEntry{}, false, err
	}
	return entry, true, nil
}

// GetByUUID возвращает запись игрока по UUID, если он есть в списке.
func (s *playerListStore) GetByUUID(uuid string) (PlayerEntry, bool) {
	canonUUID, _, err := mojang.FormatUUID(uuid)
	if err != nil {
		return PlayerEntry{}, false
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	e, ok := s.byUUID[canonUUID]
	return e, ok
}

// RefreshName обновляет ник игрока в списке, если игрок сменил имя в Mojang.
func (s *playerListStore) RefreshName(uuid, currentName string) error {
	canonUUID, _, err := mojang.FormatUUID(uuid)
	if err != nil {
		return err
	}
	cleanName := strings.TrimSpace(currentName)
	if cleanName == "" {
		return nil
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	entry, ok := s.byUUID[canonUUID]
	if !ok || entry.Name == cleanName {
		return nil
	}
	prev := entry
	oldKey := strings.ToLower(entry.Name)
	if entry.Name != "" {
		if owner, ok := s.byName[oldKey]; ok && owner == canonUUID {
			delete(s.byName, oldKey)
		}
	}
	newKey := strings.ToLower(cleanName)
	prevNameOwner, hadPrevNameOwner := s.byName[newKey]
	entry.Name = cleanName
	entry.UpdatedAt = time.Now().Unix()
	s.byUUID[canonUUID] = entry
	s.byName[newKey] = canonUUID
	if err := s.saveLocked(); err != nil {
		s.byUUID[canonUUID] = prev
		if hadPrevNameOwner {
			s.byName[newKey] = prevNameOwner
		} else {
			delete(s.byName, newKey)
		}
		if prev.Name != "" {
			s.byName[oldKey] = canonUUID
		}
		return err
	}
	return nil
}

// List возвращает отсортированный по имени список записей.
func (s *playerListStore) List() []PlayerEntry {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]PlayerEntry, 0, len(s.byUUID))
	for _, e := range s.byUUID {
		out = append(out, e)
	}
	sort.Slice(out, func(i, j int) bool {
		return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name)
	})
	return out
}

func (s *playerListStore) saveLocked() error {
	entries := make([]PlayerEntry, 0, len(s.byUUID))
	for _, e := range s.byUUID {
		entries = append(entries, e)
	}
	sort.Slice(entries, func(i, j int) bool {
		return entries[i].UUID < entries[j].UUID
	})

	raw, err := json.MarshalIndent(playerListFile{Entries: entries}, "", "  ")
	if err != nil {
		return err
	}
	raw = append(raw, '\n')

	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, s.tmpPattern)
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
