package auth

import (
	"testing"
	"time"
)

func TestSessionTTLAndMaxAgeCap(t *testing.T) {
	store := NewSessionStore(30*time.Minute, 12*time.Hour)
	var ub [16]byte
	ub[0] = 1
	sess, err := store.Issue("11111111-1111-1111-1111-111111111111", ub, "Alex")
	if err != nil {
		t.Fatalf("Issue: %v", err)
	}

	// Потолок 12 часов от момента проверки Mojang.
	diff := sess.MaxValidUntil.Sub(sess.MojangCheckedAt)
	if diff < 11*time.Hour+59*time.Minute || diff > 12*time.Hour+time.Second {
		t.Fatalf("неожиданный потолок maxAge: %v", diff)
	}

	// Имитируем прошедшее время вплоть до maxAge: ValidateAndRefresh не должен продлевать дальше MaxValidUntil.
	store.mu.Lock()
	sPtr := store.byToken[sess.Token]
	sPtr.MaxValidUntil = time.Now().Add(5 * time.Minute)
	sPtr.ExpiresAt = time.Now().Add(1 * time.Minute)
	store.mu.Unlock()

	refreshed, ok := store.ValidateAndRefresh(sess.UUID, sess.Token)
	if !ok {
		t.Fatal("токен должен быть валиден")
	}
	if refreshed.ExpiresAt.After(refreshed.MaxValidUntil) {
		t.Fatalf("ExpiresAt (%v) превысил MaxValidUntil (%v)", refreshed.ExpiresAt, refreshed.MaxValidUntil)
	}

	// Чужой UUID отклоняется.
	if _, ok := store.ValidateAndRefresh("22222222-2222-2222-2222-222222222222", sess.Token); ok {
		t.Fatal("токен не должен подходить к чужому UUID")
	}

	// Отзыв по UUID.
	store.RevokeUUID(sess.UUID)
	if _, ok := store.ValidateAndRefresh(sess.UUID, sess.Token); ok {
		t.Fatal("токен должен быть отозван после RevokeUUID")
	}
}

func TestSessionStorePerUUIDTokenCap(t *testing.T) {
	store := NewSessionStore(30*time.Minute, 12*time.Hour)
	var ub [16]byte
	ub[0] = 7
	uuid := "33333333-3333-3333-3333-333333333333"

	issued := make([]Session, 0, maxSessionsPerUUID+2)
	base := time.Now()
	for i := 0; i < maxSessionsPerUUID+2; i++ {
		sess, err := store.Issue(uuid, ub, "Steve")
		if err != nil {
			t.Fatalf("Issue %d: %v", i, err)
		}
		store.mu.Lock()
		ptr := store.byToken[sess.Token]
		ptr.MojangCheckedAt = base.Add(time.Duration(i) * time.Second)
		ptr.ExpiresAt = base.Add(30*time.Minute + time.Duration(i)*time.Second)
		store.mu.Unlock()
		issued = append(issued, sess)
	}

	store.mu.Lock()
	count := len(store.byUUID[uuid])
	store.mu.Unlock()
	if count != maxSessionsPerUUID {
		t.Fatalf("expected %d active sessions for UUID, got %d", maxSessionsPerUUID, count)
	}

	// Oldest two sessions should have been evicted; remaining newest 8 stay valid.
	for i, sess := range issued {
		_, ok := store.ValidateAndRefresh(uuid, sess.Token)
		if i < 2 && ok {
			t.Fatalf("expected oldest session %d to be evicted", i)
		}
		if i >= 2 && !ok {
			t.Fatalf("expected newer session %d to remain valid", i)
		}
	}
}
