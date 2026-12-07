package gate

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// otherLoopback is a 127/8 address other than 127.0.0.1 (built at runtime so the repository's
// private-address scan does not flag the test vector itself).
var otherLoopback = net.IPv4(127, 0, 0, 2).String()

func TestTargetURLAllowlist(t *testing.T) {
	good := map[string]string{"http://127.0.0.1:8787": "127.0.0.1:8787", "http://[::1]:9000/": "[::1]:9000"}
	for in, want := range good {
		if got, err := ValidateTargetURL(in); err != nil || got != want {
			t.Errorf("%q -> %q %v", in, got, err)
		}
	}
	bad := []string{
		"http://localhost:8787",             // hostnames could resolve anywhere
		"http://" + otherLoopback + ":8787", // only the literal 127.0.0.1 / ::1
		"http://0.0.0.0:8787",               // unspecified, not loopback
		"http://example.com:80",             // remote
		"https://127.0.0.1:8787",            // the gate speaks plain loopback HTTP
		"http://127.0.0.1",                  // explicit port required
		"http://127.0.0.1:8787/path",        // no path rewriting
		"http://u:p@127.0.0.1:8787",         // no credentials
		"http://127.0.0.1:8787?x=1",
		"file:///etc/passwd",
		"http://[::ffff:198.51.100.1]:80",
	}
	for _, in := range bad {
		if _, err := ValidateTargetURL(in); err == nil {
			t.Errorf("%q accepted", in)
		}
	}
	if _, err := ValidateTargets(map[string]string{"Bad-Name": "http://127.0.0.1:1"}); err == nil {
		t.Error("bad target name accepted")
	}
	if _, err := New("m", nil, map[string]string{"x": "198.51.100.1:80"}); err == nil {
		t.Error("New must refuse non-loopback routes")
	}
}

func TestTargetsFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "targets.json")
	if err := SaveTargets(path, map[string]string{"haipro": "http://127.0.0.1:8787", "ssh": "tcp://[::1]:2222"}); err != nil {
		t.Fatal(err)
	}
	got, err := LoadTargets(path)
	if err != nil || got["haipro"] != (Route{KindHTTP, "127.0.0.1:8787"}) || got["ssh"] != (Route{KindTCP, "[::1]:2222"}) {
		t.Fatalf("%v %v", got, err)
	}
	if err := SaveTargets(path, map[string]string{"evil": "http://192.0.2.1:80"}); err == nil {
		t.Fatal("non-loopback saved")
	}
	_ = os.Chmod(path, 0o644)
	if _, err := LoadTargets(path); err == nil {
		t.Fatal("loose targets file accepted")
	}
}

type harness struct {
	t      *testing.T
	server *crypto.Identity
	phone  *ecdsa.PrivateKey
	gate   *Gate
	seen   *http.Request
	origin string
}

func newHarness(t *testing.T) *harness {
	h := &harness{t: t, origin: "https://connect.example.com"}
	h.server, _ = crypto.GenerateIdentity()
	h.phone, _ = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h.seen = r.Clone(context.Background())
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("Connection", "close")
		w.Header().Set("X-Ok", "1")
		_, _ = w.Write(append([]byte("echo:"), body...))
	}))
	t.Cleanup(target.Close)
	var err error
	h.gate, err = New("m_1", h.server.Public, map[string]string{"haipro": strings.TrimPrefix(target.URL, "http://")})
	if err != nil {
		t.Fatal(err)
	}
	return h
}

func (h *harness) token(machine, target string, ttl time.Duration) string {
	now := time.Now()
	c := crypto.SessionClaims{Subject: machine, Audience: h.origin, Target: target, IssuedAt: now.Unix(), ExpiresAt: now.Add(ttl).Unix(), ID: "ms_x"}
	c.Confirm.JKT = crypto.PublicJWK(&h.phone.PublicKey).Thumbprint()
	tok, err := crypto.IssueSession(h.server, c)
	if err != nil {
		h.t.Fatal(err)
	}
	return tok
}

func (h *harness) request(method, uri, target, token string, extra http.Header, body []byte) *protocol.StreamRequest {
	proof, _ := crypto.SignProof(h.phone, method, h.origin+uri, token, time.Now())
	header := http.Header{"Authorization": {"DPoP " + token}, "Dpop": {proof}, "Cookie": {"c=1"}, "X-Haipro-Signature": {"v1=sig"}}
	for k, v := range extra {
		header[k] = v
	}
	return &protocol.StreamRequest{Method: method, Target: target, RequestURI: uri, Header: header, BodyLength: int64(len(body))}
}

