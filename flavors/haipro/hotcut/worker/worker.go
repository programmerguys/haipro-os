// Package worker is the slot-worker side of broker-mux: Warm Standby,
// activation, quiesce and the 1-byte readiness signal.
//
// Life of a worker process started by haipro-supervisor:
//
//  1. Dial the mux control socket, receive [req ring, resp ring] through
//     SCM_RIGHTS and map the rings; the control connection then carries the
//     1-byte wake-ups.
//  2. Prewarm: open every store read-only (SQLite with mode=ro, query_only),
//     fault hot files into the page cache with madvise(MADV_WILLNEED). The
//     WriteGate refuses every write transaction: a standby must never take a
//     RESERVED lock, so the active worker never sees SQLITE_BUSY because of it.
//  3. Write one byte to the notification descriptor (HOTCUT_NOTIFY_FD, the
//     s6 / sd_notify readiness pattern) and close it.
//  4. On TActivate(token): run OnActivate, open the gate, answer TActive.
//  5. Handle data frames; acknowledge them cumulatively (TAck).
//  6. On TQuiesce: wait for in-flight handlers, close the gate (waiting for
//     open write transactions to commit), run OnQuiesce, answer TQuiesced and
//     stay mapped as a warm standby, ready to be re-activated for a rollback.
package worker

import (
	"context"
	"errors"
	"os"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/ring"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
)

// Environment the supervisor sets for a worker.
const (
	EnvControl  = "HOTCUT_CONTROL"
	EnvSlot     = "HOTCUT_SLOT"
	EnvBuild    = "HOTCUT_BUILD"
	EnvNotifyFD = "HOTCUT_NOTIFY_FD"
)

// ErrStandby is returned by WriteGate.Begin before the active token arrives.
var ErrStandby = errors.New("WORKER_STANDBY_READ_ONLY")

// WriteGate admits write transactions only while this worker holds the
// active token. Close waits for open writes to finish.
type WriteGate struct {
	mu     sync.Mutex
	cond   *sync.Cond
	active bool
	token  string
	open   int
}

// NewWriteGate returns a closed gate.
func NewWriteGate() *WriteGate {
	g := &WriteGate{}
	g.cond = sync.NewCond(&g.mu)
	return g
}

// Begin starts a write transaction; call the returned function to end it.
func (g *WriteGate) Begin() (func(), error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if !g.active {
		return nil, ErrStandby
	}
	g.open++
	var once sync.Once
	return func() {
		once.Do(func() {
			g.mu.Lock()
			g.open--
			if g.open == 0 {
				g.cond.Broadcast()
			}
			g.mu.Unlock()
		})
	}, nil
}

// Active reports whether writes are admitted.
func (g *WriteGate) Active() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.active
}

// Token is the active token ("" in standby).
func (g *WriteGate) Token() string {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.token
}

func (g *WriteGate) openWith(token string) {
	g.mu.Lock()
	g.active, g.token = true, token
	g.mu.Unlock()
}

// close refuses new writes and waits for the open ones.
func (g *WriteGate) close() {
	g.mu.Lock()
	g.active, g.token = false, ""
	for g.open > 0 {
		g.cond.Wait()
	}
	g.mu.Unlock()
}

// Call is one client frame handed to the application.
type Call struct {
	Conn    uint64
	Seq     uint64
	Payload []byte
	w       *Worker
}

// Send writes a message to the call's client connection.
func (c *Call) Send(payload []byte, end bool) error { return c.w.SendTo(c.Conn, payload, end) }

// Options configure a worker.
type Options struct {
	ControlPath string
	Slot, Build string
	// Notify receives the single readiness byte (nil: none).
	Notify *os.File
	// Prewarm runs before readiness, with the gate closed (read-only work only).
	Prewarm func(g *WriteGate) error
	// OnActivate runs when the active token arrives, before writes open.
	OnActivate func() error
	// OnQuiesce runs after in-flight work and writes finished.
	OnQuiesce func() error
	OnOpen    func(conn uint64, meta []byte, replay bool)
	OnData    func(c *Call)
	OnClose   func(conn uint64)
	// Healthy answers the post-activation probe (nil: always healthy).
	Healthy func() bool
	// Concurrency is the number of frames handled at once (default 1, in order).
	Concurrency int
}

// Worker is a running slot worker.
type Worker struct {
	opts Options
	Gate *WriteGate
	dx   *wire.Duplex
	ctl  *wire.Control

	inflight sync.WaitGroup
	sem      chan struct{}
	ackMu    sync.Mutex
	order    []uint64
	done     map[uint64]bool
	acked    uint64
	sinceAck int
}

