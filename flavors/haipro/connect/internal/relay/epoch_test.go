package relay

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/hashicorp/yamux"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// holdTunnel completes a handshake with the given epoch and keeps the tunnel
// up (a yamux server answering nothing) until the test ends.
func holdTunnel(t *testing.T, url string, id *crypto.Identity, machine string, epoch uint64) (protocol.Welcome, *yamux.Session) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	_, data, err := conn.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var ch protocol.Challenge
	_ = json.Unmarshal(data, &ch)
	if !ch.HasFeature(protocol.FeatureTunnelEpoch) {
		t.Fatalf("challenge does not advertise %s: %+v", protocol.FeatureTunnelEpoch, ch)
	}
	targets := []string{"haipro"}
	input := protocol.HelloSigningInput(machine, ch.Nonce, origin, targets)
	if epoch > 0 {
		input = protocol.HelloSigningInputEpoch(machine, ch.Nonce, origin, targets, epoch)
	}
	hello := protocol.Hello{Type: "hello", Version: protocol.TunnelVersion, MachineID: machine, Nonce: ch.Nonce, Targets: targets, Epoch: epoch,
		Signature: crypto.B64.EncodeToString(ed25519.Sign(id.Private, input))}
	out, _ := json.Marshal(hello)
	if err := conn.Write(ctx, websocket.MessageText, out); err != nil {
		t.Fatal(err)
	}
	_, data, err = conn.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var w protocol.Welcome
	_ = json.Unmarshal(data, &w)
	if w.Type != "welcome" {
		_ = conn.CloseNow()
		return w, nil
	}
	cfg := yamux.DefaultConfig()
	cfg.LogOutput = io.Discard
	session, err := yamux.Server(websocket.NetConn(context.Background(), conn, websocket.MessageBinary), cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = session.Close() })
	return w, session
}

func waitEpoch(t *testing.T, hub *Hub, machine string, want uint64) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if s := hub.Status(machine); s.Online && s.Epoch == want {
			return
		}
		time.Sleep(2 * time.Millisecond)
	}
	t.Fatalf("machine %s never reached epoch %d (now %+v)", machine, want, hub.Status(machine))
}

func TestTunnelEpochOrdering(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	hub := NewHub(&fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}, origin, origin)
	hub.Logf = t.Logf
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)

	_, first := holdTunnel(t, url, id, "m_1", 100)
	waitEpoch(t, hub, "m_1", 100)
	// An older epoch (a stale daemon, a replayed reconnect) never displaces a newer live tunnel.
	if w, _ := holdTunnel(t, url, id, "m_1", 50); w.Type != "reject" || w.Code != protocol.CodeStaleEpoch {
		t.Fatalf("stale epoch: %+v", w)
	}
	if w, _ := holdTunnel(t, url, id, "m_1", 100); w.Code != protocol.CodeStaleEpoch {
		t.Fatalf("equal epoch: %+v", w)
	}
	// The epoch is signed: claiming one with a v1 signature fails.
	w := handshake(t, url, id, "m_1", func(h *protocol.Hello, _ string) { h.Epoch = 999 })
	if w.Type != "reject" || w.Code != protocol.CodeUnauthorized {
		t.Fatalf("unsigned epoch: %+v", w)
	}
	// A newer epoch takes over; the idle older tunnel is drained (closed) at once.
	_, second := holdTunnel(t, url, id, "m_1", 200)
	waitEpoch(t, hub, "m_1", 200)
	select {
	case <-first.CloseChan():
	case <-time.After(2 * time.Second):
		t.Fatal("idle replaced tunnel was not closed")
	}
	if second.IsClosed() {
		t.Fatal("new tunnel closed")
	}
	// A legacy daemon (no epoch) takes over as well; the idle epoch tunnel it
	// replaces is drained, i.e. closed at once.
	_, _ = holdTunnel(t, url, id, "m_1", 0)
	waitEpoch(t, hub, "m_1", 0)
	select {
	case <-second.CloseChan():
	case <-time.After(2 * time.Second):
		t.Fatal("legacy takeover must close the previous tunnel")
	}
}

