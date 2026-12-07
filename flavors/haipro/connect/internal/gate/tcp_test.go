package gate

import (
	"bytes"
	"context"
	"crypto/rand"
	"io"
	"net"
	"net/http"
	"testing"
	"time"

	"github.com/hashicorp/yamux"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/tcpbridge"
)

func TestTCPTargetURLAllowlist(t *testing.T) {
	good := map[string]Route{
		"tcp://127.0.0.1:2222":   {KindTCP, "127.0.0.1:2222"},
		"tcp://[::1]:2222":       {KindTCP, "[::1]:2222"},
		"tcp://127.0.0.1:65535":  {KindTCP, "127.0.0.1:65535"},
		"http://127.0.0.1:8787":  {KindHTTP, "127.0.0.1:8787"},
		"http://[::1]:9000/":     {KindHTTP, "[::1]:9000"},
		"tcp://127.0.0.1:1":      {KindTCP, "127.0.0.1:1"},
		"http://127.0.0.1:65535": {KindHTTP, "127.0.0.1:65535"},
	}
	for in, want := range good {
		if got, err := ParseTargetURL(in); err != nil || got != want {
			t.Errorf("%q -> %+v %v", in, got, err)
		}
	}
	bad := []string{
		"tcp://localhost:2222",             // hostnames could resolve anywhere
		"tcp://" + otherLoopback + ":2222", // only the literal 127.0.0.1 / ::1
		"tcp://0.0.0.0:2222",               // unspecified
		"tcp://[::]:2222",                  // unspecified
		"tcp://192.0.2.1:22",               // remote
		"tcp://[2001:db8::1]:22",           // remote
		"tcp://[::ffff:127.0.0.1]:22",      // v4-mapped spelling is not the literal
		"tcp://127.0.0.1:0",                // port 0
		"http://127.0.0.1:0",               // port 0
		"tcp://127.0.0.1:65536",            // out of range
		"tcp://127.0.0.1:022",              // non-canonical port
		"tcp://127.0.0.1",                  // explicit port required
		"tcp://127.0.0.1:2222/",            // no path at all for tcp
		"tcp://127.0.0.1:2222/x",
		"tcp://u:p@127.0.0.1:2222", // no credentials
		"tcp://127.0.0.1:2222?x=1",
		"tcp://127.0.0.1:2222?",
		"tcp://127.0.0.1:2222#frag",
		"tcp:127.0.0.1:2222", // opaque
		"udp://127.0.0.1:53",
		"ssh://127.0.0.1:22",
		"tcp://:2222",
		"",
	}
	for _, in := range bad {
		if r, err := ParseTargetURL(in); err == nil {
			t.Errorf("%q accepted as %+v", in, r)
		}
	}
	if _, err := NewRoutes("m", nil, map[string]Route{"x": {KindTCP, "192.0.2.1:22"}}); err == nil {
		t.Error("NewRoutes must refuse non-loopback routes")
	}
	if _, err := NewRoutes("m", nil, map[string]Route{"x": {"udp", "127.0.0.1:53"}}); err == nil {
		t.Error("NewRoutes must refuse unknown kinds")
	}
}

// echoServer echoes each connection and half-closes after its input ends.
func echoServer(t *testing.T) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c *net.TCPConn) {
				defer c.Close()
				_, _ = io.Copy(c, c)
				_ = c.CloseWrite()
				_, _ = io.Copy(io.Discard, c)
			}(c.(*net.TCPConn))
		}
	}()
	return ln.Addr().String()
}

type tcpHarness struct {
	*harness
	client *yamux.Session
	served chan error
}

