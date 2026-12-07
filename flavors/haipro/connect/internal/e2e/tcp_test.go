package e2e

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/client"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/daemon"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/gate"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

const mockBanner = "SSH-2.0-HaiProMock\r\n"

// mockSSH speaks first like sshd (a banner line), then echoes until its input
// ends, then half-closes. It counts live connections so tests can see leaks.
type mockSSH struct {
	addr string
	mu   sync.Mutex
	live int
}

func newMockSSH(t *testing.T) *mockSSH {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	m := &mockSSH{addr: ln.Addr().String()}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			m.mu.Lock()
			m.live++
			m.mu.Unlock()
			go func(c *net.TCPConn) {
				defer func() {
					c.Close()
					m.mu.Lock()
					m.live--
					m.mu.Unlock()
				}()
				_, _ = io.WriteString(c, mockBanner)
				_, _ = io.Copy(c, c)
				_ = c.CloseWrite()
				_, _ = io.Copy(io.Discard, c)
			}(c.(*net.TCPConn))
		}
	}()
	return m
}

func (m *mockSSH) liveConns() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.live
}

// startDaemonRoutes runs the daemon with explicit routes.
func (f *fixture) startDaemonRoutes(routes map[string]gate.Route) *gate.Gate {
	f.t.Helper()
	key, _ := crypto.ParseEd25519(f.cfg.ServerKey.PublicKey)
	g, err := gate.NewRoutes(f.cfg.MachineID, key, routes)
	if err != nil {
		f.t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	f.cancel, f.done = cancel, make(chan error, 1)
	f.dmn = &daemon.Daemon{Config: f.cfg, Identity: f.identity, Gate: g, Dir: f.daemonDir, BackoffMin: 20 * time.Millisecond, BackoffMax: 200 * time.Millisecond, Logf: f.t.Logf}
	go func() { f.done <- f.dmn.Run(ctx) }()
	f.t.Cleanup(f.stopDaemon)
	f.waitOnline(true)
	return g
}

// startSSHDaemon serves "haipro" (HTTP, the fake bridge) and "ssh" (TCP, the mock sshd).
func (f *fixture) startSSHDaemon(m *mockSSH) *gate.Gate {
	return f.startDaemonRoutes(map[string]gate.Route{
		"haipro": {Kind: gate.KindHTTP, Addr: f.targetAddr()},
		"ssh":    {Kind: gate.KindTCP, Addr: m.addr},
	})
}

func (f *fixture) newClient(token string) *client.Client {
	f.t.Helper()
	key, err := crypto.GenerateClientKey()
	if err != nil {
		f.t.Fatal(err)
	}
	httpClient, err := daemon.HTTPClient(f.caFile, 0)
	if err != nil {
		f.t.Fatal(err)
	}
	return &client.Client{Server: f.origin, AccountToken: token, Key: key, HTTP: httpClient, DeviceLabel: "e2e"}
}

func readBanner(t *testing.T, r io.Reader) {
	t.Helper()
	buf := make([]byte, len(mockBanner))
	if _, err := io.ReadFull(r, buf); err != nil || string(buf) != mockBanner {
		t.Fatalf("banner %q %v", buf, err)
	}
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("%s never happened", what)
}

func TestTCPTunnelBinaryStreamAndHalfClose(t *testing.T) {
	f := newFixture(t)
	m := newMockSSH(t)
	g := f.startSSHDaemon(m)
	c := f.newClient(f.token)
	ctx := context.Background()
	id, err := c.ResolveMachine(ctx, "TEST-MAC") // names match case-insensitively
	if err != nil || id != f.cfg.MachineID {
		t.Fatalf("resolve: %q %v", id, err)
	}
	ws, err := c.DialTCP(ctx, id, "ssh")
	if err != nil {
		t.Fatal(err)
	}
	readBanner(t, ws)
	// 16 MiB of every byte value, then a half-close; the echo comes back in full
	// and only then ends, which proves EOF crossed all three hops both ways.
	payload := make([]byte, 16<<20)
	_, _ = rand.Read(payload)
	writeErr := make(chan error, 1)
	go func() {
		for off := 0; off < len(payload); off += 32 << 10 {
			if _, err := ws.Write(payload[off:min(off+32<<10, len(payload))]); err != nil {
				writeErr <- err
				return
			}
		}
		writeErr <- ws.CloseWrite()
	}()
	start := time.Now()
	h := sha256.New()
	n, err := io.Copy(h, ws)
	if err != nil || n != int64(len(payload)) {
		t.Fatalf("echo: %d bytes, %v", n, err)
	}
	want := sha256.Sum256(payload)
	if !bytes.Equal(h.Sum(nil), want[:]) {
		t.Fatal("echo differs from payload")
	}
	if err := <-writeErr; err != nil {
		t.Fatal(err)
	}
	t.Logf("16 MiB round trip in %s", time.Since(start).Round(time.Millisecond))
	_ = ws.Close()
	waitFor(t, "server bridge cleanup", func() bool { return f.srv.OpenTCPBridges() == 0 && g.OpenTCPStreams() == 0 && m.liveConns() == 0 })

	// Relayed HTTP keeps working next to raw TCP on the same tunnel.
	p := f.newPhone()
	p.register()
	p.session("haipro")
	if a := p.relayed("POST", "/v1/tasks/dispatch?x=1", map[string]string{"Content-Type": "application/json"}, []byte(`{"task":"echo"}`)); a.status != 200 ||
		!strings.Contains(string(a.body), `"uri":"/v1/tasks/dispatch?x=1"`) {
		t.Fatalf("http relay regression: %d %s", a.status, a.body)
	}
}

func TestTCPTunnelConcurrentConnections(t *testing.T) {
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	c := f.newClient(f.token)
	var wg sync.WaitGroup
	errs := make(chan error, 12)
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			ws, err := c.DialTCP(context.Background(), f.cfg.MachineID, "ssh")
			if err != nil {
				errs <- err
				return
			}
			defer ws.Close()
			buf := make([]byte, len(mockBanner))
			if _, err := io.ReadFull(ws, buf); err != nil {
				errs <- err
				return
			}
			msg := []byte(fmt.Sprintf("connection %d says hi", i))
			_, _ = ws.Write(msg)
			_ = ws.CloseWrite()
			got, err := io.ReadAll(ws)
			if err != nil || !bytes.Equal(got, msg) {
				errs <- fmt.Errorf("conn %d: %q %v", i, got, err)
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}
	waitFor(t, "all connections closed", func() bool { return f.srv.OpenTCPBridges() == 0 && m.liveConns() == 0 })
}

func TestTCPTunnelRefusals(t *testing.T) {
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	ctx := context.Background()

	// A wrong account token cannot even register a client key.
	if _, err := f.newClient("not-the-token").DialTCP(ctx, f.cfg.MachineID, "ssh"); client.CodeOf(err) != protocol.CodeUnauthorized {
		t.Errorf("wrong account token: %v", err)
	}
	// Unregistered port names are not served at all.
	c := f.newClient(f.token)
	if _, err := c.DialTCP(ctx, f.cfg.MachineID, "adb"); client.CodeOf(err) != protocol.CodeTargetNotFound {
		t.Errorf("unregistered target: %v", err)
	}
	// An http:// target cannot be used as a raw TCP pipe.
	if _, err := c.DialTCP(ctx, f.cfg.MachineID, "haipro"); client.CodeOf(err) != protocol.CodeForbiddenTarget {
		t.Errorf("http target over tcp: %v", err)
	}
	if _, err := c.ResolveMachine(ctx, "nope"); err == nil {
		t.Error("unknown machine name resolved")
	}

	// Raw requests against the endpoint.
	httpClient, _ := daemon.HTTPClient(f.caFile, 0)
	dial := func(path string, header http.Header) (int, string) {
		t.Helper()
		_, resp, err := websocket.Dial(ctx, f.origin+path, &websocket.DialOptions{HTTPClient: httpClient, HTTPHeader: header})
		if err == nil {
			t.Fatalf("%s: upgrade accepted", path)
		}
		if resp == nil {
			t.Fatalf("%s: %v", path, err)
		}
		body, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, answer{body: body}.code()
	}
	if status, code := dial(protocol.TCPPath(f.cfg.MachineID, "ssh"), nil); status != 401 || code != protocol.CodeUnauthorized {
		t.Errorf("no credentials: %d %s", status, code)
	}

	// A valid "ssh" session moved to another target, machine or path is refused.
	p := f.newPhone()
	p.register()
	p.session("ssh")
	signed := func(path string) http.Header {
		return http.Header{"Authorization": {"DPoP " + p.token}, "Dpop": {p.proof("GET", f.origin+path, p.token)}}
	}
	for _, c := range []struct {
		path   string
		status int
		code   string
	}{
		{protocol.TCPPath(f.cfg.MachineID, "haipro"), 403, protocol.CodeForbiddenTarget},
		{protocol.TCPPath("m_other", "ssh"), 403, protocol.CodeForbiddenTarget},
		{protocol.PathTCPPrefix + f.cfg.MachineID, 404, protocol.CodeNotFound},
		{protocol.TCPPath(f.cfg.MachineID, "ssh") + "/x", 404, protocol.CodeNotFound},
	} {
		if status, code := dial(c.path, signed(c.path)); status != c.status || code != c.code {
			t.Errorf("%s: %d %s", c.path, status, code)
		}
	}
	// The right path with a replayed proof is refused.
	path := protocol.TCPPath(f.cfg.MachineID, "ssh")
	h := signed(path)
	conn, _, err := websocket.Dial(ctx, f.origin+path, &websocket.DialOptions{HTTPClient: httpClient, HTTPHeader: h})
	if err != nil {
		t.Fatalf("valid upgrade: %v", err)
	}
	conn.CloseNow()
	if status, code := dial(path, h); status != 401 || code != protocol.CodeReplay {
		t.Errorf("replayed proof: %d %s", status, code)
	}
	// A plain GET (no upgrade) with valid credentials never reaches the machine.
	a := p.do("GET", f.origin+path, map[string]string{"Authorization": "DPoP " + p.token, "DPoP": p.proof("GET", f.origin+path, p.token)}, nil)
	if a.status != 400 || a.code() != protocol.CodeBadRequest {
		t.Errorf("plain GET: %d %s", a.status, a.body)
	}

	// Offline machine.
	f.stopDaemon()
	f.waitOnline(false)
	if _, err := c.DialTCP(ctx, f.cfg.MachineID, "ssh"); client.CodeOf(err) != protocol.CodeMachineOffline {
		t.Errorf("offline: %v", err)
	}
}

func TestTCPTunnelCutOnClientKeyRevocation(t *testing.T) {
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	c := f.newClient(f.token)
	ctx := context.Background()
	ws, err := c.DialTCP(ctx, f.cfg.MachineID, "ssh")
	if err != nil {
		t.Fatal(err)
	}
	readBanner(t, ws)
	keyID, _ := c.EnsureKey(ctx)
	p := f.newPhone()
	if a := p.do("DELETE", f.origin+protocol.PathClientKeys+"/"+keyID, map[string]string{"Authorization": "Bearer " + f.token}, nil); a.status != 200 {
		t.Fatalf("revoke: %d %s", a.status, a.body)
	}
	done := make(chan error, 1)
	go func() { _, err := io.Copy(io.Discard, ws); done <- err }()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("revoked connection ended as if cleanly")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("live connection survived client-key revocation")
	}
	waitFor(t, "machine side closed", func() bool { return m.liveConns() == 0 && f.srv.OpenTCPBridges() == 0 })
	if _, err := c.DialTCP(ctx, f.cfg.MachineID, "ssh"); err == nil {
		t.Fatal("revoked key opened a new connection")
	}
}