func TestReplacedTunnelDrainsInFlightStreams(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	hub := NewHub(&fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}, origin, origin)
	hub.Logf = t.Logf
	hub.DrainTimeout = 5 * time.Second
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)

	_, old := holdTunnel(t, url, id, "m_1", 10)
	waitEpoch(t, hub, "m_1", 10)
	release := make(chan struct{})
	// The old daemon answers one slow request.
	go func() {
		s, err := old.AcceptStream()
		if err != nil {
			return
		}
		var req protocol.StreamRequest
		_ = protocol.ReadFrame(s, &req)
		<-release
		_ = protocol.WriteFrame(s, protocol.StreamResponse{Status: 200, Header: http.Header{}})
		_, _ = s.Write([]byte("old-tunnel-body"))
		_ = s.Close()
	}()
	type result struct {
		body string
		err  error
	}
	done := make(chan result, 1)
	go func() {
		resp, body, err := hub.Forward(context.Background(), "m_1", protocol.StreamRequest{Target: "haipro", Method: "GET", RequestURI: "/slow"}, nil)
		if err != nil {
			done <- result{err: err}
			return
		}
		defer body.Close()
		data, err := io.ReadAll(body)
		if resp.Status != 200 {
			err = io.ErrUnexpectedEOF
		}
		done <- result{string(data), err}
	}()
	time.Sleep(50 * time.Millisecond) // the slow request is now in flight on the old tunnel
	_, fresh := holdTunnel(t, url, id, "m_1", 20)
	waitEpoch(t, hub, "m_1", 20)
	// New requests go to the new tunnel immediately.
	go func() {
		s, err := fresh.AcceptStream()
		if err != nil {
			return
		}
		var req protocol.StreamRequest
		_ = protocol.ReadFrame(s, &req)
		_ = protocol.WriteFrame(s, protocol.StreamResponse{Status: 204, Header: http.Header{}})
		_ = s.Close()
	}()
	resp, body, err := hub.Forward(context.Background(), "m_1", protocol.StreamRequest{Target: "haipro", Method: "GET", RequestURI: "/new"}, nil)
	if err != nil || resp.Status != 204 {
		t.Fatalf("new request: %v %+v", err, resp)
	}
	body.Close()
	if old.IsClosed() {
		t.Fatal("the old tunnel must keep serving its in-flight stream")
	}
	close(release)
	r := <-done
	if r.err != nil || r.body != "old-tunnel-body" {
		t.Fatalf("in-flight request across the switch: %+v", r)
	}
	select {
	case <-old.CloseChan():
	case <-time.After(2 * time.Second):
		t.Fatal("drained tunnel was not closed")
	}
}

// TOCTOU: two handshakes of one machine both pass the pre-welcome epoch check;
// the older one registers last. It must lose, and the newer tunnel must survive.
func TestConcurrentHandshakeOlderEpochNeverDisplacesNewer(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	hub := NewHub(&fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}, origin, origin)
	hub.Logf = t.Logf
	paused, resume := make(chan struct{}), make(chan struct{})
	hub.beforeRegister = func(_ string, epoch uint64) {
		if epoch == 100 {
			close(paused)
			<-resume
		}
	}
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)

	olderDone := make(chan *yamux.Session, 1)
	go func() {
		w, s := holdTunnel(t, url, id, "m_1", 100)
		if w.Type != "welcome" {
			t.Errorf("older handshake should pass the pre-check: %+v", w)
		}
		olderDone <- s
	}()
	<-paused // epoch 100 is welcomed and about to register
	_, newer := holdTunnel(t, url, id, "m_1", 200)
	waitEpoch(t, hub, "m_1", 200)
	close(resume)
	older := <-olderDone
	select {
	case <-older.CloseChan():
	case <-time.After(2 * time.Second):
		t.Fatal("the losing older tunnel must be closed")
	}
	time.Sleep(50 * time.Millisecond)
	if s := hub.Status("m_1"); !s.Online || s.Epoch != 200 {
		t.Fatalf("newer tunnel must stay registered: %+v", s)
	}
	if newer.IsClosed() {
		t.Fatal("the newer live tunnel was killed by an older epoch")
	}
}

