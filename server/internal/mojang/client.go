package mojang

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

var (
	// ErrNotFound is returned when a Mojang profile or session is not found.
	ErrNotFound = errors.New("Mojang profile or session not found")
)

// Profile представляет верифицированный профиль игрока Mojang.
type Profile struct {
	UUID     string // Формат с дефисами: xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx
	UUIDByte [16]byte
	Name     string
}

type cachedProfile struct {
	profile   Profile
	expiresAt time.Time
}

// Client обращается к Mojang API (profiles и sessionserver) с кэшем и ретраями при rate limit.
type Client struct {
	httpClient     *http.Client
	sessionBaseURL string
	apiBaseURL     string
	cacheTTL       time.Duration

	mu           sync.RWMutex
	profileCache map[string]cachedProfile
}

// NewClient создаёт клиент Mojang API с заданными URL и TTL кэша профилей.
func NewClient(sessionBaseURL, apiBaseURL string, cacheTTL time.Duration) *Client {
	return &Client{
		httpClient: &http.Client{
			Timeout: 10 * time.Second,
		},
		sessionBaseURL: strings.TrimRight(sessionBaseURL, "/"),
		apiBaseURL:     strings.TrimRight(apiBaseURL, "/"),
		cacheTTL:       cacheTTL,
		profileCache:   make(map[string]cachedProfile),
	}
}

type mojangResponse struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// LookupUUID получает настоящий UUID и актуальный ник игрока по его имени через api.mojang.com.
func (c *Client) LookupUUID(ctx context.Context, username string) (Profile, error) {
	name := strings.TrimSpace(username)
	if name == "" {
		return Profile{}, errors.New("empty player username")
	}
	key := strings.ToLower(name)

	if c.cacheTTL > 0 {
		c.mu.RLock()
		if entry, ok := c.profileCache[key]; ok && time.Now().Before(entry.expiresAt) {
			c.mu.RUnlock()
			return entry.profile, nil
		}
		c.mu.RUnlock()
	}

	endpoint := fmt.Sprintf("%s/users/profiles/minecraft/%s", c.apiBaseURL, url.PathEscape(name))
	prof, err := c.fetchProfile(ctx, endpoint)
	if err != nil {
		return Profile{}, err
	}

	if c.cacheTTL > 0 {
		now := time.Now()
		c.mu.Lock()
		if len(c.profileCache) >= 512 {
			for k, v := range c.profileCache {
				if !now.Before(v.expiresAt) {
					delete(c.profileCache, k)
				}
			}
			for k := range c.profileCache {
				if len(c.profileCache) < 512 {
					break
				}
				delete(c.profileCache, k)
			}
		}
		c.profileCache[key] = cachedProfile{
			profile:   prof,
			expiresAt: now.Add(c.cacheTTL),
		}
		c.mu.Unlock()
	}
	return prof, nil
}

// HasJoined проверяет через sessionserver.mojang.com, что игрок действительно авторизовался с данным serverId.
func (c *Client) HasJoined(ctx context.Context, username, serverID string) (Profile, error) {
	name := strings.TrimSpace(username)
	if name == "" || serverID == "" {
		return Profile{}, errors.New("empty username or serverId")
	}
	endpoint := fmt.Sprintf("%s/session/minecraft/hasJoined?username=%s&serverId=%s",
		c.sessionBaseURL,
		url.QueryEscape(name),
		url.QueryEscape(serverID),
	)
	return c.fetchProfile(ctx, endpoint)
}

func (c *Client) fetchProfile(ctx context.Context, endpoint string) (Profile, error) {
	const maxAttempts = 4
	backoff := 300 * time.Millisecond

	for attempt := 1; attempt <= maxAttempts; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return Profile{}, err
		}
		req.Header.Set("Accept", "application/json")
		req.Header.Set("User-Agent", "graffiti-server/1.0")

		resp, err := c.httpClient.Do(req)
		if err != nil {
			if attempt == maxAttempts {
				return Profile{}, fmt.Errorf("Mojang API request failed: %w", err)
			}
			if err := sleepCtx(ctx, backoff); err != nil {
				return Profile{}, err
			}
			backoff *= 2
			continue
		}

		body, readErr := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
		_ = resp.Body.Close()
		if readErr != nil {
			if attempt == maxAttempts {
				return Profile{}, readErr
			}
			if err := sleepCtx(ctx, backoff); err != nil {
				return Profile{}, err
			}
			backoff *= 2
			continue
		}

		if resp.StatusCode == http.StatusNoContent || resp.StatusCode == http.StatusNotFound {
			return Profile{}, ErrNotFound
		}

		if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500 {
			if attempt == maxAttempts {
				return Profile{}, fmt.Errorf("Mojang API returned HTTP %d", resp.StatusCode)
			}
			wait := backoff
			if ra := resp.Header.Get("Retry-After"); ra != "" {
				if secs, convErr := strconv.Atoi(ra); convErr == nil && secs > 0 && secs <= 15 {
					wait = time.Duration(secs) * time.Second
				}
			}
			if err := sleepCtx(ctx, wait); err != nil {
				return Profile{}, err
			}
			backoff *= 2
			continue
		}

		if resp.StatusCode != http.StatusOK {
			return Profile{}, fmt.Errorf("unexpected Mojang API status: HTTP %d", resp.StatusCode)
		}

		var mr mojangResponse
		if err := json.Unmarshal(body, &mr); err != nil {
			return Profile{}, fmt.Errorf("parse Mojang API response: %w", err)
		}
		uuidStr, uuidBytes, err := FormatUUID(mr.ID)
		if err != nil {
			return Profile{}, err
		}
		return Profile{
			UUID:     uuidStr,
			UUIDByte: uuidBytes,
			Name:     mr.Name,
		}, nil
	}

	return Profile{}, errors.New("exceeded Mojang API retry attempts")
}

func sleepCtx(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// FormatUUID преобразует 32-символьный или дефисный UUID в канонический вид с дефисами и [16]byte.
func FormatUUID(raw string) (string, [16]byte, error) {
	var out [16]byte
	clean := strings.ToLower(strings.ReplaceAll(strings.TrimSpace(raw), "-", ""))
	if len(clean) != 32 {
		return "", out, fmt.Errorf("invalid UUID %q", raw)
	}
	b, err := hex.DecodeString(clean)
	if err != nil || len(b) != 16 {
		return "", out, fmt.Errorf("invalid hex UUID %q", raw)
	}
	copy(out[:], b)
	formatted := fmt.Sprintf("%s-%s-%s-%s-%s",
		clean[0:8], clean[8:12], clean[12:16], clean[16:20], clean[20:32],
	)
	return formatted, out, nil
}
