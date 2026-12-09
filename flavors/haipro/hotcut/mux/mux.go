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

	sendMu      sync.Mutex // orders ID assignment with ring order; guards released
	released    bool       // rings unmapped: every later send fails instead of touching freed memory
	outMu       sync.Mutex
	outstanding []wire.Frame
	dispatching int // guarded by Mux.mu

	marks   chan wire.Frame
	dead    chan struct{}
	healthy chan struct{}
	hOnce   sync.Once
	token   atomic.Value // string
}

func (w *worker) alive() bool {
	select {
	case <-w.dead:
		return false
	default:
		return true
	}
}

// send assigns the next dispatch id and pushes the frame, keeping ring order
// and id order identical for this worker.
func (m *Mux) send(w *worker, f wire.Frame, track bool) error {
	w.sendMu.Lock()
	defer w.sendMu.Unlock()
	if w.released {
		return wire.ErrClosed
	}
	if track {
		f.ID = m.nextID.Add(1)
		w.outMu.Lock()
		w.outstanding = append(w.outstanding, f)
		w.outMu.Unlock()
	}
	return w.dx.Send(f)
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
	wake, peerWake, err := wire.SocketPair()
	if err != nil {
		_ = req.Close()
		_ = resp.Close()
		_ = ctl.Write(wire.Welcome{OK: false, Code: "MUX_RING_UNAVAILABLE"})
		return
	}
	w := &worker{slot: hello.Slot, build: hello.Build, pid: hello.PID, ctl: ctl, dx: wire.NewDuplex(req, resp, wake),
		marks: make(chan wire.Frame, 16), dead: make(chan struct{}), healthy: make(chan struct{})}
	// Register before the welcome: once the worker has its rings it may report
	// ready, and a cutover right after that must find it.
	m.mu.Lock()
	previous := m.workers[hello.Slot]
	m.workers[hello.Slot] = w
	m.mu.Unlock()
	// The worker pushes into resp and pops from req: hand it [req, resp, wake].
	err = ctl.Write(wire.Welcome{OK: true, Bytes: m.cfg.RingBytes}, req.File(), resp.File(), peerWake)
	_ = peerWake.Close()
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
		w.sendMu.Lock()
		w.released = true
		w.dx.Release()
		w.sendMu.Unlock()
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
	// The control socket carries nothing after the welcome; EOF means the process is gone.
	go func() {
		var sink map[string]any
		for ctl.Read(&sink) == nil {
		}
		_ = w.dx.Close()
	}()
	<-readerDone
	// Close first so a Send spinning on a full ring gives up, then unmap under
	// the send lock: a cutover racing with the death can never write into freed memory.
	_ = w.dx.Close()
	m.workerGone(w)
	w.sendMu.Lock()
	w.released = true
	w.dx.Release()
	w.sendMu.Unlock()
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
			if tok, _ := w.token.Load().(string); tok != "" && tok == string(f.Payload) {
				w.hOnce.Do(func() { close(w.healthy) })
			}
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

// Cutover makes the worker attached for slot (and pid, when non-zero) the
// active one. Client connections are never touched.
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
		m.mu.Unlock()
		return res, nil
	}
	start := time.Now()
	m.paused = true
	for from != nil && from.dispatching > 0 {
		m.cond.Wait()
	}
	m.mu.Unlock()

	resume := func() {
		m.mu.Lock()
		m.paused = false
		m.flushLocked()
		m.mu.Unlock()
	}
	if from != nil && from.alive() {
		if err := m.send(from, wire.Frame{Type: wire.TQuiesce}, false); err == nil {
			err = m.waitMark(from, wire.TQuiesced, m.cfg.BarrierTimeout)
			if err != nil && from.alive() {
				// The old worker did not drain: never let two writers overlap. Keep it active.
				resume()
				res.Code = err.Error()
				return res, err
			}
		}
		res.QuiesceMicro = time.Since(start).Microseconds()
		if from.alive() {
			// Quiesced means every frame before the barrier is done.
			from.outMu.Lock()
			from.outstanding = nil
			from.outMu.Unlock()
		}
	}
	token := newToken()
	to.token.Store(token)
	err := m.send(to, wire.Frame{Type: wire.TActivate, Payload: []byte(token)}, false)
	if err == nil {
		err = m.waitMark(to, wire.TActive, m.cfg.BarrierTimeout)
	}
	if err != nil {
		code := "MUX_ACTIVATE_FAILED"
		if from != nil && from.alive() {
			if m.reactivate(from) == nil {
				m.mu.Lock()
				m.active = from
				m.mu.Unlock()
			}
		}
		resume()
		res.Code = code
		return res, errors.New(code)
	}
	m.mu.Lock()
	m.active = to
	m.epoch++
	res.Epoch = m.epoch
	res.Replayed = m.reannounceLocked(to)
	res.Queued = m.flushLocked()
	m.paused = false
	res.WindowMicros = time.Since(start).Microseconds()
	res.OK = true
	m.lastCut = res
	m.cutCount++
	m.mu.Unlock()
	_ = m.send(to, wire.Frame{Type: wire.TProbe, Payload: []byte(token)}, false)
	return res, nil
}

func (m *Mux) reactivate(w *worker) error {
	token := newToken()
	w.token.Store(token)
	if err := m.send(w, wire.Frame{Type: wire.TActivate, Payload: []byte(token)}, false); err != nil {
		return err
	}
	return m.waitMark(w, wire.TActive, m.cfg.BarrierTimeout)
}

// reannounceLocked tells a newly active worker about every live connection.
func (m *Mux) reannounceLocked(w *worker) int {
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
	n := 0
	for _, id := range ids {
		if queued[id] {
			continue
		}
		if m.send(w, wire.Frame{Type: wire.TOpen, Flags: FlagReplay, Conn: id, Payload: metas[id]}, true) == nil {
			n++
		}
	}
	return n
}

// flushLocked moves queued frames to the active worker in order.
func (m *Mux) flushLocked() int {
	if m.active == nil {
		return 0
	}
	n := 0
	for len(m.pending) > 0 {
		if err := m.send(m.active, m.pending[0], true); err != nil {
			break
		}
		m.pending = m.pending[1:]
		n++
	}
	if len(m.pending) == 0 {
		m.pending = nil
	}
	return n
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
	case <-w.healthy:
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
type Admin struct {
	mu  sync.Mutex
	ctl *wire.Control
}

// DialAdmin connects to a mux control socket as admin.
func DialAdmin(ctx context.Context, path string) (*Admin, error) {
	ctl, err := wire.DialControl(ctx, path, wire.Hello{Role: "admin", PID: os.Getpid()})
	if err != nil {
		return nil, err
	}
	var welcome wire.Welcome
	if err := ctl.Read(&welcome); err != nil || !welcome.OK {
		_ = ctl.Conn.Close()
		return nil, errors.New("MUX_ADMIN_REFUSED")
	}
	return &Admin{ctl: ctl}, nil
}

func (a *Admin) call(req adminRequest) (adminResponse, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	var resp adminResponse
	if err := a.ctl.Write(req); err != nil {
		return resp, err
	}
	if err := a.ctl.Read(&resp); err != nil {
		return resp, err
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

// Close closes the admin connection.
func (a *Admin) Close() error { return a.ctl.Conn.Close() }

// String keeps Status printable for the CLI.
func (s Status) String() string { b, _ := json.Marshal(s); return string(b) }
