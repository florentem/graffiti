package auth

// WhitelistEntry описывает запись игрока в whitelist.json.
type WhitelistEntry = PlayerEntry

// WhitelistStore управляет списком доступа по UUID с хранением в whitelist.json.
type WhitelistStore struct {
	s *playerListStore
}

// NewWhitelistStore загружает whitelist.json или создаёт пустой файл.
func NewWhitelistStore(path string) (*WhitelistStore, error) {
	s, err := newPlayerListStore(path, "whitelist", ".tmp-whitelist-*.json")
	if err != nil {
		return nil, err
	}
	return &WhitelistStore{s: s}, nil
}

// Add добавляет игрока (или обновляет его ник, если UUID уже есть в whitelist).
func (w *WhitelistStore) Add(uuid, name string) (WhitelistEntry, bool, error) {
	return w.s.Add(uuid, name)
}

// RemoveByName удаляет игрока из whitelist по нику (без учёта регистра).
func (w *WhitelistStore) RemoveByName(name string) (WhitelistEntry, bool, error) {
	return w.s.RemoveByName(name)
}

// IsAllowed проверяет доступ игрока по UUID.
func (w *WhitelistStore) IsAllowed(uuid string) (WhitelistEntry, bool) {
	return w.s.GetByUUID(uuid)
}

// RefreshName обновляет ник игрока в whitelist, если игрок сменил имя в Mojang.
func (w *WhitelistStore) RefreshName(uuid, currentName string) error {
	return w.s.RefreshName(uuid, currentName)
}

// List возвращает отсортированный по имени список записей whitelist.
func (w *WhitelistStore) List() []WhitelistEntry {
	return w.s.List()
}
