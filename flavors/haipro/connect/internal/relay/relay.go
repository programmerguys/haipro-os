// Package relay keeps one outbound tunnel per desktop machine and forwards
// already-authenticated phone requests through it.
//
// A tunnel is a WebSocket the daemon dials to the control plane. After an
// Ed25519 challenge/response handshake the WebSocket carries a yamux session;
// the relay opens one yamux stream per request, writes a StreamRequest frame
// and the body, and streams back the StreamResponse frame and body (SSE
// included) until the daemon closes the stream. A raw TCP stream (DialTCP)
// uses the same framing for its request and answer, then carries raw bytes.
package relay

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/hashicorp/yamux"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// MachineAuth is what the relay needs from the registry.
type MachineAuth interface {
	// MachineKey returns an active machine's Ed25519 public key, or a protocol error.
	MachineKey(machineID string) (ed25519.PublicKey, error)
	// Connected records a successful handshake and the advertised targets.
	Connected(machineID string, targets []string)
}

// Hub tracks live tunnels.
type Hub struct {
	Auth MachineAuth
	// ServerOrigin is the control-plane origin daemons sign into their hello.
	ServerOrigin string
	// TunnelOrigin is announced to daemons in the welcome message.
	TunnelOrigin string
	// HandshakeTimeout bounds the challenge/response exchange.
	HandshakeTimeout time.Duration
	// ResponseTimeout bounds the wait for a StreamResponse header.
	ResponseTimeout time.Duration
	// MaxTCPPerMachine bounds concurrent raw TCP streams per machine (default 32).
	MaxTCPPerMachine int
	// DrainTimeout bounds how long a replaced tunnel (FeatureTunnelEpoch)
	// keeps serving the streams already on it (default 30 s).
	DrainTimeout time.Duration
	Logf         func(format string, args ...any)

	mu      sync.Mutex
	tunnels map[string]*tunnel

	// Test-only seams (nil in production) that pause at the two interleavings
	// the tunnel-epoch races depend on.
	beforeRegister  func(machineID string, epoch uint64)
	afterPick       func(machineID string)
	beforeConnected func(machineID string, epoch uint64)
}

type tunnel struct {
	machineID string
	targets   map[string]bool
	session   *yamux.Session
	since     time.Time
	tcpOpen   atomic.Int64
	// epoch is the daemon's tunnel epoch (0: legacy daemon, replaced at once).
	epoch uint64
	// inflight counts streams the relay opened and has not finished.
	inflight atomic.Int64
	idle     chan struct{} // signalled when inflight drops to zero
}

func (t *tunnel) begin() { t.inflight.Add(1) }

func (t *tunnel) end() {
	if t.inflight.Add(-1) == 0 {
		select {
		case t.idle <- struct{}{}:
		default:
		}
	}
}

// NewHub returns a hub with default timeouts.
func NewHub(auth MachineAuth, serverOrigin, tunnelOrigin string) *Hub {
	return &Hub{Auth: auth, ServerOrigin: serverOrigin, TunnelOrigin: tunnelOrigin,
		HandshakeTimeout: 15 * time.Second, ResponseTimeout: 60 * time.Second, Logf: log.Printf, tunnels: map[string]*tunnel{}}
}

func (h *Hub) logf(format string, args ...any) {
	if h.Logf != nil {
		h.Logf(format, args...)
	}
}

// Status describes a live tunnel.
type Status struct {
	Online  bool
	Targets []string
	Since   time.Time
	Epoch   uint64
}

// Status reports whether a machine has a live tunnel.
func (h *Hub) Status(machineID string) Status {
	h.mu.Lock()
	defer h.mu.Unlock()
	t, ok := h.tunnels[machineID]
	if !ok || t.session.IsClosed() {
		return Status{}
	}
	s := Status{Online: true, Since: t.since, Epoch: t.epoch}
	for name := range t.targets {
		s.Targets = append(s.Targets, name)
	}
	return s
}

// Disconnect closes a machine's tunnel (on revocation).
func (h *Hub) Disconnect(machineID string) {
	h.mu.Lock()
	t := h.tunnels[machineID]
	delete(h.tunnels, machineID)
	h.mu.Unlock()
	if t != nil {
		_ = t.session.Close()
	}
}

// Close closes every tunnel.
func (h *Hub) Close() {
	h.mu.Lock()
	all := h.tunnels
	h.tunnels = map[string]*tunnel{}
	h.mu.Unlock()
	for _, t := range all {
		_ = t.session.Close()
	}
}

