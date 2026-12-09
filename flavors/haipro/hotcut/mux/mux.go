// Package mux is broker-mux: the thin, long-lived process that terminates
// every external long connection (WebSocket, SSE, plain HTTP) and owns the
// connection table, so the worker behind it can be replaced without a single
// client noticing.
//
// It does no business logic and never changes: it moves opaque frames
// between client sockets and the active worker's shared rings, queues frames
// while a cutover is in progress, and runs the cutover barrier:
//
//	pause dispatch ─► wait until no Send to the old worker is mid-flight
//	─► TQuiesce (in-band, after every data frame) ─► old finishes, commits, closes writes ─► TQuiesced
//	─► TActivate(token) to the warm standby ─► TActive (it may open write transactions only now)
//	─► flip the active pointer, re-announce live connections, flush the queue in order ─► resume
//	─► TProbe(token) ─► TProbeOK: healthy (the supervisor's 3 s watchdog waits for this)
//
// The barrier frames travel through the same ring as the data, so "everything
// before the barrier is done" needs no extra bookkeeping (a Chandy–Lamport
// style marker). Frames a worker has not acknowledged when it dies are put
// back at the head of the queue and replayed to the next active worker
// (at-least-once after a crash; exactly once across a planned cutover).
//
// There is no SO_REUSEPORT and no eBPF socket steering: the client sockets
// never move, only the frames do.
package mux

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"os"
	"sort"
	"sync"
	"sync/atomic"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/ring"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
)

// FlagReplay marks a TOpen that re-announces a connection opened before the
// worker became active.
const FlagReplay byte = 2

// Config tunes a Mux.
type Config struct {
	// RingBytes is the data capacity of each ring (default 4 MiB).
	RingBytes int
	// PendingLimit bounds frames queued while no worker is active (default 1<<17).
	PendingLimit int
	// BarrierTimeout bounds the wait for TQuiesced / TActive (default 2 s).
	BarrierTimeout time.Duration
	// ClientBuffer bounds messages queued towards one client (default 4096).
	ClientBuffer int
	Logf         func(format string, args ...any)
}

// Mux is the connection-terminating front.
type Mux struct {
	cfg Config

	mu       sync.Mutex
	cond     *sync.Cond
	workers  map[string]*worker
	active   *worker
	paused   bool
	pending  []wire.Frame
	epoch    uint64
	cutMu    sync.Mutex
	lastCut  CutoverResult
	cutCount int
	kicking  bool // a background flush is retrying a stalled queue (guarded by mu)

	connMu   sync.RWMutex
	conns    map[uint64]*client
	nextConn atomic.Uint64
	nextID   atomic.Uint64

	dropped atomic.Int64 // frames refused because the queue was full
}

// New returns an idle mux; attach workers with ServeControl.
func New(cfg Config) *Mux {
	if cfg.RingBytes == 0 {
		cfg.RingBytes = 4 << 20
	}
	if cfg.PendingLimit == 0 {
		cfg.PendingLimit = 1 << 17
	}
	if cfg.BarrierTimeout == 0 {
		cfg.BarrierTimeout = 2 * time.Second
	}
	if cfg.ClientBuffer == 0 {
		cfg.ClientBuffer = 4096
	}
	m := &Mux{cfg: cfg, workers: map[string]*worker{}, conns: map[uint64]*client{}}
	m.cond = sync.NewCond(&m.mu)
	return m
}

func (m *Mux) logf(format string, args ...any) {
	if m.cfg.Logf != nil {
		m.cfg.Logf(format, args...)
	} else {
		log.Printf(format, args...)
	}
}

type worker struct {
	slot, build string
	pid         int
	ctl         *wire.Control
	dx          *wire.Duplex

	// sendSem (a 1-slot semaphore, so waiting for it can time out) orders ID
	// assignment with ring order and guards released.
	sendSem     chan struct{}
	released    bool // rings unmapped: every later send fails instead of touching freed memory
	outMu       sync.Mutex
	outstanding []wire.Frame
	dispatching int // guarded by Mux.mu: sends to this worker in progress outside Mux.mu

	marks chan wire.Frame
	dead  chan struct{}

	hMu     sync.Mutex
	token   string        // the token of the latest activation
	healthy chan struct{} // closed once the probe for token is answered; replaced on every activation
}