func TestTCPTunnelDropIsAnErrorNotEOF(t *testing.T) {
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	c := f.newClient(f.token)
	ws, err := c.DialTCP(context.Background(), f.cfg.MachineID, "ssh")
	if err != nil {
		t.Fatal(err)
	}
	readBanner(t, ws)
	f.srv.Hub().Disconnect(f.cfg.MachineID)
	done := make(chan error, 1)
	go func() { _, err := io.Copy(io.Discard, ws); done <- err }()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("a dropped tunnel looked like a clean close")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("connection survived the tunnel")
	}
	waitFor(t, "machine side closed", func() bool { return m.liveConns() == 0 && f.srv.OpenTCPBridges() == 0 })
}

func TestTCPTunnelPerMachineLimit(t *testing.T) {
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	f.srv.Hub().MaxTCPPerMachine = 2
	c := f.newClient(f.token)
	ctx := context.Background()
	for i := 0; i < 2; i++ {
		ws, err := c.DialTCP(ctx, f.cfg.MachineID, "ssh")
		if err != nil {
			t.Fatal(err)
		}
		defer ws.Close()
	}
	if _, err := c.DialTCP(ctx, f.cfg.MachineID, "ssh"); client.CodeOf(err) != protocol.CodeRateLimited {
		t.Fatalf("third connection: %v", err)
	}
}

