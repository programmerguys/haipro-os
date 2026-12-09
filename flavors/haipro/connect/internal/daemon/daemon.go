// Package daemon is the desktop side of HaiPro Connect: it keeps one outbound
// tunnel to the self-hosted relay (reconnecting with exponential backoff) and
// hands every relayed request to the loopback gate.
package daemon

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/rand/v2"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/hashicorp/yamux"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/gate"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/tcpbridge"
)

// Agent is sent in the hello for diagnostics.
const Agent = "haipro-connect/1"

// Daemon keeps the tunnel up.
type Daemon struct {
	Config   *Config
	Identity *crypto.Identity
	Gate     *gate.Gate
	// Dir receives status.json ("" disables status writes).
	Dir string
	// BackoffMin/BackoffMax bound reconnect delays (defaults 1 s / 60 s).
	BackoffMin, BackoffMax time.Duration
	// MaxBodyBytes bounds a relayed request body (default 16 MiB).
	MaxBodyBytes int64
	// DrainTimeout bounds how long a replaced tunnel may keep serving after a
	// Rotate (the relay normally closes it as soon as it is idle; default 35 s).
	DrainTimeout time.Duration
	Logf         func(format string, args ...any)

	rotate  chan chan error
	rotOnce sync.Once

	epochMu     sync.Mutex
	epochLast   uint64
	epochLoaded bool
	now         func() time.Time // test seam (nil: time.Now)

	// liveDone is non-nil while a tunnel is up and closed when it goes down
	// (guarded by mu), so Rotate can fail fast instead of waiting on a
	// connect loop that is not listening.
	liveDone chan struct{}

	mu        sync.Mutex
	status    Status
	lastWrite time.Time
	pending   bool
	// writeMu orders status writes; after Run returns no write may land (the directory may be gone).
	writeMu sync.Mutex
	closed  bool
}

// Status is the daemon's last known state.
type Status struct {
	State       string   `json:"state"` // connecting, connected, backoff, stopped, fatal
	Server      string   `json:"server"`
	MachineID   string   `json:"machineId"`
	Targets     []string `json:"targets"`
	ConnectedAt int64    `json:"connectedAt,omitempty"`
	LastError   string   `json:"lastError,omitempty"`
	Attempts    int      `json:"attempts"`
	Requests    int64    `json:"requests"`
	NextRetryAt int64    `json:"nextRetryAt,omitempty"`
	// TunnelEpoch is the live tunnel's epoch (0 against a relay without FeatureTunnelEpoch).
	TunnelEpoch uint64 `json:"tunnelEpoch,omitempty"`
	Rotations   int    `json:"rotations,omitempty"`
	PID         int    `json:"pid"`
	UpdatedAt   int64  `json:"updatedAt"`
}

// ErrFatal wraps refusals that retrying cannot fix (a revoked machine).
var ErrFatal = errors.New("fatal")

// ErrRotateUnsupported means the relay does not advertise FeatureTunnelEpoch,
// so a new tunnel would cut the old one; the live tunnel is left alone.
var ErrRotateUnsupported = errors.New("relay does not support make-before-break tunnel rotation")

// ErrNotConnected means there is no live tunnel to rotate.
var ErrNotConnected = errors.New("no live tunnel")

func (d *Daemon) rotateChan() chan chan error {
	d.rotOnce.Do(func() { d.rotate = make(chan chan error) })
	return d.rotate
}

// Rotate replaces the live tunnel make-before-break: a new tunnel with a
// higher epoch is dialed and authenticated while the old one keeps serving;
// only once the relay routes new streams to it does the old tunnel drain and
// close. If the new tunnel cannot be made, the old one is untouched.
func (d *Daemon) Rotate(ctx context.Context) error {
	d.mu.Lock()
	up := d.liveDone
	d.mu.Unlock()
	if up == nil {
		return ErrNotConnected // backing off or not started: nobody would take the request
	}
	reply := make(chan error, 1)
	select {
	case d.rotateChan() <- reply:
	case <-up:
		return ErrNotConnected
	case <-ctx.Done():
		return ErrNotConnected
	}
	select {
	case err := <-reply:
		return err
	case <-ctx.Done():
		return ctx.Err()
	}
}