// arm starts a new activation: health must be proven again for this token
// (a worker re-activated by a rollback is not healthy because of its
// previous activation's probe).
func (w *worker) arm(token string) {
	w.hMu.Lock()
	w.token, w.healthy = token, make(chan struct{})
	w.hMu.Unlock()
}

func (w *worker) probeAnswered(token string) {
	w.hMu.Lock()
	defer w.hMu.Unlock()
	if w.token == "" || token != w.token {
		return
	}
	select {
	case <-w.healthy:
	default:
		close(w.healthy)
	}
}

func (w *worker) healthyChan() chan struct{} {
	w.hMu.Lock()
	defer w.hMu.Unlock()
	return w.healthy
}

func (w *worker) acquireSend(ctx context.Context) error {
	select {
	case w.sendSem <- struct{}{}:
		return nil
	default:
	}
	select {
	case w.sendSem <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (w *worker) releaseSend() { <-w.sendSem }

// release unmaps the rings after Close; every later send fails cleanly.
func (w *worker) release() {
	_ = w.acquireSend(context.Background())
	w.released = true
	w.dx.Release()
	w.releaseSend()
}

func (w *worker) alive() bool {
	select {
	case <-w.dead:
		return false
	default:
		return true
	}
}

// expired is an already cancelled context: a send with it pushes only if the
// ring has room right now.
var expired = func() context.Context {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	return ctx
}()

// errStalled reports a worker that stopped consuming: its ring stayed full
// (or a send to it stayed blocked) past the allowed wait.
var errStalled = errors.New("MUX_WORKER_STALLED")

func stalled(err error) bool {
	return errors.Is(err, errStalled) || errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded)
}

// send assigns the next dispatch id and pushes the frame, keeping ring order
// and id order identical for this worker. It waits for ring space as long as
// the worker lives (client dispatch: backpressure to that client).
func (m *Mux) send(w *worker, f wire.Frame, track bool) error {
	return m.sendCtx(context.Background(), w, f, track)
}

// sendCtx is send bounded by ctx. A frame that was not pushed (ctx ended, or
// it can never fit) is not left in outstanding, so it is neither acknowledged
// nor replayed twice; one refused with ErrClosed stays there, and the death
// handler replays it.
func (m *Mux) sendCtx(ctx context.Context, w *worker, f wire.Frame, track bool) error {
	if err := w.acquireSend(ctx); err != nil {
		return err
	}
	defer w.releaseSend()
	if w.released {
		return wire.ErrClosed
	}
	if len(f.Payload) > w.dx.MaxPayload() {
		return ring.ErrTooLarge // refused before it is tracked
	}
	if track {
		f.ID = m.nextID.Add(1)
		w.outMu.Lock()
		w.outstanding = append(w.outstanding, f)
		w.outMu.Unlock()
	}
	err := w.dx.SendContext(ctx, f)
	if err != nil && track && !errors.Is(err, wire.ErrClosed) {
		w.outMu.Lock()
		if n := len(w.outstanding); n > 0 && w.outstanding[n-1].ID == f.ID {
			w.outstanding = w.outstanding[:n-1]
		}
		w.outMu.Unlock()
	}
	return err
}

// sendWithin pushes f, waiting at most stall for the worker to make room
// (stall 0: only if there is room now). It never blocks on a stuck worker.
func (m *Mux) sendWithin(w *worker, f wire.Frame, track bool, stall time.Duration) error {
	err := m.sendCtx(expired, w, f, track)
	if err == nil || !stalled(err) {
		return err
	}
	if stall <= 0 {
		return errStalled
	}
	ctx, cancel := context.WithTimeout(context.Background(), stall)
	defer cancel()
	if err = m.sendCtx(ctx, w, f, track); stalled(err) {
		return errStalled
	}
	return err
}

// dispatch hands one client frame to the active worker, or queues it.
func (m *Mux) dispatch(f wire.Frame) error {
	m.mu.Lock()
	if m.paused || m.active == nil {
		if len(m.pending) >= m.cfg.PendingLimit {
			m.mu.Unlock()
			m.dropped.Add(1)
			return errors.New("MUX_QUEUE_FULL")
		}
		m.pending = append(m.pending, f)
		m.mu.Unlock()
		return nil
	}
	w := m.active
	w.dispatching++
	m.mu.Unlock()
	err := m.send(w, f, true)
	m.mu.Lock()
	w.dispatching--
	if w.dispatching == 0 {
		m.cond.Broadcast()
	}
	m.mu.Unlock()
	// A send to a worker that just died is not lost: the frame is in its
	// outstanding list, which the death handler re-queues.
	if err != nil && !errors.Is(err, wire.ErrClosed) {
		return err
	}
	return nil
}

// ServeControl accepts worker and admin connections on a Unix socket until ctx ends.
func (m *Mux) ServeControl(ctx context.Context, l *net.UnixListener) error {
	stop := context.AfterFunc(ctx, func() { _ = l.Close() })
	defer stop()
	for {
		c, err := l.AcceptUnix()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		go m.serveControlConn(ctx, c)
	}
}

func (m *Mux) serveControlConn(ctx context.Context, c *net.UnixConn) {
	ctl := wire.NewControl(c)
	var hello wire.Hello
	if err := ctl.Read(&hello); err != nil || hello.Proto != wire.Proto {
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_PROTO_MISMATCH"})
		_ = c.Close()
		return
	}
	switch hello.Role {
	case "worker":
		m.attachWorker(ctx, ctl, hello)
	case "admin":
		m.serveAdmin(ctl)
	default:
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_ROLE_INVALID"})
		_ = c.Close()
	}
}

func (m *Mux) attachWorker(ctx context.Context, ctl *wire.Control, hello wire.Hello) {
	defer ctl.Conn.Close()
	if hello.Slot == "" || len(hello.Slot) > 16 {
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_SLOT_INVALID"})
		return
	}
	req, err := ring.Create("req-"+hello.Slot, m.cfg.RingBytes)
	if err != nil {
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_RING_UNAVAILABLE"})
		return
	}
	resp, err := ring.Create("resp-"+hello.Slot, m.cfg.RingBytes)
	if err != nil {
		_ = req.Close()
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_RING_UNAVAILABLE"})
		return
	}
	// After the welcome the control connection itself carries the 1-byte
	// wake-ups (and its EOF is the worker's death). No socket is passed in
	// flight any more: with a socketpair end handed over by SCM_RIGHTS, freshly
	// attached workers sometimes read EOF on a wake socket whose peer was still
	// open, while another process was closing Unix sockets (consistent with
	// the kernel's in-flight descriptor GC flushing a socket in transit).
	wake, err := ctl.Raw()
	if err != nil {
		_ = req.Close()
		_ = resp.Close()
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_PROTO_MISMATCH"})
		return
	}
	w := &worker{slot: hello.Slot, build: hello.Build, pid: hello.PID, ctl: ctl, dx: wire.NewDuplex(req, resp, wake),
		sendSem: make(chan struct{}, 1), marks: make(chan wire.Frame, 16), dead: make(chan struct{}), healthy: make(chan struct{})}
	// Register before the welcome: once the worker has its rings it may report
	// ready, and a cutover right after that must find it.
	m.mu.Lock()
	previous := m.workers[hello.Slot]
	m.workers[hello.Slot] = w
	m.mu.Unlock()
	// The worker pushes into resp and pops from req: hand it [req, resp].
	err = ctl.Write(wire.Welcome{OK: true, Bytes: m.cfg.RingBytes}, req.File(), resp.File())
	if err != nil {
		m.mu.Lock()
		if m.workers[hello.Slot] == w {
			delete(m.workers, hello.Slot)
			if previous != nil {
				m.workers[hello.Slot] = previous
			}
		}
		m.mu.Unlock()
		_ = w.dx.Close()
		close(w.dead)
		w.release()
		return
	}
	if previous != nil && previous != m.activeWorker() {
		_ = previous.dx.Close()
	}
	m.logf("mux: worker slot=%s build=%s pid=%d attached (warm standby)", w.slot, w.build, w.pid)
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		m.readWorker(w)
	}()
	// readWorker ends when the worker's end of the control connection closes
	// (EOF on the wake read) or the channel is closed here.
	<-readerDone
	// Close first so a Send spinning on a full ring gives up, then unmap under
	// the send lock: a cutover racing with the death can never write into freed memory.
	_ = w.dx.Close()
	m.workerGone(w)
	w.release()
}