// A stream picked on the old tunnel just before an epoch switch is counted
// before the drain can look, so the old tunnel is not closed under it.
func TestStreamPickedBeforeSwitchIsNotDrainedAway(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	hub := NewHub(&fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}, origin, origin)
	hub.Logf = t.Logf
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)

	_, old := holdTunnel(t, url, id, "m_1", 10)
	waitEpoch(t, hub, "m_1", 10)
	go func() {
		s, err := old.AcceptStream()
		if err != nil {
			return
		}
		var req protocol.StreamRequest
		_ = protocol.ReadFrame(s, &req)
		_ = protocol.WriteFrame(s, protocol.StreamResponse{Status: 200, Header: http.Header{}})
		_, _ = s.Write([]byte("served-by-old"))
		_ = s.Close()
	}()
	picked, resume := make(chan struct{}), make(chan struct{})
	var once sync.Once
	hub.afterPick = func(string) {
		once.Do(func() { close(picked); <-resume })
	}
	type result struct {
		body string
		err  error
	}
	done := make(chan result, 1)
	go func() {
		resp, body, err := hub.Forward(context.Background(), "m_1", protocol.StreamRequest{Target: "haipro", Method: "GET", RequestURI: "/x"}, nil)
		if err != nil {
			done <- result{err: err}
			return
		}
		defer body.Close()
		data, err := io.ReadAll(body)
		if resp.Status != 200 {
			err = io.ErrUnexpectedEOF
		}
		done <- result{string(data), err}
	}()
	<-picked // the old tunnel is chosen, the stream not yet opened
	_, _ = holdTunnel(t, url, id, "m_1", 20)
	waitEpoch(t, hub, "m_1", 20)
	time.Sleep(50 * time.Millisecond) // give a wrong drain every chance to close the old tunnel
	if old.IsClosed() {
		t.Fatal("drain closed the old tunnel while a picked stream was pending")
	}
	close(resume)
	r := <-done
	if r.err != nil || r.body != "served-by-old" {
		t.Fatalf("picked stream across the switch: %+v", r)
	}
	select {
	case <-old.CloseChan():
	case <-time.After(2 * time.Second):
		t.Fatal("old tunnel not closed after its last stream")
	}
}

// Red team P1-5: a legacy hello (epoch 0, e.g. a downgraded daemon) replacing
// a live epoch tunnel used to close it at once, killing the streams in flight
// on it. It now drains like any make-before-break switch.
func TestLegacyHelloNeverKillsInFlightEpochStreams(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	hub := NewHub(&fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}, origin, origin)
	hub.Logf = t.Logf
	hub.DrainTimeout = 5 * time.Second
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)

	_, old := holdTunnel(t, url, id, "m_1", 10)
	waitEpoch(t, hub, "m_1", 10)
	release := make(chan struct{})
	go func() {
		s, err := old.AcceptStream()
		if err != nil {
			return
		}
		var req protocol.StreamRequest
		_ = protocol.ReadFrame(s, &req)
		<-release
		_ = protocol.WriteFrame(s, protocol.StreamResponse{Status: 200, Header: http.Header{}})
		_, _ = s.Write([]byte("in-flight-body"))
		_ = s.Close()
	}()
	type result struct {
		body string
		err  error
	}
	done := make(chan result, 1)
	go func() {
		_, body, err := hub.Forward(context.Background(), "m_1", protocol.StreamRequest{Target: "haipro", Method: "GET", RequestURI: "/slow"}, nil)
		if err != nil {
			done <- result{err: err}
			return
		}
		defer body.Close()
		data, err := io.ReadAll(body)
		done <- result{string(data), err}
	}()
	time.Sleep(50 * time.Millisecond) // in flight on the epoch-10 tunnel
	_, _ = holdTunnel(t, url, id, "m_1", 0)
	waitEpoch(t, hub, "m_1", 0)
	time.Sleep(50 * time.Millisecond)
	if old.IsClosed() {
		t.Fatal("a legacy hello must not kill the epoch tunnel's in-flight streams")
	}
	close(release)
	if r := <-done; r.err != nil || r.body != "in-flight-body" {
		t.Fatalf("in-flight request across a legacy takeover: %+v", r)
	}
	select {
	case <-old.CloseChan():
	case <-time.After(2 * time.Second):
		t.Fatal("drained tunnel was not closed")
	}
}

// Red team P2: Auth.Connected is recorded only for the tunnel that is still
// the machine's route. A slower handshake that was displaced between
// registering and recording must not report itself connected after the newer one.
func TestConnectedRecordedOnlyForCurrentTunnel(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	auth := &fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}
	hub := NewHub(auth, origin, origin)
	hub.Logf = t.Logf
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)
	paused, resume := make(chan struct{}), make(chan struct{})
	hub.beforeConnected = func(_ string, epoch uint64) {
		if epoch == 10 {
			close(paused)
			<-resume
		}
	}
	go func() { _, _ = holdTunnel(t, url, id, "m_1", 10) }()
	<-paused // epoch 10 is registered but has not recorded Connected yet
	_, _ = holdTunnel(t, url, id, "m_1", 20)
	waitEpoch(t, hub, "m_1", 20)
	close(resume)
	time.Sleep(100 * time.Millisecond)
	auth.mu.Lock()
	got := append([]string(nil), auth.connected...)
	auth.mu.Unlock()
	if len(got) != 1 {
		t.Fatalf("only the current tunnel may record Connected, got %v", got)
	}
}
