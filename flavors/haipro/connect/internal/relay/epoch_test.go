package relay

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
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
	// A legacy daemon (no epoch) still replaces the tunnel at once, as before.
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