func newTCPHarness(t *testing.T, routes map[string]Route) *tcpHarness {
	h := newHarness(t)
	g, err := NewRoutes("m_1", h.server.Public, routes)
	if err != nil {
		t.Fatal(err)
	}
	h.gate = g
	a, b := net.Pipe()
	cfg := yamux.DefaultConfig()
	cfg.LogOutput = io.Discard
	client, _ := yamux.Client(a, cfg)
	server, _ := yamux.Server(b, cfg)
	th := &tcpHarness{harness: h, client: client, served: make(chan error, 16)}
	t.Cleanup(func() { client.Close(); server.Close() })
	go func() {
		for {
			s, err := server.AcceptStream()
			if err != nil {
				return
			}
			go func() {
				var req protocol.StreamRequest
				if err := protocol.ReadFrame(s, &req); err != nil {
					th.served <- err
					return
				}
				_, err := g.ServeTCP(context.Background(), &req, tcpbridge.Stream{S: s})
				th.served <- err
			}()
		}
	}()
	return th
}

func (h *tcpHarness) tcpRequest(method, machine, target, token string) *protocol.StreamRequest {
	uri := protocol.TCPPath(machine, target)
	proof, _ := crypto.SignProof(h.phone, method, h.origin+uri, token, time.Now())
	return &protocol.StreamRequest{Kind: protocol.StreamKindTCP, Method: method, Target: target, RequestURI: uri,
		Header: http.Header{"Authorization": {"DPoP " + token}, "Dpop": {proof}}}
}

// open sends req on a new stream and returns the gate's answer (and the stream when it was accepted).
func (h *tcpHarness) open(req *protocol.StreamRequest) (protocol.StreamResponse, string, *yamux.Stream) {
	h.t.Helper()
	s, err := h.client.OpenStream()
	if err != nil {
		h.t.Fatal(err)
	}
	_ = s.SetReadDeadline(time.Now().Add(5 * time.Second))
	if err := protocol.WriteFrame(s, req); err != nil {
		h.t.Fatal(err)
	}
	var resp protocol.StreamResponse
	if err := protocol.ReadFrame(s, &resp); err != nil {
		h.t.Fatal(err)
	}
	if resp.Status != http.StatusOK {
		body, _ := io.ReadAll(s)
		s.Close()
		return resp, string(body), nil
	}
	_ = s.SetReadDeadline(time.Time{})
	h.t.Cleanup(func() { s.Close() })
	return resp, "", s
}