func (m *Mux) activeWorker() *worker {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.active
}

func (m *Mux) readWorker(w *worker) {
	for {
		f, err := w.dx.Recv()
		if err != nil {
			return
		}
		switch f.Type {
		case wire.TSend:
			m.connMu.RLock()
			c := m.conns[f.Conn]
			m.connMu.RUnlock()
			if c != nil {
				c.deliver(append([]byte(nil), f.Payload...), f.Flags&wire.FlagEnd != 0)
			}
		case wire.TAck:
			w.outMu.Lock()
			i := sort.Search(len(w.outstanding), func(i int) bool { return w.outstanding[i].ID > f.ID })
			w.outstanding = append([]wire.Frame(nil), w.outstanding[i:]...)
			w.outMu.Unlock()
		case wire.TProbeOK:
			w.probeAnswered(string(f.Payload))
		case wire.TActive, wire.TQuiesced:
			select {
			case w.marks <- wire.Frame{Type: f.Type, Payload: append([]byte(nil), f.Payload...)}:
			default:
			}
		}
	}
}

// workerGone re-queues what a dead worker never acknowledged.
func (m *Mux) workerGone(w *worker) {
	close(w.dead)
	m.mu.Lock()
	if m.workers[w.slot] == w {
		delete(m.workers, w.slot)
	}
	wasActive := m.active == w
	if wasActive {
		m.active = nil
	}
	for w.dispatching > 0 {
		m.cond.Wait()
	}
	w.outMu.Lock()
	lost := w.outstanding
	w.outstanding = nil
	w.outMu.Unlock()
	if len(lost) > 0 {
		replay := make([]wire.Frame, 0, len(lost)+len(m.pending))
		for _, f := range lost {
			f.ID = 0
			replay = append(replay, f)
		}
		m.pending = append(replay, m.pending...)
	}
	m.mu.Unlock()
	if wasActive {
		m.logf("mux: active worker slot=%s pid=%d died; %d frames held for replay, clients stay connected", w.slot, w.pid, len(lost))
	}
}