// ---------------------------------------------------------------- the real CLI

func buildCLI(t *testing.T) string {
	t.Helper()
	if testing.Short() {
		t.Skip("builds the haipro-connect binary")
	}
	bin := filepath.Join(t.TempDir(), "haipro-connect")
	cmd := exec.Command(filepath.Join(runtime.GOROOT(), "bin", "go"), "build", "-o", bin, "../../cmd/haipro-connect")
	cmd.Env = append(os.Environ(), "CGO_ENABLED=0")
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("build: %v\n%s", err, out)
	}
	return bin
}

// proxyEnv points the CLI at the fixture through environment variables only.
func (f *fixture) proxyEnv(t *testing.T) []string {
	dir := t.TempDir()
	tokenFile := filepath.Join(dir, "owner.token")
	if err := os.WriteFile(tokenFile, []byte(f.token+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	return append(os.Environ(), "HAIPRO_CONNECT_DIR="+filepath.Join(dir, "state"), "HAIPRO_CONNECT_SERVER="+f.origin,
		"HAIPRO_CONNECT_CA_FILE="+f.caFile, "HAIPRO_CONNECT_ACCOUNT_TOKEN_FILE="+tokenFile)
}

func TestProxyCommandStdio(t *testing.T) {
	bin := buildCLI(t)
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	payload := make([]byte, 4<<20)
	_, _ = rand.Read(payload)
	env := f.proxyEnv(t)

	// Exactly what ssh -o ProxyCommand does: bytes on stdin, bytes on stdout, then stdin closes.
	cmd := exec.Command(bin, "proxy", "-machine", "test-mac", "-target", "ssh")
	cmd.Env = env
	cmd.Stdin = bytes.NewReader(payload)
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	done := make(chan error, 1)
	go func() { done <- cmd.Run() }()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("proxy: %v\n%s", err, stderr.String())
		}
	case <-time.After(30 * time.Second):
		_ = cmd.Process.Kill()
		t.Fatalf("proxy did not exit after stdin closed\n%s", stderr.String())
	}
	want := append([]byte(mockBanner), payload...)
	if !bytes.Equal(stdout.Bytes(), want) {
		t.Fatalf("stdout: %d bytes, want %d", stdout.Len(), len(want))
	}
	// The client key file was created owner-only and no secret reached stderr.
	var keyFile string
	for _, kv := range env {
		if v, ok := strings.CutPrefix(kv, "HAIPRO_CONNECT_DIR="); ok {
			keyFile = filepath.Join(v, "client-key.json")
		}
	}
	if err := crypto.CheckPrivate(keyFile); err != nil {
		t.Fatalf("client key file: %v", err)
	}
	key, err := crypto.LoadClientKey(keyFile)
	if err != nil {
		t.Fatal(err)
	}
	dBytes := make([]byte, 32)
	key.D.FillBytes(dBytes)
	if s := stderr.String(); strings.Contains(s, f.token) || strings.Contains(s, crypto.B64.EncodeToString(dBytes)) {
		t.Fatalf("secret on stderr: %s", s)
	}

	// Errors are reported with their code and a non-zero exit.
	bad := exec.Command(bin, "proxy", "-machine", "test-mac", "-target", "adb")
	bad.Env = env
	out, err := bad.CombinedOutput()
	var exitErr *exec.ExitError
	if !errors.As(err, &exitErr) || !strings.Contains(string(out), protocol.CodeTargetNotFound) {
		t.Fatalf("unregistered target: %v %s", err, out)
	}
}

