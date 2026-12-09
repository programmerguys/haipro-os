package supervisor_test

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/internal/echo"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/mux"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/supervisor"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/worker"
)

// In worker mode the test binary is a slot worker process (started by the
// supervisor through the slot's signed payload script).
func TestMain(m *testing.M) {
	if os.Getenv("HOTCUT_TEST_WORKER") == "1" {
		faults := ""
		for _, a := range os.Args[1:] {
			if v, ok := strings.CutPrefix(a, "fault="); ok {
				faults = v
			}
		}
		opts := worker.FromEnv(worker.Options{})
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		w, err := echo.Start(ctx, opts.ControlPath, opts.Slot, echo.ParseFaults(faults), opts.Notify)
		cancel()
		if err != nil {
			fmt.Fprintln(os.Stderr, "worker:", err)
			os.Exit(2)
		}
		_ = w.Serve()
		os.Exit(0)
	}
	os.Exit(m.Run())
}

type env struct {
	t     *testing.T
	dir   string
	priv  ed25519.PrivateKey
	m     *mux.Mux
	ctl   string
	srv   *httptest.Server
	sup   *supervisor.Supervisor
	trust string
}

func newEnv(t *testing.T) *env {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "hs")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	trust := filepath.Join(dir, "trust.json")
	if err := os.WriteFile(trust, supervisor.TrustFor(pub), 0o444); err != nil {
		t.Fatal(err)
	}
	m := mux.New(mux.Config{Logf: t.Logf})
	ctl := filepath.Join(dir, "m.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: ctl, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go func() { _ = m.ServeControl(ctx, l) }()
	srv := httptest.NewServer(m.Handler())
	e := &env{t: t, dir: dir, priv: priv, m: m, ctl: ctl, srv: srv, trust: trust}
	e.sup = e.newSupervisor()
	t.Cleanup(func() {
		srv.CloseClientConnections()
		srv.Close()
		e.sup.Shutdown()
		cancel()
	})
	return e
}

func (e *env) newSupervisor() *supervisor.Supervisor {
	self, _ := os.Executable()
	sup, err := supervisor.New(supervisor.Config{SlotsDir: filepath.Join(e.dir, "slots"), StateDir: filepath.Join(e.dir, "state"),
		TrustFile: e.trust, ControlPath: e.ctl, Mux: e.m, Logf: e.t.Logf,
		Env: []string{"HOTCUT_TEST_WORKER=1", "HOTCUT_TEST_BIN=" + self}})
	if err != nil {
		e.t.Fatal(err)
	}
	return sup
}

// install writes a signed slot whose payload starts this test binary as a worker.
func (e *env) install(slot, build string, index uint64, faults string) string {
	e.t.Helper()
	dir := filepath.Join(e.dir, "slots", slot)
	_ = os.RemoveAll(dir)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		e.t.Fatal(err)
	}
	script := "#!/bin/sh\nexec \"$HOTCUT_TEST_BIN\" \"$@\"\n"
	if err := os.WriteFile(filepath.Join(dir, "worker.sh"), []byte(script), 0o700); err != nil {
		e.t.Fatal(err)
	}
	args := []string{}
	if faults != "" {
		args = append(args, "fault="+faults)
	}
	if _, err := supervisor.Sign(dir, e.priv, build, index, "worker.sh", args); err != nil {
		e.t.Fatal(err)
	}
	return dir
}

// stream keeps one WebSocket busy and checks every reply (in order, at least once).
type stream struct {
	conn    *websocket.Conn
	mu      sync.Mutex
	sent    int
	got     map[int]bool
	bySlot  map[string]int
	err     error
	stop    chan struct{}
	stopped chan struct{}
}