// FromEnv fills the connection fields from the supervisor's environment.
func FromEnv(opts Options) Options {
	if opts.ControlPath == "" {
		opts.ControlPath = os.Getenv(EnvControl)
	}
	if opts.Slot == "" {
		opts.Slot = os.Getenv(EnvSlot)
	}
	if opts.Build == "" {
		opts.Build = os.Getenv(EnvBuild)
	}
	if opts.Notify == nil {
		if fd, err := strconv.Atoi(os.Getenv(EnvNotifyFD)); err == nil && fd > 2 {
			opts.Notify = os.NewFile(uintptr(fd), "notify")
		}
	}
	return opts
}

// Start connects, maps the rings and prewarms; it returns once the worker is
// a warm standby and the readiness byte was written.
func Start(ctx context.Context, opts Options) (*Worker, error) {
	if opts.Concurrency <= 0 {
		opts.Concurrency = 1
	}
	ctl, err := wire.DialControl(ctx, opts.ControlPath, wire.Hello{Role: "worker", Slot: opts.Slot, Build: opts.Build, PID: os.Getpid()})
	if err != nil {
		return nil, err
	}
	var welcome wire.Welcome
	files, err := ctl.ReadWithFiles(&welcome, 2)
	if err != nil {
		_ = ctl.Conn.Close()
		return nil, err
	}
	// Until the Duplex owns them, every descriptor that has not been handed
	// to a ring or the wake conn is closed on the way out (no fd/mmap leak on
	// a half-failed start).
	var req, resp *ring.Ring
	fail := func(err error, unowned ...*os.File) (*Worker, error) {
		for _, f := range unowned {
			_ = f.Close()
		}
		if req != nil {
			_ = req.Close()
		}
		if resp != nil {
			_ = resp.Close()
		}
		_ = ctl.Conn.Close()
		return nil, err
	}
	if !welcome.OK {
		return fail(errors.New(welcome.Code), files...)
	}
	if req, err = ring.Open(files[0]); err != nil {
		req = nil
		return fail(err, files...)
	}
	if resp, err = ring.Open(files[1]); err != nil {
		resp = nil
		return fail(err, files[1])
	}
	wake, err := ctl.Raw() // the control connection is the wake channel from here on
	if err != nil {
		return fail(err)
	}
	w := &Worker{opts: opts, Gate: NewWriteGate(), dx: wire.NewDuplex(resp, req, wake), ctl: ctl,
		sem: make(chan struct{}, opts.Concurrency), done: map[uint64]bool{}}
	if opts.Prewarm != nil {
		if err := opts.Prewarm(w.Gate); err != nil {
			w.Close()
			w.dx.Release()
			return nil, err
		}
	}
	if opts.Notify != nil {
		_, _ = opts.Notify.Write([]byte{'R'})
		_ = opts.Notify.Close()
	}
	return w, nil
}

// SendTo writes a message to a client connection.
func (w *Worker) SendTo(conn uint64, payload []byte, end bool) error {
	var flags byte
	if end {
		flags = wire.FlagEnd
	}
	return w.dx.Send(wire.Frame{Type: wire.TSend, Flags: flags, Conn: conn, Payload: payload})
}

// Close disconnects; the mux treats it like a crash and replays unacknowledged frames.
func (w *Worker) Close() {
	_ = w.dx.Close()
	_ = w.ctl.Conn.Close()
}

func (w *Worker) track(id uint64) {
	if id == 0 {
		return
	}
	w.ackMu.Lock()
	w.order = append(w.order, id)
	w.ackMu.Unlock()
}

// finish marks a frame done and acknowledges the contiguous prefix.
func (w *Worker) finish(id uint64, flush bool) {
	w.ackMu.Lock()
	if id != 0 {
		w.done[id] = true
	}
	advanced := uint64(0)
	for len(w.order) > 0 && w.done[w.order[0]] {
		advanced = w.order[0]
		delete(w.done, advanced)
		w.order = w.order[1:]
	}
	send := false
	if advanced != 0 {
		w.acked = advanced
		w.sinceAck++
		send = flush || w.sinceAck >= 32
	} else if flush && w.sinceAck > 0 {
		send = true
	}
	ack := w.acked
	if send {
		w.sinceAck = 0
	}
	w.ackMu.Unlock()
	if send && ack != 0 {
		_ = w.dx.Send(wire.Frame{Type: wire.TAck, ID: ack})
	}
}

