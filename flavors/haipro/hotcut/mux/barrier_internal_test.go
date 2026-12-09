package mux

import (
	"context"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/ring"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
)

// stubWorker is a mux-side worker whose peer never consumes anything.
func stubWorker(t *testing.T, ringBytes int) *worker {
	t.Helper()
	req, err := ring.Create("req-t", ringBytes)
	if err != nil {
		t.Fatal(err)
	}
	resp, err := ring.Create("resp-t", ringBytes)
	if err != nil {
		t.Fatal(err)
	}
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	conn := func(fd int) *net.UnixConn {
		f := os.NewFile(uintptr(fd), "pair")
		defer f.Close()
		c, err := net.FileConn(f)
		if err != nil {
			t.Fatal(err)
		}
		return c.(*net.UnixConn)
	}
	local, peer := conn(fds[0]), conn(fds[1])
	w := &worker{slot: "t", dx: wire.NewDuplex(req, resp, local), sendSem: make(chan struct{}, 1),
		marks: make(chan wire.Frame, 16), dead: make(chan struct{}), healthy: make(chan struct{})}
	t.Cleanup(func() {
		_ = w.dx.Close()
		_ = peer.Close()
		w.release()
	})
	return w
}

// fill pushes until not even an empty frame fits.
func fill(t *testing.T, m *Mux, w *worker) {
	t.Helper()
	for _, size := range []int{200, 0} {
		for i := 0; ; i++ {
			err := m.sendCtx(expired, w, wire.Frame{Type: wire.TData, Payload: make([]byte, size)}, false)
			if err != nil {
				if !stalled(err) {
					t.Fatal(err)
				}
				break
			}
			if i > 10000 {
				t.Fatal("ring never filled")
			}
		}
	}
}

// Red team P0-2: a barrier frame pushed into a ring the worker no longer
// drains is bounded by its deadline (SendContext), not an endless spin.
func TestBarrierIntoFullRingTimesOut(t *testing.T) {
	m := New(Config{Logf: t.Logf})
	w := stubWorker(t, 4096)
	fill(t, m, w)
	started := time.Now()
	err := m.barrier(w, wire.Frame{Type: wire.TQuiesce}, wire.TQuiesced, time.Now().Add(100*time.Millisecond))
	if err == nil || err.Error() != "MUX_BARRIER_TIMEOUT" {
		t.Fatalf("want MUX_BARRIER_TIMEOUT, got %v", err)
	}
	if took := time.Since(started); took > 600*time.Millisecond {
		t.Fatalf("barrier took %s", took)
	}
	// The same holds for the plain duplex API.
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if err := w.dx.SendContext(ctx, wire.Frame{Type: wire.TProbe}); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("SendContext on a full ring: %v", err)
	}
}

// Red team P2: a frame that is never pushed (too large, or the ring stayed
// full) must not stay in outstanding, or it would be replayed as if lost and
// delivered twice.
func TestSendUntracksFramesItCouldNotPush(t *testing.T) {
	m := New(Config{Logf: t.Logf})
	w := stubWorker(t, 4096)
	err := m.sendCtx(context.Background(), w, wire.Frame{Type: wire.TData, Payload: make([]byte, 4096)}, true)
	if !errors.Is(err, ring.ErrTooLarge) {
		t.Fatalf("want ErrTooLarge, got %v", err)
	}
	if len(w.outstanding) != 0 {
		t.Fatalf("a frame that can never fit must not be tracked: %d", len(w.outstanding))
	}
	if err := m.sendCtx(context.Background(), w, wire.Frame{Type: wire.TData, Payload: []byte("ok")}, true); err != nil {
		t.Fatal(err)
	}
	fill(t, m, w)
	before := len(w.outstanding)
	if err := m.sendWithin(w, wire.Frame{Type: wire.TData, Payload: []byte("late")}, true, 20*time.Millisecond); !errors.Is(err, errStalled) {
		t.Fatalf("want errStalled, got %v", err)
	}
	if len(w.outstanding) != before || before != 1 {
		t.Fatalf("a stalled frame must not stay tracked: before %d after %d", before, len(w.outstanding))
	}
}

// Red team P2: health is per activation. A worker re-activated by a rollback
// must answer the probe for the new token; the old answer does not count.
func TestHealthIsResetOnEveryActivation(t *testing.T) {
	w := &worker{healthy: make(chan struct{})}
	isHealthy := func() bool {
		select {
		case <-w.healthyChan():
			return true
		default:
			return false
		}
	}
	w.arm("t1")
	w.probeAnswered("t1")
	if !isHealthy() {
		t.Fatal("probe for the current token must count")
	}
	w.arm("t2")
	if isHealthy() {
		t.Fatal("a new activation must start unhealthy")
	}
	w.probeAnswered("t1")
	if isHealthy() {
		t.Fatal("a stale probe answer must not count")
	}
	w.probeAnswered("t2")
	w.probeAnswered("t2") // idempotent
	if !isHealthy() {
		t.Fatal("probe for t2 must count")
	}
}

// Red team P2: the supervisor's admin connection survives a reset (the call
// redials once instead of failing every later deploy).
func TestAdminRedialsAfterDisconnect(t *testing.T) {
	dir, err := os.MkdirTemp("/tmp", "hca")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "c.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	m := New(Config{Logf: t.Logf})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { _ = m.ServeControl(ctx, l) }()
	a, err := DialAdmin(context.Background(), path)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	_ = a.ctl.Conn.Close() // the connection breaks under the client
	if s, err := a.Status(); err != nil || s.Active != "" {
		t.Fatalf("status after a reset: %v %+v", err, s)
	}
	if _, err := a.Cutover("nope", 0); err == nil || !strings.Contains(err.Error(), "MUX_SLOT_NOT_ATTACHED") {
		t.Fatalf("a refusal is an answer, not a transport error: %v", err)
	}
	_ = a.Close()
	if _, err := a.Status(); err == nil {
		t.Fatal("no redial after Close")
	}
}