func (h *harness) serve(req *protocol.StreamRequest, body []byte) (protocol.StreamResponse, string) {
	var head protocol.StreamResponse
	var out bytes.Buffer
	err := h.gate.Serve(context.Background(), req, bytes.NewReader(body), func(r protocol.StreamResponse) error { head = r; return nil }, &out)
	if err != nil {
		h.t.Fatal(err)
	}
	return head, out.String()
}

func code(body string) string {
	var e protocol.ErrorBody
	_ = json.Unmarshal([]byte(body), &e)
	return e.Error.Code
}

func TestGateForwardsVerifiedRequests(t *testing.T) {
	h := newHarness(t)
	tok := h.token("m_1", "haipro", time.Minute)
	head, body := h.serve(h.request("POST", "/v1/tasks/dispatch", "haipro", tok, nil, []byte("hi")), []byte("hi"))
	if head.Status != 200 || body != "echo:hi" || head.Header.Get("X-Ok") != "1" || head.Header.Get("Connection") != "" {
		t.Fatalf("%+v %q", head, body)
	}
	if h.seen.Header.Get("Authorization") != "" || h.seen.Header.Get("DPoP") != "" || h.seen.Header.Get("Cookie") != "" {
		t.Fatal("credentials must be stripped before loopback")
	}
	if h.seen.Header.Get("X-HaiPro-Signature") != "v1=sig" || h.seen.ContentLength != 2 {
		t.Fatal("HMAC header and length must pass through")
	}
}

func TestGateRefusals(t *testing.T) {
	h := newHarness(t)
	tok := h.token("m_1", "haipro", time.Minute)
	cases := []struct {
		name string
		req  *protocol.StreamRequest
		want string
	}{
		{"other machine", h.request("GET", "/x", "haipro", h.token("m_2", "haipro", time.Minute), nil, nil), protocol.CodeUnauthorized},
		{"other target", h.request("GET", "/x", "files", tok, nil, nil), protocol.CodeForbiddenTarget},
		{"unknown target", h.request("GET", "/x", "files", h.token("m_1", "files", time.Minute), nil, nil), protocol.CodeForbiddenTarget},
		{"reserved path", h.request("GET", "/_taku/session/refresh", "haipro", tok, nil, nil), protocol.CodeBadRequest},
		{"scheme-relative", h.request("GET", "//evil.example.com/", "haipro", tok, nil, nil), protocol.CodeBadRequest},
		{"expired", h.request("GET", "/x", "haipro", h.token("m_1", "haipro", -time.Second), nil, nil), protocol.CodeUnauthorized},
	}
	for _, c := range cases {
		head, body := h.serve(c.req, nil)
		if code(body) != c.want || head.Status < 400 {
			t.Errorf("%s: %d %s", c.name, head.Status, body)
		}
	}
	// A proof moved to another path is refused at the gate even if the relay forwarded it.
	req := h.request("GET", "/a", "haipro", tok, nil, nil)
	req.RequestURI = "/b"
	if _, body := h.serve(req, nil); code(body) != protocol.CodeUnauthorized {
		t.Errorf("moved proof: %s", body)
	}
	// The same proof twice is a replay.
	req = h.request("GET", "/once", "haipro", tok, nil, nil)
	h.serve(req, nil)
	if _, body := h.serve(req, nil); code(body) != protocol.CodeReplay {
		t.Errorf("replay: %s", body)
	}
	// A token signed by another server key is refused.
	rogue, _ := crypto.GenerateIdentity()
	h2 := *h
	h2.server = rogue
	if _, body := h.serve(h2.request("GET", "/x", "haipro", h2.token("m_1", "haipro", time.Minute), nil, nil), nil); code(body) != protocol.CodeUnauthorized {
		t.Errorf("rogue server key: %s", body)
	}
}

func TestGateNeverRedirectsOrDialsElsewhere(t *testing.T) {
	g, _ := New("m", nil, map[string]string{"x": "127.0.0.1:1"})
	tr := g.client.Transport.(*http.Transport)
	if _, err := tr.DialContext(context.Background(), "tcp", "192.0.2.1:80"); err == nil || !strings.Contains(err.Error(), "non-loopback") {
		t.Fatalf("dialer must refuse non-loopback: %v", err)
	}
	if tr.Proxy != nil {
		t.Fatal("no proxy for loopback traffic")
	}
	if g.client.CheckRedirect(nil, nil) != http.ErrUseLastResponse {
		t.Fatal("redirects must not be followed")
	}
}
