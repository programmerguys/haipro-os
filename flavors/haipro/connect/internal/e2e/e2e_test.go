// Package e2e runs the real server, relay, daemon and gate against a local
// loopback target over TLS, driven by a Go client that speaks exactly what
// the phone's ConnectRelayTransport speaks.
package e2e

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/daemon"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/gate"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/server"
)

// ---------------------------------------------------------------- fixture

type fixture struct {
	t        *testing.T
	srv      *server.Server
	ts       *httptest.Server
	origin   string
	caFile   string
	token    string
	target   *httptest.Server
	lastReq  atomic.Pointer[http.Request]
	lastBody atomic.Pointer[[]byte]
	sseGo    chan struct{}

	daemonDir string
	identity  *crypto.Identity
	cfg       *daemon.Config
	cancel    context.CancelFunc
	done      chan error
	dmn       *daemon.Daemon
}

func newFixture(t *testing.T) *fixture {
	t.Helper()
	f := &fixture{t: t, sseGo: make(chan struct{})}
	// Loopback target standing in for the HaiPro node bridge.
	f.target = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		f.lastReq.Store(r.Clone(context.Background()))
		f.lastBody.Store(&body)
		switch r.URL.Path {
		case "/sse":
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprint(w, "data: first\n\n")
			w.(http.Flusher).Flush()
			select {
			case <-f.sseGo:
			case <-r.Context().Done():
				return
			}
			fmt.Fprint(w, "data: second\n\n")
		case "/redirect":
			http.Redirect(w, r, "http://example.com/", http.StatusFound)
		default:
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("X-Target", "loopback")
			_ = json.NewEncoder(w).Encode(map[string]any{"method": r.Method, "uri": r.RequestURI, "body": string(body),
				"contentLength": r.ContentLength, "node": r.Header.Get("X-HaiPro-Node")})
		}
	}))
	t.Cleanup(f.target.Close)

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	f.origin = "https://" + ln.Addr().String()
	state := t.TempDir()
	if err := os.Chmod(state, 0o700); err != nil {
		t.Fatal(err)
	}
	f.srv, err = server.New(server.Config{StateDir: state, PublicURL: f.origin, ControlRate: -1, RelayRate: -1, Logf: t.Logf})
	if err != nil {
		t.Fatal(err)
	}
	f.ts = httptest.NewUnstartedServer(f.srv.Handler())
	f.ts.Listener.Close()
	f.ts.Listener = ln
	f.ts.StartTLS()
	t.Cleanup(func() { f.srv.Close(); f.ts.Close() })
	f.caFile = filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(f.caFile, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: f.ts.Certificate().Raw}), 0o600); err != nil {
		t.Fatal(err)
	}
	_, f.token, err = f.srv.Store().CreateAccount("owner")
	if err != nil {
		t.Fatal(err)
	}
	f.daemonDir = t.TempDir()
	f.identity, err = crypto.GenerateIdentity()
	if err != nil {
		t.Fatal(err)
	}
	f.cfg, err = daemon.Register(f.origin, f.token, "test-mac", f.caFile, f.identity)
	if err != nil {
		t.Fatal(err)
	}
	return f
}

func (f *fixture) targetAddr() string { return strings.TrimPrefix(f.target.URL, "http://") }

// startDaemon runs the daemon with the given target names all pointing at the fake target.
func (f *fixture) startDaemon(names ...string) {
	f.t.Helper()
	routes := map[string]string{}
	for _, n := range names {
		routes[n] = f.targetAddr()
	}
	key, _ := crypto.ParseEd25519(f.cfg.ServerKey.PublicKey)
	g, err := gate.New(f.cfg.MachineID, key, routes)
	if err != nil {
		f.t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	f.cancel, f.done = cancel, make(chan error, 1)
	f.dmn = &daemon.Daemon{Config: f.cfg, Identity: f.identity, Gate: g, Dir: f.daemonDir, BackoffMin: 20 * time.Millisecond, BackoffMax: 200 * time.Millisecond, Logf: f.t.Logf}
	go func() { f.done <- f.dmn.Run(ctx) }()
	f.t.Cleanup(f.stopDaemon)
	f.waitOnline(true)
}

func (f *fixture) stopDaemon() {
	if f.cancel != nil {
		f.cancel()
		<-f.done
		f.cancel = nil
	}
}

func (f *fixture) waitOnline(want bool) {
	f.t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if f.srv.Hub().Status(f.cfg.MachineID).Online == want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	f.t.Fatalf("machine online=%v never reached", want)
}

// ---------------------------------------------------------------- phone client (mirrors ConnectRelayTransport)

type phone struct {
	t      *testing.T
	f      *fixture
	key    *ecdsa.PrivateKey
	http   *http.Client
	keyID  string
	tunnel string
	token  string
}

func (f *fixture) newPhone() *phone {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		f.t.Fatal(err)
	}
	client := f.ts.Client()
	// Like the phone's HttpURLConnection client: never follow redirects.
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return &phone{t: f.t, f: f, key: key, http: client}
}