func (e *env) stream() *stream {
	c, _, err := websocket.Dial(context.Background(), "ws"+strings.TrimPrefix(e.srv.URL, "http")+"/ws", nil)
	if err != nil {
		e.t.Fatal(err)
	}
	s := &stream{conn: c, got: map[int]bool{}, bySlot: map[string]int{}, stop: make(chan struct{}), stopped: make(chan struct{})}
	go func() {
		for {
			_, data, err := c.Read(context.Background())
			if err != nil {
				s.mu.Lock()
				if s.err == nil {
					s.err = err
				}
				s.mu.Unlock()
				return
			}
			var rep echo.Reply
			_ = json.Unmarshal(data, &rep)
			var n int
			if _, err := fmt.Sscan(rep.Data, &n); err == nil {
				s.mu.Lock()
				s.got[n] = true
				s.bySlot[rep.Slot]++
				s.mu.Unlock()
			}
		}
	}()
	go func() {
		defer close(s.stopped)
		for i := 1; ; i++ {
			select {
			case <-s.stop:
				return
			default:
			}
			if err := c.Write(context.Background(), websocket.MessageText, []byte(fmt.Sprint(i))); err != nil {
				s.mu.Lock()
				s.err = err
				s.mu.Unlock()
				return
			}
			s.mu.Lock()
			s.sent = i
			s.mu.Unlock()
			time.Sleep(500 * time.Microsecond)
		}
	}()
	return s
}

// finish stops sending and waits until every message has an answer.
func (s *stream) finish(t *testing.T) map[string]int {
	t.Helper()
	close(s.stop)
	<-s.stopped
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		s.mu.Lock()
		done := len(s.got) >= s.sent
		err := s.err
		s.mu.Unlock()
		if err != nil {
			t.Fatalf("client connection dropped: %v", err)
		}
		if done {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := 1; i <= s.sent; i++ {
		if !s.got[i] {
			t.Fatalf("message %d of %d was never answered", i, s.sent)
		}
	}
	_ = s.conn.Close(websocket.StatusNormalClosure, "")
	return s.bySlot
}

func TestBootDeployCommitsWithZeroLoss(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	rep, err := e.sup.Boot()
	if err != nil || !rep.OK || rep.Slot != "a" {
		t.Fatalf("boot %v %+v", err, rep)
	}
	s := e.stream()
	time.Sleep(30 * time.Millisecond)
	e.install("b", "build-2", 2, "")
	oldPID := e.sup.PIDs()["a"]
	rep, err = e.sup.Deploy("b")
	if err != nil || !rep.OK || rep.RolledBack {
		t.Fatalf("deploy %v %+v", err, rep)
	}
	time.Sleep(30 * time.Millisecond)
	bySlot := s.finish(t)
	if bySlot["a"] == 0 || bySlot["b"] == 0 {
		t.Fatalf("both builds should have answered: %v", bySlot)
	}
	st := e.sup.Snapshot()
	if st.Active != "b" || st.LastGood != "b" || st.Floor != 2 || st.Builds["b"] != "build-2" {
		t.Fatalf("state %+v", st)
	}
	if pids := e.sup.PIDs(); pids["a"] != 0 || pids["b"] == 0 {
		t.Fatalf("old worker must be stopped after commit: %v", pids)
	}
	if err := syscallAlive(oldPID); err == nil {
		t.Fatalf("old worker %d still running", oldPID)
	}
	if _, err := e.sup.Deploy("b"); err == nil {
		t.Fatal("deploying onto the active slot must be refused")
	}
	// The committed state survives a supervisor restart (power cut between decisions).
	again := e.newSupervisor()
	if st := again.Snapshot(); st.Active != "b" || st.Floor != 2 {
		t.Fatalf("persisted state %+v", st)
	}
	t.Logf("ready %d µs, cutover window %d µs, healthy after %d µs, answers %v", rep.ReadyMicros, rep.Cutover.WindowMicros, rep.HealthyMicros, bySlot)
}

func TestVerificationRefusalsNeverTouchTraffic(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-5", 5, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		name, code string
		prepare    func(dir string)
	}{
		{"bad signature", "SUPERVISOR_SIGNATURE_INVALID", func(dir string) {
			_, other, _ := ed25519.GenerateKey(rand.Reader)
			if _, err := supervisor.Sign(dir, other, "build-6", 6, "worker.sh", nil); err != nil {
				t.Fatal(err)
			}
		}},
		{"tampered payload", "SUPERVISOR_PAYLOAD_SHA256", func(dir string) {
			_ = os.WriteFile(filepath.Join(dir, "worker.sh"), []byte("#!/bin/sh\nexit 0\n"), 0o700)
		}},
		{"edited manifest", "SUPERVISOR_SIGNATURE_INVALID", func(dir string) {
			raw, _ := os.ReadFile(filepath.Join(dir, "manifest.json"))
			_ = os.WriteFile(filepath.Join(dir, "manifest.json"), []byte(strings.Replace(string(raw), "build-6", "build-7", 1)), 0o600)
		}},
		{"below the rollback floor", "SUPERVISOR_ROLLBACK_INDEX", func(dir string) {
			if _, err := supervisor.Sign(dir, e.priv, "build-old", 4, "worker.sh", nil); err != nil {
				t.Fatal(err)
			}
		}},
	}
	for _, c := range cases {
		dir := e.install("b", "build-6", 6, "")
		c.prepare(dir)
		rep, err := e.sup.Deploy("b")
		if err == nil || rep.Code != c.code {
			t.Fatalf("%s: want %s, got %v %+v", c.name, c.code, err, rep)
		}
		if s := e.m.Snapshot(); s.Active != "a" || s.Cutovers != 1 {
			t.Fatalf("%s: traffic must stay on a: %+v", c.name, s)
		}
		if len(e.sup.Snapshot().Quarantine) != 0 {
			t.Fatalf("%s: a refused package is not a bad build", c.name)
		}
	}
}

