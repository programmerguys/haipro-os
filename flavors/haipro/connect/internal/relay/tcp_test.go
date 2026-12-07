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

// fakeDaemon completes a real handshake advertising targets and answers every
// stream with answer (which sees the decoded request).
func fakeDaemon(t *testing.T, url string, id *crypto.Identity, targets []string, answer func(*yamux.Stream, protocol.StreamRequest)) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	_, data, _ := conn.Read(ctx)
	var ch protocol.Challenge
	_ = json.Unmarshal(data, &ch)
	hello := protocol.Hello{Type: "hello", Version: protocol.TunnelVersion, MachineID: "m_1", Nonce: ch.Nonce, Targets: targets}
	hello.Signature = crypto.B64.EncodeToString(ed25519.Sign(id.Private, protocol.HelloSigningInput("m_1", ch.Nonce, origin, targets)))
	out, _ := json.Marshal(hello)
	_ = conn.Write(ctx, websocket.MessageText, out)
	if _, data, err = conn.Read(ctx); err != nil || !strings.Contains(string(data), "welcome") {
		t.Fatalf("handshake: %s %v", data, err)
	}
	cfg := yamux.DefaultConfig()
	cfg.LogOutput = io.Discard
	session, err := yamux.Server(websocket.NetConn(context.Background(), conn, websocket.MessageBinary), cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { session.Close() })
	go func() {
		for {
			s, err := session.AcceptStream()
			if err != nil {
				return
			}
			go func() {
				defer s.Close()
				var req protocol.StreamRequest
				if protocol.ReadFrame(s, &req) == nil {
					answer(s, req)
				}
			}()
		}
	}()
}

func TestDialTCPAgainstOlderGate(t *testing.T) {
	id, _ := crypto.GenerateIdentity()
	hub := NewHub(&fakeAuth{keys: map[string]ed25519.PublicKey{"m_1": id.Public}}, origin, origin)
	hub.Logf = t.Logf
	ts := httptest.NewServer(http.HandlerFunc(hub.ServeTunnel))
	defer ts.Close()
	defer hub.Close()
	seen := make(chan protocol.StreamRequest, 1)
	// An older gate ignores "kind" and refuses the reserved /_taku/ path as HTTP.
	fakeDaemon(t, strings.Replace(ts.URL, "http", "ws", 1), id, []string{"ssh"}, func(s *yamux.Stream, req protocol.StreamRequest) {
		seen <- req
		_ = protocol.WriteFrame(s, protocol.StreamResponse{Status: 400, Header: http.Header{"Content-Type": {"application/json"}}})
		_, _ = io.WriteString(s, `{"error":{"code":"BAD_REQUEST","message":"path refused"}}`)
	})
	deadline := time.Now().Add(5 * time.Second)
	for !hub.Status("m_1").Online && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	req := protocol.StreamRequest{Method: "GET", Target: "ssh", RequestURI: protocol.TCPPath("m_1", "ssh"), Header: http.Header{"Authorization": {"DPoP x"}}}
	if _, _, err := hub.DialTCP(context.Background(), "m_1", req); protocol.CodeOf(err) != protocol.CodeBadRequest {
		t.Fatalf("older gate: %v", err)
	}
	got := <-seen
	if got.Kind != protocol.StreamKindTCP || got.BodyLength != 0 || got.Method != "GET" || got.RequestURI != "/_taku/tcp/m_1/ssh" {
		t.Fatalf("request on the wire: %+v", got)
	}
	if _, _, err := hub.DialTCP(context.Background(), "m_1", protocol.StreamRequest{Target: "web"}); protocol.CodeOf(err) != protocol.CodeTargetNotFound {
		t.Fatalf("unadvertised target: %v", err)
	}
	if _, _, err := hub.DialTCP(context.Background(), "m_9", req); protocol.CodeOf(err) != protocol.CodeMachineOffline {
		t.Fatalf("offline: %v", err)
	}
}
