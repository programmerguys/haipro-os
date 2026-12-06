package server

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
)

func newServer(t *testing.T, tunnel string) *Server {
	t.Helper()
	s, err := New(Config{StateDir: t.TempDir(), PublicURL: "https://connect.example.com", TunnelOrigin: tunnel, Logf: t.Logf})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

func TestConfigValidation(t *testing.T) {
	dir := t.TempDir()
	for _, c := range []Config{
		{StateDir: dir, PublicURL: "http://connect.example.com"},
		{StateDir: dir, PublicURL: "https://connect.example.com", TunnelOrigin: "https://relay.example.com/path"},
		{StateDir: dir, PublicURL: "https://connect.example.com", SessionTTL: 10 * time.Second},
		{PublicURL: "https://connect.example.com"},
	} {
		if s, err := New(c); err == nil {
			s.Close()
			t.Errorf("accepted %+v", c)
		}
	}
	s := newServer(t, "")
	if s.TunnelOrigin() != "https://connect.example.com" || !s.sameOrigin {
		t.Fatal("tunnel origin defaults to the public URL")
	}
	info, _ := os.Stat(filepath.Join(s.cfg.StateDir, "server-key.json"))
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("server key mode %v", info.Mode())
	}
}

func TestRequestRouting(t *testing.T) {
	same := newServer(t, "")
	split := newServer(t, "https://relay.example.com:8444")
	req := func(host, path, auth string) *http.Request {
		r := httptest.NewRequest("GET", "https://"+host+path, nil)
		if auth != "" {
			r.Header.Set("Authorization", auth)
		}
		return r
	}
	cases := []struct {
		s     *Server
		r     *http.Request
		relay bool
	}{
		{same, req("connect.example.com", "/connect/v1/machines", "Bearer x"), false},
		{same, req("connect.example.com", "/healthz", ""), false},
		{same, req("connect.example.com", "/connect/v1/tunnel", ""), false},
		{same, req("connect.example.com", "/v1/events", "DPoP x"), true},
		{same, req("connect.example.com", "/connect/v1/anything", "DPoP x"), true},
		{same, req("connect.example.com", "/_taku/session/exchange", ""), true},
		{same, req("connect.example.com", "/v1/events", ""), true},
		{split, req("relay.example.com:8444", "/connect/v1/machines", ""), true},
		{split, req("connect.example.com", "/connect/v1/machines", ""), false},
	}
	for i, c := range cases {
		if got := c.s.isRelayRequest(c.r); got != c.relay {
			t.Errorf("case %d (%s %s): relay=%v", i, c.r.Host, c.r.URL.Path, got)
		}
	}
}

func TestControlErrorsAndRateLimit(t *testing.T) {
	s, err := New(Config{StateDir: t.TempDir(), PublicURL: "https://connect.example.com", ControlRate: 1, Logf: t.Logf})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	h := s.Handler()
	codes := map[int]int{}
	for i := 0; i < 10; i++ {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest("GET", "/connect/v1/machines", nil))
		codes[w.Code]++
		if w.Code == 429 && !strings.Contains(w.Body.String(), `"RATE_LIMITED"`) {
			t.Fatalf("429 body %s", w.Body)
		}
		if w.Code == 401 && !strings.Contains(w.Body.String(), `"ERR_UNAUTHORIZED"`) {
			t.Fatalf("401 body %s", w.Body)
		}
	}
	if codes[401] != 3 || codes[429] != 7 {
		t.Fatalf("burst of 3 then limited, got %v", codes)
	}
}

func TestLimiterRefills(t *testing.T) {
	now := time.Unix(0, 0)
	l := newLimiter(1, 2)
	l.now = func() time.Time { return now }
	if !l.allow("a") || !l.allow("a") || l.allow("a") {
		t.Fatal("burst")
	}
	if !l.allow("b") {
		t.Fatal("keys are independent")
	}
	now = now.Add(time.Second)
	if !l.allow("a") || l.allow("a") {
		t.Fatal("refill")
	}
}

func TestSelfSignedCert(t *testing.T) {
	dir := t.TempDir()
	cert, key, err := SelfSignedCert(dir, []string{"connect.example.com"})
	if err != nil {
		t.Fatal(err)
	}
	if err := crypto.CheckPrivate(key); err != nil {
		t.Fatal(err)
	}
	again, _, err := SelfSignedCert(dir, nil)
	if err != nil || again != cert {
		t.Fatal("existing certificate is reused")
	}
}