func TestStartFailureStaysOnOldSlotAndQuarantines(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	s := e.stream()
	e.install("b", "build-bad", 2, "exit-before-ready")
	started := time.Now()
	rep, err := e.sup.Deploy("b")
	if err == nil || rep.Code != "SUPERVISOR_WORKER_EXITED" {
		t.Fatalf("want SUPERVISOR_WORKER_EXITED, got %v %+v", err, rep)
	}
	if time.Since(started) > 3*time.Second {
		t.Fatalf("start failure took %s", time.Since(started))
	}
	bySlot := s.finish(t)
	if bySlot["b"] != 0 || e.m.Snapshot().Active != "a" {
		t.Fatalf("b must never have served: %v", bySlot)
	}
	if q := e.sup.Snapshot().Quarantine; len(q) != 1 || q[0] != "build-bad" {
		t.Fatalf("quarantine %v", q)
	}
	e.install("b", "build-bad", 2, "")
	if rep, err := e.sup.Deploy("b"); err == nil || rep.Code != "SUPERVISOR_BUILD_QUARANTINED" {
		t.Fatalf("a quarantined build must be refused: %v %+v", err, rep)
	}
}

func TestUnhealthyAfterCutoverRollsBackWithin3s(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	s := e.stream()
	time.Sleep(20 * time.Millisecond)
	e.install("b", "build-sick", 2, "no-probe")
	started := time.Now()
	rep, err := e.sup.Deploy("b")
	elapsed := time.Since(started)
	if err == nil || !rep.RolledBack || rep.Code != "MUX_HEALTH_TIMEOUT" {
		t.Fatalf("want a health rollback, got %v %+v", err, rep)
	}
	if elapsed < 3*time.Second || elapsed > 4500*time.Millisecond {
		t.Fatalf("watchdog fired after %s, want 3 s", elapsed)
	}
	time.Sleep(20 * time.Millisecond)
	bySlot := s.finish(t)
	st := e.sup.Snapshot()
	if st.Active != "a" || st.Floor != 1 || e.m.Snapshot().Active != "a" {
		t.Fatalf("must be back on a: %+v %+v", st, e.m.Snapshot())
	}
	if pids := e.sup.PIDs(); pids["b"] != 0 || pids["a"] == 0 {
		t.Fatalf("sick worker must be stopped: %v", pids)
	}
	t.Logf("rollback took %d µs after the 3 s watchdog; answers %v", rep.RollbackMicros, bySlot)
}