type answer struct {
	status int
	header http.Header
	body   []byte
}

func (a answer) code() string {
	var e protocol.ErrorBody
	_ = json.Unmarshal(a.body, &e)
	return e.Error.Code
}

func (p *phone) do(method, url string, header map[string]string, body []byte) answer {
	p.t.Helper()
	req, err := http.NewRequest(method, url, bytes.NewReader(body))
	if err != nil {
		p.t.Fatal(err)
	}
	for k, v := range header {
		req.Header.Set(k, v)
	}
	resp, err := p.http.Do(req)
	if err != nil {
		p.t.Fatal(err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(resp.Body)
	return answer{resp.StatusCode, resp.Header, data}
}

func (p *phone) control(path string, body any) answer {
	data, _ := json.Marshal(body)
	return p.do("POST", p.f.origin+path, map[string]string{"Content-Type": "application/json", "Authorization": "Bearer " + p.f.token}, data)
}

func (p *phone) register() {
	p.t.Helper()
	jwk := crypto.PublicJWK(&p.key.PublicKey)
	a := p.control(protocol.PathClientKeys, map[string]any{"platform": "taku-os", "deviceLabel": "Pixel 9", "publicKeyJwk": jwk})
	if a.status != 200 {
		p.t.Fatalf("register: %d %s", a.status, a.body)
	}
	var r protocol.RegisterClientKeyResponse
	_ = json.Unmarshal(a.body, &r)
	if r.ClientKey.DPoPJKT != jwk.Thumbprint() || !protocol.ValidClientKeyID(r.ClientKey.ID) {
		p.t.Fatalf("register answer: %+v", r)
	}
	p.keyID = r.ClientKey.ID
}

func (p *phone) proof(method, url, token string) string {
	proof, err := crypto.SignProof(p.key, method, url, token, time.Now())
	if err != nil {
		p.t.Fatal(err)
	}
	return proof
}

func (p *phone) bootstrap(target string) answer {
	return p.control(protocol.PathMachines+"/"+p.f.cfg.MachineID+protocol.SuffixBootstrap, map[string]string{"clientKeyId": p.keyID, "target": target})
}

func (p *phone) session(target string) {
	p.t.Helper()
	a := p.bootstrap(target)
	if a.status != 200 {
		p.t.Fatalf("bootstrap: %d %s", a.status, a.body)
	}
	var b protocol.BootstrapResponse
	_ = json.Unmarshal(a.body, &b)
	if b.TunnelOrigin != p.f.origin || b.Target != target {
		p.t.Fatalf("bootstrap answer: %+v", b)
	}
	url := b.TunnelOrigin + protocol.PathSessionExchange
	data, _ := json.Marshal(protocol.ExchangeRequest{BootstrapCode: b.BootstrapCode})
	x := p.do("POST", url, map[string]string{"Content-Type": "application/json", "DPoP": p.proof("POST", url, "")}, data)
	if x.status != 200 {
		p.t.Fatalf("exchange: %d %s", x.status, x.body)
	}
	var s protocol.SessionResponse
	_ = json.Unmarshal(x.body, &s)
	if s.ExpiresIn != 900 || s.TokenType != "DPoP" || !protocol.ValidToken(s.MachineSessionToken) {
		p.t.Fatalf("session answer: %+v", s)
	}
	p.tunnel, p.token = b.TunnelOrigin, s.MachineSessionToken
}

func (p *phone) relayed(method, pathAndQuery string, header map[string]string, body []byte) answer {
	url := p.tunnel + pathAndQuery
	h := map[string]string{"Authorization": "DPoP " + p.token, "DPoP": p.proof(method, url, p.token)}
	for k, v := range header {
		h[k] = v
	}
	return p.do(method, url, h, body)
}

// ---------------------------------------------------------------- tests

func TestRelayedRequestsReachLoopbackTarget(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")

	body := []byte(`{"task":"echo","input":{"text":"hi"}}`)
	a := p.relayed("POST", "/v1/tasks/dispatch", map[string]string{"Content-Type": "application/json", "X-HaiPro-Node": "mac",
		"X-HaiPro-Signature": "v1=abc", "Cookie": "session=1"}, body)
	if a.status != 200 || a.header.Get("X-Target") != "loopback" {
		t.Fatalf("relayed POST: %d %s", a.status, a.body)
	}
	var got map[string]any
	_ = json.Unmarshal(a.body, &got)
	if got["body"] != string(body) || got["contentLength"].(float64) != float64(len(body)) || got["node"] != "mac" || got["uri"] != "/v1/tasks/dispatch" {
		t.Fatalf("target saw %+v", got)
	}
	seen := f.lastReq.Load()
	for _, h := range []string{"Authorization", "Dpop", "Cookie"} {
		if seen.Header.Get(h) != "" {
			t.Fatalf("gate forwarded %s", h)
		}
	}
	if seen.Header.Get("X-Haipro-Signature") != "v1=abc" {
		t.Fatal("HMAC header must pass through untouched")
	}
	// Query strings are forwarded verbatim but are not part of htu.
	a = p.relayed("GET", "/v1/events?after=2&limit=10", nil, nil)
	if a.status != 200 || !strings.Contains(string(a.body), `"uri":"/v1/events?after=2\u0026limit=10"`) {
		t.Fatalf("relayed GET: %d %s", a.status, a.body)
	}
	// Redirects come back to the phone; the gate never follows them off loopback.
	if a = p.relayed("GET", "/redirect", nil, nil); a.status != http.StatusFound {
		t.Fatalf("redirect: %d", a.status)
	}
	if st := f.dmn.Snapshot(); st.State != "connected" || st.Requests < 3 {
		t.Fatalf("daemon status %+v", st)
	}
}

func TestServerSentEventsStream(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	url := p.tunnel + "/sse"
	req, _ := http.NewRequest("GET", url, nil)
	req.Header.Set("Authorization", "DPoP "+p.token)
	req.Header.Set("DPoP", p.proof("GET", url, p.token))
	resp, err := p.http.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	reader := bufio.NewReader(resp.Body)
	line, err := reader.ReadString('\n')
	if err != nil || line != "data: first\n" {
		t.Fatalf("first event before the stream ends: %q %v", line, err)
	}
	close(f.sseGo)
	rest, _ := io.ReadAll(reader)
	if !strings.Contains(string(rest), "data: second") {
		t.Fatalf("second event: %q", rest)
	}
}

func TestProofBindingAndReplay(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	url := p.tunnel + "/health"
	proof := p.proof("GET", url, p.token)
	h := map[string]string{"Authorization": "DPoP " + p.token, "DPoP": proof}
	if a := p.do("GET", url, h, nil); a.status != 200 {
		t.Fatalf("first use: %d %s", a.status, a.body)
	}
	if a := p.do("GET", url, h, nil); a.status != 401 || a.code() != protocol.CodeReplay {
		t.Fatalf("replay: %d %s", a.status, a.body)
	}
	// A proof for another path, method or without ath is refused.
	other := p.proof("GET", p.tunnel+"/other", p.token)
	if a := p.do("GET", url, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": other}, nil); a.status != 401 || a.code() != protocol.CodeUnauthorized {
		t.Fatalf("htu: %d %s", a.status, a.body)
	}
	post := p.proof("POST", url, p.token)
	if a := p.do("GET", url, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": post}, nil); a.status != 401 {
		t.Fatalf("htm: %d", a.status)
	}
	noAth := p.proof("GET", url, "")
	if a := p.do("GET", url, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": noAth}, nil); a.status != 401 {
		t.Fatalf("ath: %d", a.status)
	}
	// Another phone key cannot use a stolen session token.
	thief := f.newPhone()
	if a := p.do("GET", url, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": thief.proof("GET", url, p.token)}, nil); a.status != 401 {
		t.Fatalf("stolen token: %d", a.status)
	}
	// Stale iat.
	stale, _ := crypto.SignProof(p.key, "GET", url, p.token, time.Now().Add(-5*time.Minute))
	if a := p.do("GET", url, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": stale}, nil); a.status != 401 || a.code() != protocol.CodeClockSkew {
		t.Fatalf("skew: %d %s", a.status, a.body)
	}
	// No token at all.
	if a := p.do("GET", url, map[string]string{"DPoP": p.proof("GET", url, "")}, nil); a.status != 401 {
		t.Fatalf("no token: %d", a.status)
	}
	// Reserved paths are never forwarded.
	if a := p.relayed("GET", "/_taku/anything", nil, nil); a.status != 404 {
		t.Fatalf("reserved: %d", a.status)
	}
}

func TestBootstrapCodeIsSingleUseAndKeyBound(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	a := p.bootstrap("haipro")
	var b protocol.BootstrapResponse
	_ = json.Unmarshal(a.body, &b)
	url := b.TunnelOrigin + protocol.PathSessionExchange
	data, _ := json.Marshal(protocol.ExchangeRequest{BootstrapCode: b.BootstrapCode})
	thief := f.newPhone()
	if x := p.do("POST", url, map[string]string{"DPoP": thief.proof("POST", url, "")}, data); x.status != 401 || x.code() != protocol.CodeUnauthorized {
		t.Fatalf("other key: %d %s", x.status, x.body)
	}
	// The failed attempt consumed the code.
	if x := p.do("POST", url, map[string]string{"DPoP": p.proof("POST", url, "")}, data); x.status != 401 || x.code() != protocol.CodeBootstrapInvalid {
		t.Fatalf("reuse: %d %s", x.status, x.body)
	}
	// An exchange proof with ath is refused.
	a = p.bootstrap("haipro")
	_ = json.Unmarshal(a.body, &b)
	data, _ = json.Marshal(protocol.ExchangeRequest{BootstrapCode: b.BootstrapCode})
	if x := p.do("POST", url, map[string]string{"DPoP": p.proof("POST", url, "tok")}, data); x.status != 401 {
		t.Fatalf("ath on exchange: %d", x.status)
	}
	// Unknown target, unknown client key, missing account token.
	if a := p.bootstrap("other"); a.status != 404 || a.code() != protocol.CodeTargetNotFound {
		t.Fatalf("target: %d %s", a.status, a.body)
	}
	p.keyID = "ck_missing"
	if a := p.bootstrap("haipro"); a.status != 404 {
		t.Fatalf("client key: %d", a.status)
	}
	if a := p.do("POST", f.origin+protocol.PathClientKeys, nil, []byte("{}")); a.status != 401 || a.code() != protocol.CodeUnauthorized {
		t.Fatalf("no account token: %d %s", a.status, a.body)
	}
}

func TestRefreshRotatesAndRevokeStops(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	old := p.token
	url := p.tunnel + protocol.PathSessionRefresh
	a := p.do("POST", url, map[string]string{"Authorization": "DPoP " + old, "DPoP": p.proof("POST", url, old)}, nil)
	if a.status != 200 {
		t.Fatalf("refresh: %d %s", a.status, a.body)
	}
	var s protocol.SessionResponse
	_ = json.Unmarshal(a.body, &s)
	if s.MachineSessionToken == old {
		t.Fatal("refresh must issue a new token")
	}
	if a := p.relayed("GET", "/health", nil, nil); a.status != 401 {
		t.Fatalf("old token after refresh: %d", a.status)
	}
	p.token = s.MachineSessionToken
	if a := p.relayed("GET", "/health", nil, nil); a.status != 200 {
		t.Fatalf("new token: %d %s", a.status, a.body)
	}
	revoke := p.tunnel + protocol.PathSessionRevoke
	if a := p.do("POST", revoke, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": p.proof("POST", revoke, p.token)}, nil); a.status != 200 {
		t.Fatalf("revoke: %d", a.status)
	}
	if a := p.relayed("GET", "/health", nil, nil); a.status != 401 {
		t.Fatalf("revoked session: %d", a.status)
	}
}

func TestClientKeyRevocation(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	a := p.do("DELETE", f.origin+protocol.PathClientKeys+"/"+p.keyID, map[string]string{"Authorization": "Bearer " + f.token}, nil)
	if a.status != 200 {
		t.Fatalf("revoke: %d %s", a.status, a.body)
	}
	if a := p.relayed("GET", "/health", nil, nil); a.status != 401 || a.code() != protocol.CodeUnauthorized {
		t.Fatalf("revoked device: %d %s", a.status, a.body)
	}
	if a := p.bootstrap("haipro"); a.status != 403 || a.code() != protocol.CodeClientKeyRevoked {
		t.Fatalf("bootstrap after revoke: %d %s", a.status, a.body)
	}
	// Re-registering the revoked key does not resurrect it.
	jwk := crypto.PublicJWK(&p.key.PublicKey)
	if a := p.control(protocol.PathClientKeys, map[string]any{"platform": "taku-os", "deviceLabel": "x", "publicKeyJwk": jwk}); a.status != 403 {
		t.Fatalf("re-register revoked: %d", a.status)
	}
}

func TestMachineRevocationStopsTunnelForGood(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	a := p.control(protocol.PathMachines+"/"+f.cfg.MachineID+"/revoke", map[string]string{})
	if a.status != 200 {
		t.Fatalf("revoke machine: %d %s", a.status, a.body)
	}
	if a := p.relayed("GET", "/health", nil, nil); a.status != 403 || a.code() != protocol.CodeMachineRevoked {
		t.Fatalf("revoked machine: %d %s", a.status, a.body)
	}
	select {
	case err := <-f.done:
		if err == nil || !strings.Contains(err.Error(), protocol.CodeMachineRevoked) {
			t.Fatalf("daemon should stop with MACHINE_REVOKED, got %v", err)
		}
		f.cancel = nil
	case <-time.After(5 * time.Second):
		t.Fatal("daemon kept retrying a revoked machine")
	}
	if a := p.bootstrap("haipro"); a.status != 403 || a.code() != protocol.CodeMachineRevoked {
		t.Fatalf("bootstrap revoked machine: %d %s", a.status, a.body)
	}
}

func TestOfflineAndAutomaticReconnect(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	// Drop the tunnel from the server side: the daemon must come back on its own.
	f.srv.Hub().Disconnect(f.cfg.MachineID)
	f.waitOnline(true)
	if a := p.relayed("GET", "/health", nil, nil); a.status != 200 {
		t.Fatalf("after reconnect: %d %s", a.status, a.body)
	}
	f.stopDaemon()
	f.waitOnline(false)
	if a := p.relayed("GET", "/health", nil, nil); a.status != 503 || a.code() != protocol.CodeMachineOffline {
		t.Fatalf("offline: %d %s", a.status, a.body)
	}
	data, err := os.ReadFile(filepath.Join(f.daemonDir, daemon.StatusFile))
	if err != nil || !strings.Contains(string(data), `"state": "stopped"`) {
		t.Fatalf("status file: %s %v", data, err)
	}
	if info, _ := os.Stat(filepath.Join(f.daemonDir, daemon.StatusFile)); info.Mode().Perm() != 0o600 {
		t.Fatalf("status mode %v", info.Mode())
	}
	f.startDaemon("haipro")
	if a := p.relayed("GET", "/health", nil, nil); a.status != 200 {
		t.Fatalf("after restart: %d", a.status)
	}
}

func TestConcurrentRelayedRequests(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	var wg sync.WaitGroup
	errs := make(chan string, 32)
	for i := 0; i < 32; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			body := bytes.Repeat([]byte{'a' + byte(i%26)}, 1000*i)
			a := p.relayed("POST", fmt.Sprintf("/n/%d", i), nil, body)
			var got map[string]any
			_ = json.Unmarshal(a.body, &got)
			if a.status != 200 || got["body"] != string(body) {
				errs <- fmt.Sprintf("request %d: %d", i, a.status)
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		t.Error(e)
	}
}

func TestTargetsAndUnreachableTarget(t *testing.T) {
	f := newFixture(t)
	// "dead" points at a loopback port nobody listens on.
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	dead := ln.Addr().String()
	ln.Close()
	key, _ := crypto.ParseEd25519(f.cfg.ServerKey.PublicKey)
	g, err := gate.New(f.cfg.MachineID, key, map[string]string{"haipro": f.targetAddr(), "dead": dead})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	f.cancel, f.done = cancel, make(chan error, 1)
	f.dmn = &daemon.Daemon{Config: f.cfg, Identity: f.identity, Gate: g, BackoffMin: 20 * time.Millisecond, Logf: t.Logf}
	go func() { f.done <- f.dmn.Run(ctx) }()
	t.Cleanup(f.stopDaemon)
	f.waitOnline(true)
	p := f.newPhone()
	p.register()
	p.session("dead")
	if a := p.relayed("GET", "/health", nil, nil); a.status != 502 || a.code() != protocol.CodeTargetUnreachable {
		t.Fatalf("dead target: %d %s", a.status, a.body)
	}
	if got := f.srv.Hub().Status(f.cfg.MachineID).Targets; len(got) != 2 {
		t.Fatalf("advertised targets %v", got)
	}
}

func TestMachineListingShowsOnline(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	a := p.do("GET", f.origin+protocol.PathMachines, map[string]string{"Authorization": "Bearer " + f.token}, nil)
	var list struct{ Machines []protocol.Machine }
	_ = json.Unmarshal(a.body, &list)
	if a.status != 200 || len(list.Machines) != 1 || !list.Machines[0].Online || list.Machines[0].Targets[0] != "haipro" {
		t.Fatalf("machines: %d %s", a.status, a.body)
	}
	// Another account sees nothing and cannot bootstrap into this machine.
	_, other, _ := f.srv.Store().CreateAccount("other")
	a = p.do("GET", f.origin+protocol.PathMachines+"/"+f.cfg.MachineID, map[string]string{"Authorization": "Bearer " + other}, nil)
	if a.status != 404 {
		t.Fatalf("cross-account machine read: %d", a.status)
	}
}
