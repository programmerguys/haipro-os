package relay

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

type fakeAuth struct {
	mu        sync.Mutex
	keys      map[string]ed25519.PublicKey
	revoked   map[string]bool
	connected []string
}

func (a *fakeAuth) MachineKey(id string) (ed25519.PublicKey, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.revoked[id] {
		return nil, protocol.Errorf(http.StatusForbidden, protocol.CodeMachineRevoked, "revoked")
	}
	k, ok := a.keys[id]
	if !ok {
		return nil, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "unknown")
	}
	return k, nil
}

func (a *fakeAuth) Connected(id string, _ []string) {
	a.mu.Lock()
	a.connected = append(a.connected, id)
	a.mu.Unlock()
}

const origin = "https://connect.example.com"

// handshake dials the hub and answers its challenge with mutate applied to the hello.
func handshake(t *testing.T, url string, id *crypto.Identity, machine string, mutate func(*protocol.Hello, string)) protocol.Welcome {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	_, data, err := conn.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var ch protocol.Challenge
	_ = json.Unmarshal(data, &ch)
	hello := protocol.Hello{Type: "hello", Version: protocol.TunnelVersion, MachineID: machine, Nonce: ch.Nonce, Targets: []string{"haipro"}}
	hello.Signature = crypto.B64.EncodeToString(ed25519.Sign(id.Private, protocol.HelloSigningInput(machine, ch.Nonce, origin, hello.Targets)))
	if mutate != nil {
		mutate(&hello, ch.Nonce)
	}
	out, _ := json.Marshal(hello)
	if err := conn.Write(ctx, websocket.MessageText, out); err != nil {
		t.Fatal(err)
	}
	_, data, err = conn.Read(ctx)
	if err != nil {
		t.Fatalf("no welcome/reject: %v", err)
	}
	var w protocol.Welcome
	_ = json.Unmarshal(data, &w)
	return w
}

func TestHandshake(t *testing.T) {
	good, _ := crypto.GenerateIdentity()
	other, _ := crypto.GenerateIdentity()
	auth := &fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": good.Public, "m_2": other.Public}, revoked: map[string]bool{"m_2": true}}
	hub := NewHub(auth, origin, origin)
	hub.Logf = t.Logf
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	url := strings.Replace(ts.URL, "http", "ws", 1)

	cases := []struct {
		name    string
		id      *crypto.Identity
		machine string
		mutate  func(*protocol.Hello, string)
		code    string
	}{
		{"wrong key", other, "m_1", nil, protocol.CodeUnauthorized},
		{"unknown machine", good, "m_9", nil, protocol.CodeUnauthorized},
		{"revoked machine", other, "m_2", nil, protocol.CodeMachineRevoked},
		{"stale nonce", good, "m_1", func(h *protocol.Hello, _ string) { h.Nonce = "old" }, protocol.CodeUnauthorized},
		{"targets changed after signing", good, "m_1", func(h *protocol.Hello, _ string) { h.Targets = []string{"haipro", "files"} }, protocol.CodeUnauthorized},
		{"bad target name", good, "m_1", func(h *protocol.Hello, _ string) { h.Targets = []string{"../x"} }, protocol.CodeBadRequest},
		{"signed for another server", good, "m_1", func(h *protocol.Hello, nonce string) {
			h.Signature = crypto.B64.EncodeToString(ed25519.Sign(good.Private, protocol.HelloSigningInput("m_1", nonce, "https://evil.example.com", h.Targets)))
		}, protocol.CodeUnauthorized},
		{"version", good, "m_1", func(h *protocol.Hello, _ string) { h.Version = 99 }, protocol.CodeUnauthorized},
	}
	for _, c := range cases {
		w := handshake(t, url, c.id, c.machine, c.mutate)
		if w.Type != "reject" || w.Code != c.code {
			t.Errorf("%s: %+v", c.name, w)
		}
	}
	if hub.Status("m_1").Online {
		t.Fatal("no refused handshake may register a tunnel")
	}
	w := handshake(t, url, good, "m_1", nil)
	if w.Type != "welcome" || w.MachineID != "m_1" || w.TunnelOrigin != origin {
		t.Fatalf("welcome: %+v", w)
	}
}

func TestForwardWithoutTunnel(t *testing.T) {
	hub := NewHub(&fakeAuth{}, origin, origin)
	_, _, err := hub.Forward(context.Background(), "m_1", protocol.StreamRequest{Target: "haipro"}, nil)
	if protocol.CodeOf(err) != protocol.CodeMachineOffline {
		t.Fatalf("got %v", err)
	}
}
