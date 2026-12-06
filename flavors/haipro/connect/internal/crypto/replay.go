package crypto

import (
	"sync"
	"time"
)

// ReplayCache remembers single-use values (DPoP jti, bootstrap codes) until
// they expire. When full it evicts expired entries first and otherwise
// refuses new ones (fail closed) rather than forgetting live entries.
type ReplayCache struct {
	mu      sync.Mutex
	max     int
	entries map[string]time.Time
	now     func() time.Time
}

// NewReplayCache returns a cache bounded to max live entries.
func NewReplayCache(max int) *ReplayCache {
	return &ReplayCache{max: max, entries: make(map[string]time.Time), now: time.Now}
}

// Add records key until expires; false when the key is already present (a
// replay) or the cache is full of live entries.
func (c *ReplayCache) Add(key string, expires time.Time) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	if until, ok := c.entries[key]; ok && until.After(now) {
		return false
	}
	if len(c.entries) >= c.max {
		for k, until := range c.entries {
			if !until.After(now) {
				delete(c.entries, k)
			}
		}
		if len(c.entries) >= c.max {
			return false
		}
	}
	c.entries[key] = expires
	return true
}

// Len reports the number of tracked entries (expired ones included until pruned).
func (c *ReplayCache) Len() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.entries)
}
