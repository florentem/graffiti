package mojang

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestMojangRetryAndCache(t *testing.T) {
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := hits.Add(1)
		if n == 1 {
			w.Header().Set("Retry-After", "1")
			w.WriteHeader(http.StatusTooManyRequests)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]string{
			"id":   "11111111111111111111111111111111",
			"name": "Notch",
		})
	}))
	defer srv.Close()

	c := NewClient(srv.URL, srv.URL, time.Minute)
	prof, err := c.LookupUUID(context.Background(), "Notch")
	if err != nil {
		t.Fatalf("LookupUUID: %v", err)
	}
	if prof.UUID != "11111111-1111-1111-1111-111111111111" {
		t.Fatalf("неожиданный UUID: %q", prof.UUID)
	}
	if hits.Load() != 2 {
		t.Fatalf("ожидалось 2 запроса с ретраем 429, было %d", hits.Load())
	}

	// Повторный LookupUUID должен взяться из кэша без нового HTTP-запроса.
	if _, err := c.LookupUUID(context.Background(), "notch"); err != nil {
		t.Fatalf("cached LookupUUID: %v", err)
	}
	if hits.Load() != 2 {
		t.Fatalf("ожидалось попадание в кэш, но hits=%d", hits.Load())
	}
}

func TestMojangNegativeCacheAndConcurrencySemaphore(t *testing.T) {
	var hits atomic.Int32
	var inFlight atomic.Int32
	var maxInFlight atomic.Int32

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cur := inFlight.Add(1)
		for {
			prev := maxInFlight.Load()
			if cur <= prev || maxInFlight.CompareAndSwap(prev, cur) {
				break
			}
		}
		defer inFlight.Add(-1)

		hits.Add(1)
		if r.URL.Path == "/session/minecraft/hasJoined" && r.URL.Query().Get("username") == "Missing" {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		if r.URL.Path == "/users/profiles/minecraft/NoSuchUser" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		time.Sleep(25 * time.Millisecond)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	c := NewClient(srv.URL, srv.URL, time.Minute)

	// HasJoined MUST NOT negative-cache 204 No Content (transient Mojang replication/retry race).
	if _, err := c.HasJoined(context.Background(), "Missing", "srv-1"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound, got %v", err)
	}
	if _, err := c.HasJoined(context.Background(), "missing", "srv-1"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound on repeat HasJoined, got %v", err)
	}
	if hits.Load() != 2 {
		t.Fatalf("expected HasJoined NOT to negative-cache 204 (2 HTTP requests), got %d", hits.Load())
	}

	// Negative cache for LookupUUID (404 Not Found).
	if _, err := c.LookupUUID(context.Background(), "NoSuchUser"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound, got %v", err)
	}
	if _, err := c.LookupUUID(context.Background(), "nosuchuser"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected cached ErrNotFound, got %v", err)
	}
	if hits.Load() != 3 {
		t.Fatalf("expected LookupUUID negative cache hit (total 3 HTTP requests), got %d", hits.Load())
	}

	// Concurrency semaphore cap (32 concurrent distinct HasJoined requests <= maxConcurrentRequests).
	var wg sync.WaitGroup
	for i := 0; i < 32; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			_, _ = c.HasJoined(context.Background(), "Player", string(rune('a'+idx))+"-sid")
		}(i)
	}
	wg.Wait()
	if maxInFlight.Load() > maxConcurrentRequests {
		t.Fatalf("max concurrent Mojang HTTP calls exceeded %d: got %d", maxConcurrentRequests, maxInFlight.Load())
	}
}
