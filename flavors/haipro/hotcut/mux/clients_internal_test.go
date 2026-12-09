package mux

import (
	"sync/atomic"
	"testing"
)

// A client is never visible to the worker reader without its onSlow: the
// callback is fixed inside open(), before the client enters m.conns, so the
// reader's deliver() never races the HTTP handler on it. (The race detector
// cannot see the old race end to end, because fd writes and reads count as
// synchronization for it, so this guards the ordering structurally.)
func TestOpenPublishesClientWithOnSlow(t *testing.T) {
	m := New(Config{ClientBuffer: 1, Logf: t.Logf})
	var slow atomic.Int32
	c, err := m.open("ws", "/x", func() { slow.Add(1) })
	if err != nil {
		t.Fatal(err)
	}
	m.connMu.RLock()
	published := m.conns[c.id]
	m.connMu.RUnlock()
	if published == nil || published.onSlow == nil {
		t.Fatal("client published without its onSlow callback")
	}
	published.deliver([]byte("1"), false) // fills the buffer of 1
	published.deliver([]byte("2"), false) // overflows: the client is too slow
	if slow.Load() != 1 {
		t.Fatalf("overflow must call onSlow once, got %d", slow.Load())
	}
	m.forget(c)
	published.deliver([]byte("3"), false)
	if slow.Load() != 1 {
		t.Fatal("a forgotten client must not be signalled again")
	}
	// Plain HTTP passes no callback: overflow is simply dropped.
	h, err := m.open("http", "/rpc", nil)
	if err != nil {
		t.Fatal(err)
	}
	h.deliver([]byte("a"), false)
	h.deliver([]byte("b"), false)
}