// nextEpoch is monotonic across reconnects and, when Dir is set, across
// restarts and wall-clock steps backwards: it is max(now, last+1), where last
// is persisted in Dir/EpochFile before the epoch is used. A clock before 1970
// (UnixNano <= 0, e.g. an RTC-less board at boot) never yields 0, which the
// relay would read as a legacy daemon. Without Dir it stays monotonic in memory.
func (d *Daemon) nextEpoch() uint64 {
	d.epochMu.Lock()
	defer d.epochMu.Unlock()
	if !d.epochLoaded {
		d.epochLoaded = true
		if d.Dir != "" {
			if raw, err := os.ReadFile(filepath.Join(d.Dir, EpochFile)); err == nil {
				if v, err := strconv.ParseUint(strings.TrimSpace(string(raw)), 10, 64); err == nil {
					d.epochLast = v
				}
			}
		}
	}
	clock := d.now
	if clock == nil {
		clock = time.Now
	}
	next := uint64(1)
	if ns := clock().UnixNano(); ns > 0 {
		next = uint64(ns)
	}
	if next <= d.epochLast {
		next = d.epochLast + 1
	}
	d.epochLast = next
	if d.Dir != "" {
		if err := crypto.WriteFileAtomic(filepath.Join(d.Dir, EpochFile), []byte(strconv.FormatUint(next, 10)+"\n")); err != nil {
			d.logf("daemon: cannot persist the tunnel epoch (monotonic in memory only): %v", err)
		}
	}
	return next
}

func (d *Daemon) logf(format string, args ...any) {
	if d.Logf != nil {
		d.Logf(format, args...)
	} else {
		log.Printf(format, args...)
	}
}

func (d *Daemon) setStatus(change func(*Status)) {
	d.mu.Lock()
	change(&d.status)
	d.status.Server, d.status.MachineID, d.status.Targets = d.Config.Server, d.Config.MachineID, d.Gate.Targets()
	d.status.PID, d.status.UpdatedAt = os.Getpid(), time.Now().Unix()
	snapshot := d.status
	d.lastWrite = time.Now()
	d.mu.Unlock()
	d.writeMu.Lock()
	defer d.writeMu.Unlock()
	if d.Dir != "" && !d.closed {
		data, _ := json.MarshalIndent(snapshot, "", "  ")
		if err := crypto.WriteFileAtomic(filepath.Join(d.Dir, StatusFile), append(data, '\n')); err != nil {
			d.logf("daemon: cannot write status: %v", err)
		}
	}
}

// countRequest bumps the request counter and persists it at most once a
// second (a trailing write catches the last burst) to avoid I/O per request.
func (d *Daemon) countRequest() {
	d.mu.Lock()
	d.status.Requests++
	if d.pending {
		d.mu.Unlock()
		return
	}
	wait := time.Second - time.Since(d.lastWrite)
	d.pending = true
	d.mu.Unlock()
	if wait < 0 {
		wait = 0
	}
	time.AfterFunc(wait, func() {
		d.mu.Lock()
		d.pending = false
		d.mu.Unlock()
		d.setStatus(func(*Status) {})
	})
}

// Snapshot returns the current status.
func (d *Daemon) Snapshot() Status {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.status
}

// Run keeps the tunnel up until ctx ends or the server refuses the machine for good.
func (d *Daemon) Run(ctx context.Context) error {
	d.writeMu.Lock()
	d.closed = false
	d.writeMu.Unlock()
	defer func() {
		d.writeMu.Lock()
		d.closed = true
		d.writeMu.Unlock()
	}()
	min, max := d.BackoffMin, d.BackoffMax
	if min <= 0 {
		min = time.Second
	}
	if max < min {
		max = 60 * time.Second
	}
	delay := min
	for attempt := 1; ; attempt++ {
		d.setStatus(func(s *Status) { s.State, s.Attempts, s.NextRetryAt = "connecting", attempt, 0 })
		started := time.Now()
		err := d.connectOnce(ctx)
		if ctx.Err() != nil {
			d.setStatus(func(s *Status) { s.State = "stopped" })
			return nil
		}
		if errors.Is(err, ErrFatal) {
			d.setStatus(func(s *Status) { s.State, s.LastError = "fatal", err.Error() })
			return err
		}
		if time.Since(started) > 30*time.Second {
			delay = min // A tunnel that stayed up resets the backoff.
		}
		wait := delay/2 + rand.N(delay/2+1) // Jitter so a fleet does not reconnect in lockstep.
		d.logf("daemon: tunnel down (%v); retrying in %s", err, wait.Round(time.Millisecond))
		d.setStatus(func(s *Status) {
			s.State, s.ConnectedAt, s.NextRetryAt = "backoff", 0, time.Now().Add(wait).Unix()
			if err != nil {
				s.LastError = err.Error()
			}
		})
		select {
		case <-ctx.Done():
			d.setStatus(func(s *Status) { s.State = "stopped" })
			return nil
		case <-time.After(wait):
		}
		if delay *= 2; delay > max {
			delay = max
		}
	}
}

