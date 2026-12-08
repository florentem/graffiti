package e2e

import (
	"container/list"
	"sync"
	"time"
)

const (
	// DefaultRateLimiterMaxBuckets caps in-memory per-IP buckets to avoid unbounded RAM/CPU under IP spray.
	DefaultRateLimiterMaxBuckets = 16384
	rateLimiterBucketTTL         = 10 * time.Minute
	rateLimiterMaxIdleEvictPerOp = 8
)

type ipBucketEntry struct {
	key       string
	tokens    float64
	lastCheck time.Time
}

// IPRateLimiter implements a bounded-memory, O(1)-amortized token-bucket rate limiter keyed by NormalizeIPLimitKey.
type IPRateLimiter struct {
	mu         sync.Mutex
	buckets    map[string]*list.Element
	order      *list.List // front = most recently seen, back = least recently seen
	maxBuckets int
	rate       float64 // tokens per second
	burst      float64
	nowFn      func() time.Time
}

// NewIPRateLimiter creates a per-IP token bucket limiter with bounded capacity (16384 entries).
func NewIPRateLimiter(perMin, burst int) *IPRateLimiter {
	return newIPRateLimiterWithConfig(perMin, burst, DefaultRateLimiterMaxBuckets, time.Now)
}

func newIPRateLimiterWithConfig(perMin, burst, maxBuckets int, nowFn func() time.Time) *IPRateLimiter {
	if perMin <= 0 {
		perMin = 1
	}
	if burst <= 0 {
		burst = 1
	}
	if maxBuckets <= 0 {
		maxBuckets = DefaultRateLimiterMaxBuckets
	}
	if nowFn == nil {
		nowFn = time.Now
	}
	return &IPRateLimiter{
		buckets:    make(map[string]*list.Element),
		order:      list.New(),
		maxBuckets: maxBuckets,
		rate:       float64(perMin) / 60.0,
		burst:      float64(burst),
		nowFn:      nowFn,
	}
}

func (l *IPRateLimiter) refillTokens(entry *ipBucketEntry, now time.Time) float64 {
	elapsed := now.Sub(entry.lastCheck).Seconds()
	if elapsed > 0 {
		entry.tokens += elapsed * l.rate
		if entry.tokens > l.burst {
			entry.tokens = l.burst
		}
		entry.lastCheck = now
	}
	return entry.tokens
}

// HasBudget reports whether rawIP currently has at least 1 token without consuming one or allocating an entry.
func (l *IPRateLimiter) HasBudget(rawIP string) bool {
	key := NormalizeIPLimitKey(rawIP)
	now := l.nowFn()
	l.mu.Lock()
	defer l.mu.Unlock()

	elem, ok := l.buckets[key]
	if !ok {
		return l.burst >= 1.0
	}
	entry := elem.Value.(*ipBucketEntry)
	elapsed := now.Sub(entry.lastCheck).Seconds()
	tokens := entry.tokens
	if elapsed > 0 {
		tokens += elapsed * l.rate
		if tokens > l.burst {
			tokens = l.burst
		}
	}
	return tokens >= 1.0
}

// Allow consumes 1 token for rawIP and returns false if the bucket is empty.
func (l *IPRateLimiter) Allow(rawIP string) bool {
	key := NormalizeIPLimitKey(rawIP)
	now := l.nowFn()
	l.mu.Lock()
	defer l.mu.Unlock()

	if elem, ok := l.buckets[key]; ok {
		l.order.MoveToFront(elem)
		entry := elem.Value.(*ipBucketEntry)
		if l.refillTokens(entry, now) < 1.0 {
			return false
		}
		entry.tokens -= 1.0
		return true
	}

	// Evict a small bounded batch of stale tail entries to keep CPU O(1) per insert.
	for swept := 0; swept < rateLimiterMaxIdleEvictPerOp; swept++ {
		back := l.order.Back()
		if back == nil {
			break
		}
		tail := back.Value.(*ipBucketEntry)
		if now.Sub(tail.lastCheck) <= rateLimiterBucketTTL {
			break
		}
		l.order.Remove(back)
		delete(l.buckets, tail.key)
	}
	for len(l.buckets) >= l.maxBuckets {
		back := l.order.Back()
		if back == nil {
			break
		}
		tail := back.Value.(*ipBucketEntry)
		l.order.Remove(back)
		delete(l.buckets, tail.key)
	}

	entry := &ipBucketEntry{
		key:       key,
		tokens:    l.burst,
		lastCheck: now,
	}
	l.buckets[key] = l.order.PushFront(entry)
	if entry.tokens < 1.0 {
		return false
	}
	entry.tokens -= 1.0
	return true
}