// Serve processes frames until the mux goes away.
func (w *Worker) Serve() error {
	for {
		f, err := w.dx.Recv()
		if err != nil {
			// The mux is gone: finish what runs, never keep writes open
			// without it, and unmap the rings once nothing can touch them.
			w.inflight.Wait()
			w.Gate.close()
			w.Close()
			w.dx.Release()
			return err
		}
		switch f.Type {
		case wire.TOpen, wire.TData, wire.TClose:
			w.track(f.ID)
			payload := append([]byte(nil), f.Payload...)
			frame := f
			frame.Payload = payload
			w.sem <- struct{}{}
			w.inflight.Add(1)
			run := func() {
				defer w.inflight.Done()
				defer func() { <-w.sem }()
				w.handle(frame)
				w.finish(frame.ID, w.rxEmpty()) // acknowledge at once when idle, else every 32 frames
			}
			if w.opts.Concurrency == 1 {
				run()
			} else {
				go run()
			}
		case wire.TActivate:
			token := string(f.Payload)
			if w.opts.OnActivate != nil {
				if err := w.opts.OnActivate(); err != nil {
					continue // no TActive: the mux times out and keeps the old worker
				}
			}
			// An activation that took longer than the mux's barrier timeout was
			// abandoned: the mux closed this channel to fence us off. Opening the
			// gate now would make a second writer next to the one it fell back to.
			if w.dx.PeerClosed() {
				continue
			}
			w.Gate.openWith(token)
			_ = w.dx.Send(wire.Frame{Type: wire.TActive, Payload: []byte(token)})
		case wire.TQuiesce:
			w.inflight.Wait()
			token := w.Gate.Token()
			w.Gate.close()
			if w.opts.OnQuiesce != nil {
				if err := w.opts.OnQuiesce(); err != nil {
					// Our state is not safely handed over (e.g. the commit failed): do
					// not claim TQuiesced. The mux times out, aborts the cutover and keeps
					// us as the single writer, so reopen the gate we just closed.
					if token != "" {
						w.Gate.openWith(token)
					}
					w.finish(0, true)
					continue
				}
			}
			w.finish(0, true)
			_ = w.dx.Send(wire.Frame{Type: wire.TQuiesced})
		case wire.TProbe:
			if string(f.Payload) == w.Gate.Token() && (w.opts.Healthy == nil || w.opts.Healthy()) {
				_ = w.dx.Send(wire.Frame{Type: wire.TProbeOK, Payload: f.Payload})
			}
		}
	}
}

func (w *Worker) rxEmpty() bool { return w.dx.RxLen() == 0 }

func (w *Worker) handle(f wire.Frame) {
	switch f.Type {
	case wire.TOpen:
		if w.opts.OnOpen != nil {
			w.opts.OnOpen(f.Conn, f.Payload, f.Flags&2 != 0)
		}
	case wire.TData:
		if w.opts.OnData != nil {
			w.opts.OnData(&Call{Conn: f.Conn, Seq: f.Seq, Payload: f.Payload, w: w})
		}
	case wire.TClose:
		if w.opts.OnClose != nil {
			w.opts.OnClose(f.Conn)
		}
	}
}

// WarmFile faults a file into the page cache without reading it into the
// heap: a read-only shared mapping plus madvise(MADV_WILLNEED), then a touch
// of one byte per page. No mlock: the kernel may evict it again under pressure.
func WarmFile(path string) (int64, error) {
	f, err := os.Open(path)
	if err != nil {
		return 0, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.Size() == 0 {
		return 0, err
	}
	size := info.Size()
	if size > 1<<30 {
		size = 1 << 30
	}
	mem, err := syscall.Mmap(int(f.Fd()), 0, int(size), syscall.PROT_READ, syscall.MAP_SHARED)
	if err != nil {
		return 0, err
	}
	defer syscall.Munmap(mem)
	ring.AdviseWillNeed(mem)
	var sum byte
	for i := 0; i < len(mem); i += 4096 {
		sum ^= mem[i]
	}
	_ = sum
	return size, nil
}

// Run is the usual main: start from the environment, serve until the mux goes away.
func Run(opts Options) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	w, err := Start(ctx, FromEnv(opts))
	cancel()
	if err != nil {
		return err
	}
	defer w.Close()
	err = w.Serve()
	if errors.Is(err, wire.ErrClosed) {
		return nil
	}
	return err
}