// CutoverResult describes one cutover.
type CutoverResult struct {
	OK           bool   `json:"ok"`
	Code         string `json:"code,omitempty"`
	From         string `json:"from,omitempty"`
	To           string `json:"to"`
	Epoch        uint64 `json:"epoch"`
	WindowMicros int64  `json:"windowMicros"` // dispatch paused -> resumed
	QuiesceMicro int64  `json:"quiesceMicros"`
	Queued       int    `json:"queued"`   // frames flushed after the flip
	Replayed     int    `json:"replayed"` // connections re-announced
}

func newToken() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func (m *Mux) waitMark(w *worker, want byte, timeout time.Duration) error {
	if timeout < time.Millisecond {
		timeout = time.Millisecond
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	for {
		select {
		case f := <-w.marks:
			if f.Type == want {
				return nil
			}
		case <-w.dead:
			return errors.New("MUX_WORKER_DIED")
		case <-timer.C:
			return errors.New("MUX_BARRIER_TIMEOUT")
		}
	}
}

// drainMarks drops barrier answers left over from an earlier, abandoned
// barrier, so they are never mistaken for the answer to the next one.
func drainMarks(w *worker) {
	for {
		select {
		case <-w.marks:
		default:
			return
		}
	}
}

// barrier sends one barrier frame and waits for its answer, all by deadline.
func (m *Mux) barrier(w *worker, f wire.Frame, want byte, deadline time.Time) error {
	drainMarks(w)
	ctx, cancel := context.WithDeadline(context.Background(), deadline)
	err := m.sendCtx(ctx, w, f, false)
	cancel()
	if err != nil {
		if stalled(err) {
			return errors.New("MUX_BARRIER_TIMEOUT") // its ring stayed full: it stopped consuming
		}
		if errors.Is(err, wire.ErrClosed) {
			return errors.New("MUX_WORKER_DIED")
		}
		return err
	}
	return m.waitMark(w, want, time.Until(deadline))
}

// waitIdleLocked waits (m.mu held) until no send to w is in progress, at
// most until deadline. A send that never finishes is a dispatch stuck on the
// full ring of a worker that stopped consuming.
func (m *Mux) waitIdleLocked(w *worker, deadline time.Time) bool {
	if w.dispatching == 0 {
		return true
	}
	wake := time.AfterFunc(time.Until(deadline), func() {
		m.mu.Lock()
		m.cond.Broadcast()
		m.mu.Unlock()
	})
	defer wake.Stop()
	for w.dispatching > 0 {
		if !time.Now().Before(deadline) {
			return false
		}
		m.cond.Wait()
	}
	return true
}

// Cutover makes the worker attached for slot (and pid, when non-zero) the
// active one. Client connections are never touched. Every wait is bounded by
// BarrierTimeout per phase (quiesce, activate), and m.mu is never held while
// pushing into a ring: a worker that stopped consuming makes the cutover time
// out, it can never wedge the mux.
func (m *Mux) Cutover(slot string, pid int) (CutoverResult, error) {
	m.cutMu.Lock()
	defer m.cutMu.Unlock()
	m.mu.Lock()
	to := m.workers[slot]
	from := m.active
	res := CutoverResult{To: slot}
	if from != nil {
		res.From = from.slot
	}
	if to == nil || !to.alive() || (pid != 0 && to.pid != pid) {
		m.mu.Unlock()
		res.Code = "MUX_SLOT_NOT_ATTACHED"
		return res, errors.New(res.Code)
	}
	if from == to {
		res.OK, res.Epoch = true, m.epoch
		paused := m.paused
		m.mu.Unlock()
		if paused { // an earlier flush stalled: finish it now
			m.resume(to)
		}
		return res, nil
	}
	start := time.Now()
	m.paused = true
	quiesceBy := start.Add(m.cfg.BarrierTimeout)
	if from != nil && !m.waitIdleLocked(from, quiesceBy) {
		m.mu.Unlock()
		// A client dispatch is stuck pushing into the old worker's full ring:
		// it stopped consuming. It stays the only writer; nothing is cut over.
		m.resume(from)
		res.Code = "MUX_BARRIER_TIMEOUT"
		return res, errors.New(res.Code)
	}
	m.mu.Unlock()

	if from != nil && from.alive() {
		err := m.barrier(from, wire.Frame{Type: wire.TQuiesce}, wire.TQuiesced, quiesceBy)
		if err != nil && from.alive() {
			// The old worker did not drain: never let two writers overlap. Keep it active.
			m.resume(from)
			res.Code = codeOf(err)
			return res, errors.New(res.Code)
		}
		res.QuiesceMicro = time.Since(start).Microseconds()
		// Quiesced (or dead): it must not receive another frame. Until a worker
		// is active again, dispatch queues.
		m.mu.Lock()
		if m.active == from {
			m.active = nil
		}
		m.mu.Unlock()
		if from.alive() {
			// Quiesced means every frame before the barrier is done.
			from.outMu.Lock()
			from.outstanding = nil
			from.outMu.Unlock()
		}
	}
	token := newToken()
	to.arm(token)
	if err := m.barrier(to, wire.Frame{Type: wire.TActivate, Payload: []byte(token)}, wire.TActive, time.Now().Add(m.cfg.BarrierTimeout)); err != nil {
		// Fence the target off: a late TActive must not leave a second worker
		// with open writes next to the one we fall back to. With its channel
		// closed it never receives traffic and refuses to open its gate.
		_ = to.dx.Close()
		if from != nil && from.alive() {
			if m.reactivate(from) == nil {
				m.mu.Lock()
				m.active = from
				m.mu.Unlock()
			} else {
				// It quiesced and will not take the token back: fence it too and
				// keep the traffic queued (no active worker) rather than feed a
				// worker whose writes are closed.
				_ = from.dx.Close()
			}
		}
		m.resume(m.activeWorker())
		res.Code = "MUX_ACTIVATE_FAILED"
		return res, errors.New(res.Code)
	}
	m.mu.Lock()
	m.active = to
	m.epoch++
	res.Epoch = m.epoch
	res.Replayed = m.queueReannounceLocked()
	m.mu.Unlock()
	flushed, done := m.flushTo(to, m.cfg.BarrierTimeout)
	if !done {
		m.kick(to)
	}
	if res.Queued = flushed - res.Replayed; res.Queued < 0 {
		res.Queued = 0
	}
	res.WindowMicros = time.Since(start).Microseconds()
	res.OK = true
	m.mu.Lock()
	m.lastCut = res
	m.cutCount++
	m.mu.Unlock()
	_ = m.sendWithin(to, wire.Frame{Type: wire.TProbe, Payload: []byte(token)}, false, m.cfg.BarrierTimeout)
	return res, nil
}

func codeOf(err error) string {
	msg := err.Error()
	for i, c := range msg {
		if c == ':' || c == ' ' {
			return msg[:i]
		}
	}
	return msg
}

// reactivate gives a quiesced worker the token back (rollback inside a failed
// cutover) and probes it again, so its health is proven for this activation.
func (m *Mux) reactivate(w *worker) error {
	token := newToken()
	w.arm(token)
	if err := m.barrier(w, wire.Frame{Type: wire.TActivate, Payload: []byte(token)}, wire.TActive, time.Now().Add(m.cfg.BarrierTimeout)); err != nil {
		return err
	}
	_ = m.sendWithin(w, wire.Frame{Type: wire.TProbe, Payload: []byte(token)}, false, m.cfg.BarrierTimeout)
	return nil
}

// queueReannounceLocked puts a replayed TOpen for every live connection at
// the head of the queue (ahead of any data queued for it), so the newly
// active worker learns about them in order; flushTo pushes them.
func (m *Mux) queueReannounceLocked() int {
	m.connMu.RLock()
	ids := make([]uint64, 0, len(m.conns))
	metas := make(map[uint64][]byte, len(m.conns))
	for id, c := range m.conns {
		ids = append(ids, id)
		metas[id] = c.meta
	}
	m.connMu.RUnlock()
	sort.Slice(ids, func(i, j int) bool { return ids[i] < ids[j] })
	// Connections opened while paused have their own TOpen in the queue.
	queued := map[uint64]bool{}
	for _, f := range m.pending {
		if f.Type == wire.TOpen {
			queued[f.Conn] = true
		}
	}
	opens := make([]wire.Frame, 0, len(ids)+len(m.pending))
	for _, id := range ids {
		if !queued[id] {
			opens = append(opens, wire.Frame{Type: wire.TOpen, Flags: FlagReplay, Conn: id, Payload: metas[id]})
		}
	}
	n := len(opens)
	m.pending = append(opens, m.pending...)
	return n
}

// resume ends a pause on w (or, with no active worker, leaves the queue held
// with dispatch unpaused: it queues anyway).
func (m *Mux) resume(w *worker) {
	m.mu.Lock()
	if w == nil || m.active != w {
		if m.active == nil {
			m.paused = false
		}
		m.mu.Unlock()
		return
	}
	m.mu.Unlock()
	// Never wait here: the caller is a cutover that already spent its budget.
	if _, done := m.flushTo(w, 0); !done {
		m.kick(w)
	}
}

// flushTo moves the queue into w in order, never holding m.mu while it
// pushes. Dispatch stays paused until the queue is empty, so frames arriving
// meanwhile line up behind it. Each push waits at most stall for ring space;
// if w stalls (or dies) the rest stays queued, dispatch stays paused, and it
// reports false. The caller holds cutMu.
func (m *Mux) flushTo(w *worker, stall time.Duration) (int, bool) {
	n := 0
	m.mu.Lock()
	for {
		if m.active != w {
			if m.active == nil {
				m.paused = false
			}
			m.mu.Unlock()
			return n, false
		}
		if len(m.pending) == 0 {
			m.pending = nil
			m.paused = false
			m.mu.Unlock()
			return n, true
		}
		batch := m.pending
		m.pending = nil
		w.dispatching++ // the death handler waits for us before it collects outstanding
		m.mu.Unlock()
		used, err := m.pushAll(w, batch, stall)
		m.mu.Lock()
		n += used
		if err != nil {
			m.pending = append(append(make([]wire.Frame, 0, len(batch)-used+len(m.pending)), batch[used:]...), m.pending...)
		}
		if w.dispatching--; w.dispatching == 0 {
			m.cond.Broadcast()
		}
		if err != nil {
			m.mu.Unlock()
			return n, false
		}
	}
}

// pushAll pushes frames in order and reports how many left the batch (pushed,
// handed to the death handler's replay, or dropped as impossible to deliver).
func (m *Mux) pushAll(w *worker, batch []wire.Frame, stall time.Duration) (int, error) {
	for i, f := range batch {
		err := m.sendWithin(w, f, true, stall)
		switch {
		case err == nil:
		case errors.Is(err, ring.ErrTooLarge):
			m.dropped.Add(1)
			m.logf("mux: dropped a %d-byte frame for conn %d: larger than the ring allows", len(f.Payload), f.Conn)
		case errors.Is(err, wire.ErrClosed):
			return i + 1, err // tracked in outstanding: the death handler replays it
		default:
			return i, err
		}
	}
	return len(batch), nil
}

// kick keeps retrying a stalled flush in the background until the queue is
// empty or w is no longer the active worker. Frames are held, never lost.
func (m *Mux) kick(w *worker) {
	m.mu.Lock()
	if m.kicking {
		m.mu.Unlock()
		return
	}
	m.kicking = true
	m.mu.Unlock()
	go func() {
		defer func() {
			m.mu.Lock()
			m.kicking = false
			m.mu.Unlock()
		}()
		for {
			select {
			case <-w.dead:
				m.mu.Lock()
				if m.active == nil {
					m.paused = false
				}
				m.mu.Unlock()
				return
			case <-time.After(5 * time.Millisecond):
			}
			m.cutMu.Lock()
			_, done := m.flushTo(w, m.cfg.BarrierTimeout)
			active := m.activeWorker() == w
			m.cutMu.Unlock()
			if done || !active {
				return
			}
		}
	}()
}

// WaitHealthy waits until the worker of slot answered the post-activation probe.
func (m *Mux) WaitHealthy(slot string, pid int, timeout time.Duration) error {
	m.mu.Lock()
	w := m.workers[slot]
	m.mu.Unlock()
	if w == nil || (pid != 0 && w.pid != pid) {
		return errors.New("MUX_SLOT_NOT_ATTACHED")
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-w.healthyChan():
		return nil
	case <-w.dead:
		return errors.New("MUX_WORKER_DIED")
	case <-timer.C:
		return errors.New("MUX_HEALTH_TIMEOUT")
	}
}

// Status is a point-in-time view.
type Status struct {
	Active   string        `json:"active"`
	Epoch    uint64        `json:"epoch"`
	Workers  []string      `json:"workers"`
	Conns    int           `json:"conns"`
	Pending  int           `json:"pending"`
	Paused   bool          `json:"paused"`
	Dropped  int64         `json:"dropped"`
	Cutovers int           `json:"cutovers"`
	LastCut  CutoverResult `json:"lastCutover"`
}

// Snapshot reports the mux state.
func (m *Mux) Snapshot() Status {
	m.mu.Lock()
	s := Status{Epoch: m.epoch, Pending: len(m.pending), Paused: m.paused, Cutovers: m.cutCount, LastCut: m.lastCut, Dropped: m.dropped.Load()}
	if m.active != nil {
		s.Active = m.active.slot
	}
	for slot, w := range m.workers {
		s.Workers = append(s.Workers, fmt.Sprintf("%s:%d", slot, w.pid))
	}
	m.mu.Unlock()
	sort.Strings(s.Workers)
	m.connMu.RLock()
	s.Conns = len(m.conns)
	m.connMu.RUnlock()
	return s
}

// adminRequest is one admin control line.
type adminRequest struct {
	Op        string `json:"op"` // cutover, wait-healthy, status
	Slot      string `json:"slot,omitempty"`
	PID       int    `json:"pid,omitempty"`
	TimeoutMs int    `json:"timeoutMs,omitempty"`
}

type adminResponse struct {
	OK      bool           `json:"ok"`
	Code    string         `json:"code,omitempty"`
	Cutover *CutoverResult `json:"cutover,omitempty"`
	Status  *Status        `json:"status,omitempty"`
}

func (m *Mux) serveAdmin(ctl *wire.Control) {
	defer ctl.Conn.Close()
	_ = ctl.Write(wire.Welcome{OK: true})
	for {
		var req adminRequest
		if err := ctl.Read(&req); err != nil {
			return
		}
		var resp adminResponse
		switch req.Op {
		case "cutover":
			res, err := m.Cutover(req.Slot, req.PID)
			resp = adminResponse{OK: err == nil, Code: res.Code, Cutover: &res}
		case "wait-healthy":
			err := m.WaitHealthy(req.Slot, req.PID, time.Duration(req.TimeoutMs)*time.Millisecond)
			resp.OK = err == nil
			if err != nil {
				resp.Code = err.Error()
			}
		case "status":
			s := m.Snapshot()
			resp = adminResponse{OK: true, Status: &s}
		default:
			resp.Code = "MUX_OP_INVALID"
		}
		if err := ctl.Write(resp); err != nil {
			return
		}
	}
}

// Admin is a client for a mux's admin socket (what haipro-supervisor uses).
// A broken connection (broker-mux restarted, socket reset) is redialed once
// per call; every admin op is idempotent (a repeated cutover to the active
// slot is a no-op), so retrying a request whose answer was lost is safe.
type Admin struct {
	mu     sync.Mutex
	path   string
	ctl    *wire.Control
	closed bool
}

func dialAdminControl(ctx context.Context, path string) (*wire.Control, error) {
	ctl, err := wire.DialControl(ctx, path, wire.Hello{Role: "admin", PID: os.Getpid()})
	if err != nil {
		return nil, err
	}
	var welcome wire.Welcome
	if err := ctl.Read(&welcome); err != nil || !welcome.OK {
		_ = ctl.Conn.Close()
		return nil, errors.New("MUX_ADMIN_REFUSED")
	}
	return ctl, nil
}

// DialAdmin connects to a mux control socket as admin.
func DialAdmin(ctx context.Context, path string) (*Admin, error) {
	ctl, err := dialAdminControl(ctx, path)
	if err != nil {
		return nil, err
	}
	return &Admin{path: path, ctl: ctl}, nil
}

func (a *Admin) roundTrip(req adminRequest) (adminResponse, error) {
	var resp adminResponse
	if a.ctl == nil {
		return resp, wire.ErrClosed
	}
	if err := a.ctl.Write(req); err != nil {
		return resp, err
	}
	err := a.ctl.Read(&resp)
	return resp, err
}

func (a *Admin) call(req adminRequest) (adminResponse, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closed {
		return adminResponse{}, wire.ErrClosed
	}
	resp, err := a.roundTrip(req)
	if err != nil {
		// Transport failure: redial once and repeat the request.
		if a.ctl != nil {
			_ = a.ctl.Conn.Close()
			a.ctl = nil
		}
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		ctl, derr := dialAdminControl(ctx, a.path)
		cancel()
		if derr != nil {
			return resp, err
		}
		a.ctl = ctl
		if resp, err = a.roundTrip(req); err != nil {
			return resp, err
		}
	}
	if !resp.OK {
		return resp, errors.New(resp.Code)
	}
	return resp, nil
}

// Cutover asks the mux to cut over.
func (a *Admin) Cutover(slot string, pid int) (CutoverResult, error) {
	resp, err := a.call(adminRequest{Op: "cutover", Slot: slot, PID: pid})
	if resp.Cutover != nil {
		return *resp.Cutover, err
	}
	return CutoverResult{To: slot, Code: resp.Code}, err
}

// WaitHealthy waits for the slot's probe answer.
func (a *Admin) WaitHealthy(slot string, pid int, timeout time.Duration) error {
	_, err := a.call(adminRequest{Op: "wait-healthy", Slot: slot, PID: pid, TimeoutMs: int(timeout / time.Millisecond)})
	return err
}

// Status reads the mux status.
func (a *Admin) Status() (Status, error) {
	resp, err := a.call(adminRequest{Op: "status"})
	if resp.Status != nil {
		return *resp.Status, err
	}
	return Status{}, err
}

// Close closes the admin connection (no redial after it).
func (a *Admin) Close() error {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.closed = true
	if a.ctl == nil {
		return nil
	}
	return a.ctl.Conn.Close()
}

// String keeps Status printable for the CLI.
func (s Status) String() string { b, _ := json.Marshal(s); return string(b) }
