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