// ServeTunnel upgrades a daemon's request, authenticates it and keeps the
// tunnel until it drops. It returns when the tunnel is gone.
func (h *Hub) ServeTunnel(w http.ResponseWriter, r *http.Request) {
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		return
	}
	conn.SetReadLimit(8 << 20)
	ctx, cancel := context.WithTimeout(r.Context(), h.HandshakeTimeout)
	machineID, targets, epoch, err := h.handshake(ctx, conn)
	cancel()
	if err == nil && epoch > 0 {
		h.mu.Lock()
		current := h.tunnels[machineID]
		if current != nil && !current.session.IsClosed() && current.epoch >= epoch {
			err = protocol.Errorf(http.StatusConflict, protocol.CodeStaleEpoch, "a newer tunnel of this machine is live")
		}
		h.mu.Unlock()
	}
	if err != nil {
		code := protocol.CodeOf(err)
		if code == "" {
			code = protocol.CodeUnauthorized
		}
		reject, _ := json.Marshal(protocol.Welcome{Type: "reject", Code: code})
		wctx, wcancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = conn.Write(wctx, websocket.MessageText, reject)
		wcancel()
		_ = conn.Close(websocket.StatusPolicyViolation, code)
		h.logf("relay: tunnel refused (%s) from %s", code, r.RemoteAddr)
		return
	}
	welcome, _ := json.Marshal(protocol.Welcome{Type: "welcome", MachineID: machineID, TunnelOrigin: h.TunnelOrigin})
	wctx, wcancel := context.WithTimeout(r.Context(), h.HandshakeTimeout)
	err = conn.Write(wctx, websocket.MessageText, welcome)
	wcancel()
	if err != nil {
		_ = conn.CloseNow()
		return
	}
	// From here the WebSocket is a byte stream for yamux. The relay opens streams (yamux client).
	netConn := websocket.NetConn(context.Background(), conn, websocket.MessageBinary)
	cfg := yamux.DefaultConfig()
	cfg.LogOutput = io.Discard
	cfg.EnableKeepAlive = true
	cfg.KeepAliveInterval = 20 * time.Second
	cfg.ConnectionWriteTimeout = 15 * time.Second
	session, err := yamux.Client(netConn, cfg)
	if err != nil {
		_ = conn.CloseNow()
		return
	}
	t := &tunnel{machineID: machineID, targets: map[string]bool{}, session: session, since: time.Now(), epoch: epoch, idle: make(chan struct{}, 1)}
	for _, name := range targets {
		t.targets[name] = true
	}
	if h.beforeRegister != nil {
		h.beforeRegister(machineID, epoch)
	}
	h.mu.Lock()
	old := h.tunnels[machineID]
	// Re-check under the lock that installs the tunnel: the check before the
	// welcome can race a concurrent handshake of the same machine, and an
	// older epoch must never displace (and then kill) a newer live tunnel.
	if epoch > 0 && old != nil && !old.session.IsClosed() && old.epoch >= epoch {
		h.mu.Unlock()
		_ = session.Close()
		h.logf("relay: machine %s tunnel epoch %d lost the race to live epoch %d; closed", machineID, epoch, old.epoch)
		return
	}
	h.tunnels[machineID] = t
	h.mu.Unlock()
	if old != nil {
		if old.epoch > 0 && (epoch > old.epoch || epoch == 0) {
			// Make-before-break: new streams already go to t; old finishes what it
			// carries. That includes a legacy (epoch 0) hello replacing an epoch
			// tunnel, e.g. a downgraded daemon: it must not kill streams in flight.
			go h.drain(old)
		} else {
			_ = old.session.Close() // Both legacy: the newest connection of a machine wins at once.
		}
	}
	if h.beforeConnected != nil {
		h.beforeConnected(machineID, epoch)
	}
	// Record the connection only if this tunnel is still the machine's route: a
	// newer tunnel may have replaced it meanwhile, and its Connected (with its
	// own targets) must not be overwritten by ours.
	h.mu.Lock()
	current := h.tunnels[machineID] == t && !session.IsClosed()
	h.mu.Unlock()
	if current {
		h.Auth.Connected(machineID, targets)
	}
	h.logf("relay: machine %s online with targets %v (tunnel epoch %d)", machineID, targets, epoch)
	select {
	case <-session.CloseChan():
	case <-r.Context().Done():
		_ = session.Close()
	}
	h.mu.Lock()
	if h.tunnels[machineID] == t {
		delete(h.tunnels, machineID)
	}
	h.mu.Unlock()
	h.logf("relay: machine %s offline", machineID)
}

// drain closes a replaced tunnel once the streams it carries are finished.
func (h *Hub) drain(t *tunnel) {
	timeout := h.DrainTimeout
	if timeout <= 0 {
		timeout = 30 * time.Second
	}
	deadline := time.NewTimer(timeout)
	defer deadline.Stop()
	for t.inflight.Load() > 0 {
		select {
		case <-t.idle:
		case <-t.session.CloseChan():
			return
		case <-deadline.C:
			h.logf("relay: machine %s tunnel epoch %d still busy after %s; closing", t.machineID, t.epoch, timeout)
			_ = t.session.Close()
			return
		}
	}
	h.logf("relay: machine %s tunnel epoch %d drained", t.machineID, t.epoch)
	_ = t.session.Close()
}

