package auth

// AdminEntry описывает запись администратора в admins.json.
type AdminEntry = PlayerEntry

// AdminStore управляет списком администраторов граффити по UUID (независимо от whitelist.json).
type AdminStore struct {
	s *playerListStore
}

// NewAdminStore загружает admins.json или создаёт пустой файл.
func NewAdminStore(path string) (*AdminStore, error) {
	s, err := newPlayerListStore(path, "admins", ".tmp-admins-*.json")
	if err != nil {
		return nil, err
	}
	return &AdminStore{s: s}, nil
}

// Add добавляет администратора (или обновляет его ник, если UUID уже есть в admins.json).
func (a *AdminStore) Add(uuid, name string) (AdminEntry, bool, error) {
	return a.s.Add(uuid, name)
}

// RemoveByName удаляет администратора по нику (или UUID).
func (a *AdminStore) RemoveByName(nameOrUUID string) (AdminEntry, bool, error) {
	return a.s.RemoveByName(nameOrUUID)
}

// IsAdmin проверяет наличие прав администратора у UUID.
func (a *AdminStore) IsAdmin(uuid string) bool {
	if a == nil {
		return false
	}
	_, ok := a.s.GetByUUID(uuid)
	return ok
}

// RefreshName обновляет ник администратора, если игрок сменил имя в Mojang.
func (a *AdminStore) RefreshName(uuid, currentName string) error {
	if a == nil {
		return nil
	}
	return a.s.RefreshName(uuid, currentName)
}

// List возвращает отсортированный по имени список администраторов.
func (a *AdminStore) List() []AdminEntry {
	if a == nil {
		return nil
	}
	return a.s.List()
}
