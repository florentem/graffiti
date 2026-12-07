package auth

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"sync"
	"time"
)

// Session хранит короткоживущий токен в памяти (не сохраняется на диск и не пишется в логи).
type Session struct {
	Token           string
	UUID            string
	UUIDBytes       [16]byte
	Name            string
	MojangCheckedAt time.Time
	ExpiresAt       time.Time
	MaxValidUntil   time.Time
}

// SessionStore управляет краткоживущими токенами сессий в оперативной памяти.
type SessionStore struct {
	mu         sync.RWMutex
	ttl        time.Duration
	maxAge     time.Duration
	lastPruned time.Time
	byToken    map[string]*Session
	byUUID     map[string]map[string]struct{}
}

// NewSessionStore создаёт хранилище токенов в памяти.
func NewSessionStore(ttl, maxAge time.Duration) *SessionStore {
	return &SessionStore{
		ttl:     ttl,
		maxAge:  maxAge,
		byToken: make(map[string]*Session),
		byUUID:  make(map[string]map[string]struct{}),
	}
}

// Issue выпускает новый токен после успешной проверки Mojang hasJoined.
func (s *SessionStore) Issue(uuid string, uuidBytes [16]byte, name string) (Session, error) {
	var raw [32]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return Session{}, err
	}
	token := hex.EncodeToString(raw[:])
	now := time.Now()
	maxValid := now.Add(s.maxAge)
	exp := now.Add(s.ttl)
	if exp.After(maxValid) {
		exp = maxValid
	}

	sess := &Session{
		Token:           token,
		UUID:            uuid,
		UUIDBytes:       uuidBytes,
		Name:            name,
		MojangCheckedAt: now,
		ExpiresAt:       exp,
		MaxValidUntil:   maxValid,
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	if now.Sub(s.lastPruned) >= 30*time.Second || len(s.byToken) > 10000 {
		s.pruneLocked(now)
	}
	if existing := s.byUUID[uuid]; len(existing) >= maxSessionsPerUUID {
		for tok := range existing {
			if old, ok := s.byToken[tok]; ok && (now.After(old.ExpiresAt) || now.After(old.MaxValidUntil)) {
				s.deleteTokenLocked(tok, uuid)
			}
		}
		for len(s.byUUID[uuid]) >= maxSessionsPerUUID {
			oldestTok := ""
			var oldestExp, oldestChecked time.Time
			for tok := range s.byUUID[uuid] {
				cand := s.byToken[tok]
				if cand == nil {
					oldestTok = tok
					break
				}
				if oldestTok == "" ||
					cand.ExpiresAt.Before(oldestExp) ||
					(cand.ExpiresAt.Equal(oldestExp) && cand.MojangCheckedAt.Before(oldestChecked)) ||
					(cand.ExpiresAt.Equal(oldestExp) && cand.MojangCheckedAt.Equal(oldestChecked) && tok < oldestTok) {
					oldestTok = tok
					oldestExp = cand.ExpiresAt
					oldestChecked = cand.MojangCheckedAt
				}
			}
			if oldestTok == "" {
				break
			}
			s.deleteTokenLocked(oldestTok, uuid)
		}
	}
	s.byToken[token] = sess
	if s.byUUID[uuid] == nil {
		s.byUUID[uuid] = make(map[string]struct{})
	}
	s.byUUID[uuid][token] = struct{}{}
	return *sess, nil
}

// ValidateAndRefresh проверяет токен для данного UUID и продлевает TTL не дальше MaxValidUntil.
func (s *SessionStore) ValidateAndRefresh(uuid, token string) (Session, bool) {
	if uuid == "" || token == "" {
		return Session{}, false
	}
	now := time.Now()

	s.mu.Lock()
	defer s.mu.Unlock()
	if now.Sub(s.lastPruned) >= 30*time.Second {
		s.pruneLocked(now)
	}

	sess, ok := s.byToken[token]
	if !ok {
		return Session{}, false
	}
	if subtle.ConstantTimeCompare([]byte(sess.UUID), []byte(uuid)) != 1 {
		return Session{}, false
	}
	if now.After(sess.ExpiresAt) || now.After(sess.MaxValidUntil) {
		s.deleteTokenLocked(token, sess.UUID)
		return Session{}, false
	}

	newExp := now.Add(s.ttl)
	if newExp.After(sess.MaxValidUntil) {
		newExp = sess.MaxValidUntil
	}
	sess.ExpiresAt = newExp
	return *sess, true
}

// Touch продлевает TTL активного токена, не превышая 12-часовой потолок от проверки Mojang.
func (s *SessionStore) Touch(token string) (time.Time, bool) {
	if token == "" {
		return time.Time{}, false
	}
	now := time.Now()

	s.mu.Lock()
	defer s.mu.Unlock()

	sess, ok := s.byToken[token]
	if !ok || now.After(sess.ExpiresAt) || now.After(sess.MaxValidUntil) {
		return time.Time{}, false
	}
	newExp := now.Add(s.ttl)
	if newExp.After(sess.MaxValidUntil) {
		newExp = sess.MaxValidUntil
	}
	sess.ExpiresAt = newExp
	return newExp, true
}

// RevokeUUID отзывает все активные токены игрока (например, при удалении из whitelist).
func (s *SessionStore) RevokeUUID(uuid string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tokens := s.byUUID[uuid]
	for tok := range tokens {
		delete(s.byToken, tok)
	}
	delete(s.byUUID, uuid)
}

func (s *SessionStore) deleteTokenLocked(token, uuid string) {
	delete(s.byToken, token)
	if set := s.byUUID[uuid]; set != nil {
		delete(set, token)
		if len(set) == 0 {
			delete(s.byUUID, uuid)
		}
	}
}

func (s *SessionStore) pruneLocked(now time.Time) {
	s.lastPruned = now
	for tok, sess := range s.byToken {
		if now.After(sess.ExpiresAt) || now.After(sess.MaxValidUntil) {
			s.deleteTokenLocked(tok, sess.UUID)
		}
	}
}

// GenerateServerID генерирует случайный одноразовый serverId для Mojang joinServer.
func GenerateServerID() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}

const maxSessionsPerUUID = 8