func (h *Hub) handshake(ctx context.Context, conn *websocket.Conn) (string, []string, uint64, error) {
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return "", nil, 0, err
	}
	nonce := crypto.B64.EncodeToString(raw)
	challenge, _ := json.Marshal(protocol.Challenge{Type: "challenge", Version: protocol.TunnelVersion, Nonce: nonce,
		Features: []string{protocol.FeatureTunnelEpoch}})
	if err := conn.Write(ctx, websocket.MessageText, challenge); err != nil {
		return "", nil, 0, err
	}
	kind, data, err := conn.Read(ctx)
	if err != nil {
		return "", nil, 0, err
	}
	var hello protocol.Hello
	if kind != websocket.MessageText || len(data) > 64<<10 || json.Unmarshal(data, &hello) != nil || hello.Type != "hello" {
		return "", nil, 0, protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "hello expected")
	}
	if hello.Version != protocol.TunnelVersion || hello.Nonce != nonce || !protocol.ValidMachineID(hello.MachineID) || len(hello.Targets) > 64 {
		return "", nil, 0, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "hello invalid")
	}
	seen := map[string]bool{}
	for _, name := range hello.Targets {
		if !protocol.ValidTarget(name) || seen[name] {
			return "", nil, 0, protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "target name invalid")
		}
		seen[name] = true
	}
	key, err := h.Auth.MachineKey(hello.MachineID)
	if err != nil {
		return "", nil, 0, err
	}
	input := protocol.HelloSigningInput(hello.MachineID, nonce, h.ServerOrigin, hello.Targets)
	if hello.Epoch > 0 {
		input = protocol.HelloSigningInputEpoch(hello.MachineID, nonce, h.ServerOrigin, hello.Targets, hello.Epoch)
	}
	sig, err := crypto.B64.DecodeString(hello.Signature)
	if err != nil || !ed25519.Verify(key, input, sig) {
		return "", nil, 0, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "hello signature")
	}
	return hello.MachineID, hello.Targets, hello.Epoch, nil
}

// ErrOffline reports a machine without a live tunnel.
var ErrOffline = protocol.Errorf(http.StatusServiceUnavailable, protocol.CodeMachineOffline, "machine has no live tunnel")

// Forward relays one request to a machine's target. The caller must close
// the returned body. Body bytes must already be bounded by the caller.
func (h *Hub) Forward(ctx context.Context, machineID string, req protocol.StreamRequest, body []byte) (*protocol.StreamResponse, io.ReadCloser, error) {
	// Count the stream under the same lock that picks the tunnel, so a drain
	// started by a concurrent epoch switch cannot see it idle and close it.
	h.mu.Lock()
	t := h.tunnels[machineID]
	if t != nil {
		t.begin()
	}
	h.mu.Unlock()
	if h.afterPick != nil {
		h.afterPick(machineID)
	}
	if t == nil {
		return nil, nil, ErrOffline
	}
	if t.session.IsClosed() {
		t.end()
		return nil, nil, ErrOffline
	}
	if !t.targets[req.Target] {
		t.end()
		return nil, nil, protocol.Errorf(http.StatusNotFound, protocol.CodeTargetNotFound, "machine does not serve target %q", req.Target)
	}
	stream, err := t.session.OpenStream()
	if err != nil {
		t.end()
		return nil, nil, ErrOffline
	}
	req.BodyLength = int64(len(body))
	// Abort the stream as soon as the phone goes away.
	stop := context.AfterFunc(ctx, func() { _ = stream.Close() })
	fail := func(err error) (*protocol.StreamResponse, io.ReadCloser, error) {
		stop()
		_ = stream.Close()
		t.end()
		return nil, nil, err
	}
	_ = stream.SetWriteDeadline(time.Now().Add(h.ResponseTimeout))
	if err := protocol.WriteFrame(stream, req); err != nil {
		return fail(ErrOffline)
	}
	if len(body) > 0 {
		if _, err := stream.Write(body); err != nil {
			return fail(ErrOffline)
		}
	}
	_ = stream.SetWriteDeadline(time.Time{})
	_ = stream.SetReadDeadline(time.Now().Add(h.ResponseTimeout))
	var resp protocol.StreamResponse
	if err := protocol.ReadFrame(stream, &resp); err != nil {
		if ctx.Err() != nil {
			return fail(ctx.Err())
		}
		return fail(protocol.Errorf(http.StatusGatewayTimeout, protocol.CodeMachineOffline, "no answer from the machine"))
	}
	_ = stream.SetReadDeadline(time.Time{})
	if resp.Status < 100 || resp.Status > 999 {
		return fail(protocol.Errorf(http.StatusBadGateway, protocol.CodeInternal, "invalid answer from the machine"))
	}
	return &resp, &streamBody{stream: stream, stop: stop, done: t.end}, nil
}

type streamBody struct {
	stream *yamux.Stream
	stop   func() bool
	done   func()
	once   sync.Once
}

func (b *streamBody) Read(p []byte) (int, error) {
	n, err := b.stream.Read(p)
	if errors.Is(err, yamux.ErrStreamClosed) {
		err = io.EOF
	}
	return n, err
}

func (b *streamBody) Close() error {
	b.once.Do(func() {
		b.stop()
		_ = b.stream.Close()
		b.done()
	})
	return nil
}