func (d *Daemon) tunnelURL() (string, string, error) {
	origin, err := protocol.NormalizeOrigin(d.Config.Server)
	if err != nil {
		return "", "", err
	}
	return origin + protocol.PathTunnel, origin, nil
}

// live is one authenticated tunnel.
type live struct {
	session  *yamux.Session
	epoch    uint64
	rotating bool // the relay advertised FeatureTunnelEpoch
}

// dialTunnel dials and authenticates one tunnel and starts its yamux session.
func (d *Daemon) dialTunnel(ctx context.Context) (*live, error) {
	tunnelURL, origin, err := d.tunnelURL()
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrFatal, err)
	}
	client, err := HTTPClient(d.Config.CAFile, 0)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrFatal, err)
	}
	dialCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(dialCtx, tunnelURL, &websocket.DialOptions{HTTPClient: client, CompressionMode: websocket.CompressionDisabled,
		HTTPHeader: http.Header{"User-Agent": {Agent}}})
	if err != nil {
		return nil, fmt.Errorf("dial: %w", err)
	}
	conn.SetReadLimit(8 << 20)
	epoch, err := d.handshake(dialCtx, conn, origin)
	if err != nil {
		_ = conn.CloseNow()
		return nil, err
	}
	netConn := websocket.NetConn(context.Background(), conn, websocket.MessageBinary)
	cfg := yamux.DefaultConfig()
	cfg.LogOutput = io.Discard
	cfg.EnableKeepAlive = true
	cfg.KeepAliveInterval = 20 * time.Second
	cfg.ConnectionWriteTimeout = 15 * time.Second
	session, err := yamux.Server(netConn, cfg)
	if err != nil {
		_ = conn.CloseNow()
		return nil, err
	}
	return &live{session: session, epoch: epoch, rotating: epoch > 0}, nil
}

// accept serves one tunnel's streams until it closes; done receives the reason.
func (d *Daemon) accept(ctx context.Context, t *live, done chan<- error) {
	for {
		stream, err := t.session.AcceptStream()
		if err != nil {
			done <- err
			return
		}
		go d.handleStream(ctx, stream)
	}
}

// connectOnce dials, authenticates and serves tunnels until the live one drops.
func (d *Daemon) connectOnce(ctx context.Context) error {
	cur, err := d.dialTunnel(ctx)
	if err != nil {
		return err
	}
	up := make(chan struct{})
	d.mu.Lock()
	d.liveDone = up
	d.mu.Unlock()
	defer func() {
		d.mu.Lock()
		if d.liveDone == up {
			d.liveDone = nil
		}
		d.mu.Unlock()
		close(up)
	}()
	_, origin, _ := d.tunnelURL()
	d.logf("daemon: tunnel up to %s as %s, targets %v (epoch %d)", origin, d.Config.MachineID, d.Gate.Targets(), cur.epoch)
	d.setStatus(func(s *Status) {
		s.State, s.ConnectedAt, s.LastError, s.TunnelEpoch = "connected", time.Now().Unix(), "", cur.epoch
	})
	done := make(chan error, 1)
	go d.accept(ctx, cur, done)
	defer func() { _ = cur.session.Close() }()
	rotate := d.rotateChan()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case err := <-done:
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return fmt.Errorf("tunnel closed: %w", err)
		case reply := <-rotate:
			if !cur.rotating {
				reply <- ErrRotateUnsupported
				continue
			}
			next, err := d.dialTunnel(ctx)
			if err != nil {
				// Make failed: nothing was broken, the old tunnel keeps serving.
				reply <- fmt.Errorf("rotate: %w", err)
				continue
			}
			nextDone := make(chan error, 1)
			go d.accept(ctx, next, nextDone)
			old := cur
			// The old accept loop ends when the relay closes it after draining;
			// its in-flight streams keep running on their own goroutines.
			go func() {
				timeout := d.DrainTimeout
				if timeout <= 0 {
					timeout = 35 * time.Second
				}
				select {
				case <-old.session.CloseChan():
				case <-time.After(timeout):
					_ = old.session.Close()
				case <-ctx.Done():
					_ = old.session.Close()
				}
			}()
			cur, done = next, nextDone
			d.logf("daemon: tunnel rotated make-before-break: epoch %d -> %d", old.epoch, cur.epoch)
			d.setStatus(func(s *Status) { s.TunnelEpoch, s.ConnectedAt = cur.epoch, time.Now().Unix(); s.Rotations++ })
			reply <- nil
		}
	}
}