func TestGateTCPStreamEchoAndHalfClose(t *testing.T) {
	h := newTCPHarness(t, map[string]Route{"ssh": {KindTCP, echoServer(t)}})
	_, body, s := h.open(h.tcpRequest("GET", "m_1", "ssh", h.token("m_1", "ssh", time.Minute)))
	if s == nil {
		t.Fatalf("refused: %s", body)
	}
	payload := make([]byte, 1<<20)
	_, _ = rand.Read(payload)
	go func() {
		_, _ = s.Write(payload)
		_ = s.Close() // half-close: the echo server sees EOF and finishes its answer
	}()
	got, err := io.ReadAll(s)
	if err != nil || !bytes.Equal(got, payload) {
		t.Fatalf("echo mismatch: %d bytes, %v", len(got), err)
	}
	select {
	case err := <-h.served:
		if err != nil {
			t.Fatalf("clean half-close reported %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("gate did not finish after both half-closes")
	}
	if h.gate.OpenTCPStreams() != 0 {
		t.Fatal("stream slot leaked")
	}
}

func TestGateTCPRefusals(t *testing.T) {
	dead, _ := net.Listen("tcp", "127.0.0.1:0")
	deadAddr := dead.Addr().String()
	dead.Close()
	h := newTCPHarness(t, map[string]Route{"ssh": {KindTCP, echoServer(t)}, "web": {KindHTTP, "127.0.0.1:1"}, "dead": {KindTCP, deadAddr}})
	tok := h.token("m_1", "ssh", time.Minute)
	moved := h.tcpRequest("GET", "m_1", "ssh", tok)
	moved.RequestURI = protocol.TCPPath("m_1", "web")
	wrongPath := h.tcpRequest("GET", "m_1", "ssh", tok)
	wrongPath.RequestURI = "/_taku/tcp/m_1/ssh/extra"
	withBody := h.tcpRequest("GET", "m_1", "ssh", tok)
	withBody.BodyLength = 5
	noToken := h.tcpRequest("GET", "m_1", "ssh", tok)
	noToken.Header.Del("Authorization")
	cases := []struct {
		name string
		req  *protocol.StreamRequest
		want string
	}{
		{"http target over tcp", h.tcpRequest("GET", "m_1", "web", h.token("m_1", "web", time.Minute)), protocol.CodeForbiddenTarget},
		{"unknown target", h.tcpRequest("GET", "m_1", "files", h.token("m_1", "files", time.Minute)), protocol.CodeForbiddenTarget},
		{"session for another target", h.tcpRequest("GET", "m_1", "dead", tok), protocol.CodeForbiddenTarget},
		{"session for another machine", h.tcpRequest("GET", "m_2", "ssh", h.token("m_2", "ssh", time.Minute)), protocol.CodeUnauthorized},
		{"path for another machine", h.tcpRequest("GET", "m_2", "ssh", tok), protocol.CodeBadRequest},
		{"moved path", moved, protocol.CodeBadRequest},
		{"wrong path", wrongPath, protocol.CodeBadRequest},
		{"wrong method", h.tcpRequest("POST", "m_1", "ssh", tok), protocol.CodeBadRequest},
		{"body bytes", withBody, protocol.CodeBadRequest},
		{"no token", noToken, protocol.CodeUnauthorized},
		{"expired", h.tcpRequest("GET", "m_1", "ssh", h.token("m_1", "ssh", -time.Second)), protocol.CodeUnauthorized},
		{"target down", h.tcpRequest("GET", "m_1", "dead", h.token("m_1", "dead", time.Minute)), protocol.CodeTargetUnreachable},
	}
	for _, c := range cases {
		resp, body, s := h.open(c.req)
		if s != nil || code(body) != c.want || resp.Status < 400 {
			t.Errorf("%s: %d %s", c.name, resp.Status, body)
		}
	}
	// The same proof twice is a replay.
	req := h.tcpRequest("GET", "m_1", "ssh", tok)
	if _, body, s := h.open(req); s == nil {
		t.Fatalf("first use refused: %s", body)
	}
	if _, body, _ := h.open(req); code(body) != protocol.CodeReplay {
		t.Errorf("replay: %s", body)
	}
	// A TCP target never answers relayed HTTP.
	head, out := h.serve(h.request("GET", "/x", "ssh", tok, nil, nil), nil)
	if head.Status != http.StatusForbidden || code(out) != protocol.CodeForbiddenTarget {
		t.Errorf("http request to tcp target: %d %s", head.Status, out)
	}
}

func TestGateTCPConcurrencyLimit(t *testing.T) {
	h := newTCPHarness(t, map[string]Route{"ssh": {KindTCP, echoServer(t)}})
	h.gate.MaxTCPStreams = 2
	for i := 0; i < 2; i++ {
		if _, body, s := h.open(h.tcpRequest("GET", "m_1", "ssh", h.token("m_1", "ssh", time.Minute))); s == nil {
			t.Fatalf("stream %d refused: %s", i, body)
		}
	}
	resp, body, s := h.open(h.tcpRequest("GET", "m_1", "ssh", h.token("m_1", "ssh", time.Minute)))
	if s != nil || resp.Status != http.StatusTooManyRequests || code(body) != protocol.CodeRateLimited {
		t.Fatalf("third stream: %d %s", resp.Status, body)
	}
	if h.gate.OpenTCPStreams() != 2 {
		t.Fatalf("open = %d", h.gate.OpenTCPStreams())
	}
}

func TestGateTCPIdleTimeout(t *testing.T) {
	h := newTCPHarness(t, map[string]Route{"ssh": {KindTCP, echoServer(t)}})
	h.gate.TCPIdleTimeout = 150 * time.Millisecond
	_, body, s := h.open(h.tcpRequest("GET", "m_1", "ssh", h.token("m_1", "ssh", time.Minute)))
	if s == nil {
		t.Fatalf("refused: %s", body)
	}
	select {
	case err := <-h.served:
		if err != tcpbridge.ErrIdle {
			t.Fatalf("want idle timeout, got %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("idle stream never closed")
	}
	if h.gate.OpenTCPStreams() != 0 {
		t.Fatal("stream slot leaked")
	}
}