func TestCrashAfterActivationRollsBackAndReplays(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	s := e.stream()
	time.Sleep(20 * time.Millisecond)
	e.install("b", "build-crash", 2, "exit-after-activate")
	rep, err := e.sup.Deploy("b")
	if err == nil || !rep.RolledBack || rep.Code != "SUPERVISOR_WORKER_DIED_IN_PROBATION" {
		t.Fatalf("a crash inside the 3 s window must roll back: %v %+v", err, rep)
	}
	if st := e.sup.Snapshot(); st.Active != "a" || e.m.Snapshot().Active != "a" {
		t.Fatalf("must be back on a: %+v", st)
	}
	time.Sleep(50 * time.Millisecond)
	s.finish(t) // every message answered, connection never dropped
}

func TestWatchRestartsCrashedActiveWorker(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go e.sup.Watch(ctx)
	s := e.stream()
	time.Sleep(20 * time.Millisecond)
	pid := e.sup.PIDs()["a"]
	p, _ := os.FindProcess(pid)
	_ = p.Kill()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if np := e.sup.PIDs()["a"]; np != 0 && np != pid && e.m.WaitHealthy("a", np, 10*time.Millisecond) == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if np := e.sup.PIDs()["a"]; np == 0 || np == pid {
		t.Fatalf("worker not restarted: %v", e.sup.PIDs())
	}
	time.Sleep(20 * time.Millisecond)
	s.finish(t)
}

func TestTrustFileValidation(t *testing.T) {
	dir := t.TempDir()
	bad := filepath.Join(dir, "trust.json")
	_ = os.WriteFile(bad, []byte(`{"schema":"haipro.slot-trust/1","keys":[{"keyId":"ed25519:00","publicKey":"AAAA"}]}`), 0o444)
	if _, err := supervisor.LoadTrust(bad); err == nil {
		t.Fatal("malformed key accepted")
	}
	if _, err := supervisor.LoadTrust(filepath.Join(dir, "missing.json")); err == nil {
		t.Fatal("missing trust accepted")
	}
	_, err := supervisor.New(supervisor.Config{TrustFile: filepath.Join(dir, "missing.json"), Mux: mux.New(mux.Config{})})
	if err == nil {
		t.Fatal("supervisor without trust must not start")
	}
}

func syscallAlive(pid int) error { return syscall.Kill(pid, 0) }

// QA P1: a new worker that is unhealthy AND will not quiesce. The first
// rollback cutover times out (the mux keeps it active rather than allow two
// writers); the supervisor must kill it and then really activate the old
// worker, or traffic is black-holed forever.
func TestHungNewWorkerRollbackRestoresTraffic(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	s := e.stream()
	time.Sleep(20 * time.Millisecond)
	e.install("b", "build-hung", 2, "no-probe,slow-quiesce")
	started := time.Now()
	rep, err := e.sup.Deploy("b")
	if err == nil || !rep.RolledBack || rep.RollbackError != "" {
		t.Fatalf("want a completed rollback, got %v %+v", err, rep)
	}
	if ms := e.m.Snapshot(); ms.Active != "a" || ms.Paused {
		t.Fatalf("the old worker must be active again: %+v", ms)
	}
	if pids := e.sup.PIDs(); pids["b"] != 0 || pids["a"] == 0 {
		t.Fatalf("hung worker must be stopped: %v", pids)
	}
	if q := e.sup.Snapshot().Quarantine; len(q) != 1 || q[0] != "build-hung" {
		t.Fatalf("quarantine %v", q)
	}
	time.Sleep(20 * time.Millisecond)
	bySlot := s.finish(t) // every message answered (frames held by the hung worker are replayed), no disconnect
	t.Logf("rolled back after %s (rollback %d µs); answers %v", time.Since(started).Round(time.Millisecond), rep.RollbackMicros, bySlot)
}
