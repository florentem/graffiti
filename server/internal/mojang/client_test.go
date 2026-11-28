package mojang

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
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