func TestProxyListenMode(t *testing.T) {
	bin := buildCLI(t)
	f := newFixture(t)
	m := newMockSSH(t)
	f.startSSHDaemon(m)
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	addr := ln.Addr().String()
	ln.Close()
	cmd := exec.Command(bin, "proxy", "-machine", f.cfg.MachineID, "-target", "ssh", "-listen", addr)
	cmd.Env = f.proxyEnv(t)
	stderr, _ := cmd.StderrPipe()
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = cmd.Process.Kill(); _ = cmd.Wait() }()
	ready := make(chan string, 1)
	go func() {
		sc := bufio.NewScanner(stderr)
		for sc.Scan() {
			if strings.Contains(sc.Text(), "forwarding") {
				ready <- sc.Text()
			}
		}
	}()
	select {
	case <-ready:
	case <-time.After(30 * time.Second):
		t.Fatal("listener never came up")
	}
	// Two local tools reuse the same mapping, one after the other and at once.
	var wg sync.WaitGroup
	for i := 0; i < 3; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			conn, err := net.Dial("tcp", addr)
			if err != nil {
				t.Error(err)
				return
			}
			defer conn.Close()
			readBanner(t, conn)
			msg := bytes.Repeat([]byte{byte(i)}, 300<<10)
			go func() { _, _ = conn.Write(msg); _ = conn.(*net.TCPConn).CloseWrite() }()
			got, err := io.ReadAll(conn)
			if err != nil || !bytes.Equal(got, msg) {
				t.Errorf("conn %d: %d bytes %v", i, len(got), err)
			}
		}(i)
	}
	wg.Wait()
	// A non-loopback listen address is refused.
	out, err := exec.Command(bin, "proxy", "-machine", "x", "-server", f.origin, "-listen", "0.0.0.0:0").CombinedOutput()
	if err == nil || !strings.Contains(string(out), "loopback") {
		t.Fatalf("non-loopback -listen accepted: %v %s", err, out)
	}
}