func (d *Daemon) handshake(ctx context.Context, conn *websocket.Conn, origin string) (uint64, error) {
	kind, data, err := conn.Read(ctx)
	if err != nil {
		return 0, fmt.Errorf("handshake: %w", err)
	}
	var challenge protocol.Challenge
	if kind != websocket.MessageText || json.Unmarshal(data, &challenge) != nil || challenge.Type != "challenge" || challenge.Nonce == "" {
		return 0, errors.New("handshake: challenge expected")
	}
	if challenge.Version != protocol.TunnelVersion {
		return 0, fmt.Errorf("%w: server speaks tunnel version %d, want %d", ErrFatal, challenge.Version, protocol.TunnelVersion)
	}
	targets := d.Gate.Targets()
	hello := protocol.Hello{Type: "hello", Version: protocol.TunnelVersion, MachineID: d.Config.MachineID, Nonce: challenge.Nonce, Targets: targets, Agent: Agent}
	if challenge.HasFeature(protocol.FeatureTunnelEpoch) {
		hello.Epoch = d.nextEpoch()
		hello.Signature = crypto.B64.EncodeToString(ed25519Sign(d.Identity,
			protocol.HelloSigningInputEpoch(d.Config.MachineID, challenge.Nonce, origin, targets, hello.Epoch)))
	} else {
		hello.Signature = crypto.B64.EncodeToString(signHello(d.Identity, d.Config.MachineID, challenge.Nonce, origin, targets))
	}
	out, _ := json.Marshal(hello)
	if err := conn.Write(ctx, websocket.MessageText, out); err != nil {
		return 0, fmt.Errorf("handshake: %w", err)
	}
	kind, data, err = conn.Read(ctx)
	if err != nil {
		return 0, fmt.Errorf("handshake: %w", err)
	}
	var welcome protocol.Welcome
	if kind != websocket.MessageText || json.Unmarshal(data, &welcome) != nil {
		return 0, errors.New("handshake: welcome expected")
	}
	if welcome.Type != "welcome" || welcome.MachineID != d.Config.MachineID {
		switch welcome.Code {
		case protocol.CodeMachineRevoked, protocol.CodeMachineSuspended:
			return 0, fmt.Errorf("%w: server refused the machine: %s", ErrFatal, welcome.Code)
		}
		return 0, fmt.Errorf("handshake refused: %s", welcome.Code)
	}
	return hello.Epoch, nil
}

func signHello(id *crypto.Identity, machineID, nonce, origin string, targets []string) []byte {
	return ed25519Sign(id, protocol.HelloSigningInput(machineID, nonce, origin, targets))
}

func (d *Daemon) handleStream(ctx context.Context, stream *yamux.Stream) {
	defer stream.Close()
	_ = stream.SetReadDeadline(time.Now().Add(30 * time.Second))
	var req protocol.StreamRequest
	if err := protocol.ReadFrame(stream, &req); err != nil {
		return
	}
	switch req.Kind {
	case protocol.StreamKindHTTP:
	case protocol.StreamKindTCP:
		_ = stream.SetReadDeadline(time.Time{})
		d.countRequest()
		stats, err := d.Gate.ServeTCP(ctx, &req, tcpbridge.Stream{S: stream})
		if err != nil && ctx.Err() == nil {
			d.logf("daemon: tcp -> %s ended: %v (%d bytes out, %d in)", req.Target, err, stats.AToB, stats.BToA)
		}
		return
	default:
		_ = protocol.WriteFrame(stream, protocol.StreamResponse{Status: http.StatusBadRequest, Header: http.Header{}})
		return
	}
	limit := d.MaxBodyBytes
	if limit <= 0 {
		limit = 16 << 20
	}
	if req.BodyLength < 0 || req.BodyLength > limit {
		_ = protocol.WriteFrame(stream, protocol.StreamResponse{Status: http.StatusRequestEntityTooLarge, Header: http.Header{}})
		return
	}
	body := make([]byte, req.BodyLength)
	if _, err := io.ReadFull(stream, body); err != nil {
		return
	}
	_ = stream.SetReadDeadline(time.Time{})
	reqCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	// The relay sends nothing after the body; a read returning means it closed the stream (phone gone).
	go func() {
		var one [1]byte
		_, _ = stream.Read(one[:])
		cancel()
	}()
	d.countRequest()
	respond := func(resp protocol.StreamResponse) error { return protocol.WriteFrame(stream, resp) }
	if err := d.Gate.Serve(reqCtx, &req, bytes.NewReader(body), respond, stream); err != nil && reqCtx.Err() == nil {
		d.logf("daemon: %s %s -> %s: %v", req.Method, pathOnly(req.RequestURI), req.Target, err)
	}
}

func pathOnly(uri string) string {
	if i := strings.IndexByte(uri, '?'); i >= 0 {
		return uri[:i]
	}
	return uri
}
