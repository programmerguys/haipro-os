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
	Logf         func(format string, args ...any)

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
	PID         int      `json:"pid"`
	UpdatedAt   int64    `json:"updatedAt"`
}

// ErrFatal wraps refusals that retrying cannot fix (a revoked machine).
var ErrFatal = errors.New("fatal")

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

// connectOnce dials, authenticates and serves one tunnel until it drops.
func (d *Daemon) connectOnce(ctx context.Context) error {
	tunnelURL, origin, err := d.tunnelURL()
	if err != nil {
		return fmt.Errorf("%w: %v", ErrFatal, err)
	}
	client, err := HTTPClient(d.Config.CAFile, 0)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrFatal, err)
	}
	dialCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(dialCtx, tunnelURL, &websocket.DialOptions{HTTPClient: client, CompressionMode: websocket.CompressionDisabled,
		HTTPHeader: http.Header{"User-Agent": {Agent}}})
	if err != nil {
		return fmt.Errorf("dial: %w", err)
	}
	conn.SetReadLimit(8 << 20)
	if err := d.handshake(dialCtx, conn, origin); err != nil {
		_ = conn.CloseNow()
		return err
	}
	cancel()
	netConn := websocket.NetConn(context.Background(), conn, websocket.MessageBinary)
	cfg := yamux.DefaultConfig()
	cfg.LogOutput = io.Discard
	cfg.EnableKeepAlive = true
	cfg.KeepAliveInterval = 20 * time.Second
	cfg.ConnectionWriteTimeout = 15 * time.Second
	session, err := yamux.Server(netConn, cfg)
	if err != nil {
		_ = conn.CloseNow()
		return err
	}
	defer session.Close()
	d.logf("daemon: tunnel up to %s as %s, targets %v", origin, d.Config.MachineID, d.Gate.Targets())
	d.setStatus(func(s *Status) { s.State, s.ConnectedAt, s.LastError = "connected", time.Now().Unix(), "" })
	stop := context.AfterFunc(ctx, func() { _ = session.Close() })
	defer stop()
	for {
		stream, err := session.AcceptStream()
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return fmt.Errorf("tunnel closed: %w", err)
		}
		go d.handleStream(ctx, stream)
	}
}

func (d *Daemon) handshake(ctx context.Context, conn *websocket.Conn, origin string) error {
	kind, data, err := conn.Read(ctx)
	if err != nil {
		return fmt.Errorf("handshake: %w", err)
	}
	var challenge protocol.Challenge
	if kind != websocket.MessageText || json.Unmarshal(data, &challenge) != nil || challenge.Type != "challenge" || challenge.Nonce == "" {
		return errors.New("handshake: challenge expected")
	}
	if challenge.Version != protocol.TunnelVersion {
		return fmt.Errorf("%w: server speaks tunnel version %d, want %d", ErrFatal, challenge.Version, protocol.TunnelVersion)
	}
	targets := d.Gate.Targets()
	hello := protocol.Hello{Type: "hello", Version: protocol.TunnelVersion, MachineID: d.Config.MachineID, Nonce: challenge.Nonce, Targets: targets, Agent: Agent,
		Signature: crypto.B64.EncodeToString(signHello(d.Identity, d.Config.MachineID, challenge.Nonce, origin, targets))}
	out, _ := json.Marshal(hello)
	if err := conn.Write(ctx, websocket.MessageText, out); err != nil {
		return fmt.Errorf("handshake: %w", err)
	}
	kind, data, err = conn.Read(ctx)
	if err != nil {
		return fmt.Errorf("handshake: %w", err)
	}
	var welcome protocol.Welcome
	if kind != websocket.MessageText || json.Unmarshal(data, &welcome) != nil {
		return errors.New("handshake: welcome expected")
	}
	if welcome.Type != "welcome" || welcome.MachineID != d.Config.MachineID {
		switch welcome.Code {
		case protocol.CodeMachineRevoked, protocol.CodeMachineSuspended:
			return fmt.Errorf("%w: server refused the machine: %s", ErrFatal, welcome.Code)
		}
		return fmt.Errorf("handshake refused: %s", welcome.Code)
	}
	return nil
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
