package mux_test

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/internal/echo"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/mux"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/worker"
)

// shortDir keeps Unix socket paths under the 104-byte sun_path limit of macOS.
func shortDir(t *testing.T) string {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "hc")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	return dir
}

type rig struct {
	t       *testing.T
	m       *mux.Mux
	ctl     string
	srv     *httptest.Server
	cancel  context.CancelFunc
	workers map[string]*worker.Worker
}

// testLogf forwards to t.Logf until the test's cleanup starts: mux goroutines
// keep logging worker deaths while the rig is torn down, and t.Logf after the
// test completed panics.
func testLogf(t *testing.T) func(string, ...any) {
	var mu sync.Mutex
	done := false
	t.Cleanup(func() { mu.Lock(); done = true; mu.Unlock() })
	return func(format string, args ...any) {
		mu.Lock()
		defer mu.Unlock()
		if !done {
			t.Logf(format, args...)
		}
	}
}

func newRig(t *testing.T, cfg mux.Config) *rig {
	t.Helper()
	cfg.Logf = testLogf(t)
	m := mux.New(cfg)
	ctl := filepath.Join(shortDir(t), "c.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: ctl, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go func() { _ = m.ServeControl(ctx, l) }()
	srv := httptest.NewServer(m.Handler())
	r := &rig{t: t, m: m, ctl: ctl, srv: srv, cancel: cancel, workers: map[string]*worker.Worker{}}
	t.Cleanup(func() {
		srv.CloseClientConnections()
		srv.Close()
		for _, w := range r.workers {
			w.Close()
		}
		cancel()
	})
	return r
}

func (r *rig) start(slot, faults string) *worker.Worker {
	r.t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	w, err := echo.Start(ctx, r.ctl, slot, echo.ParseFaults(faults), nil)
	if err != nil {
		r.t.Fatalf("start %s: %v", slot, err)
	}
	go func() { _ = w.Serve() }()
	r.workers[slot] = w
	r.waitAttached(slot)
	return w
}

func (r *rig) waitAttached(slot string) {
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		for _, w := range r.m.Snapshot().Workers {
			if strings.HasPrefix(w, slot+":") {
				return
			}
		}
		time.Sleep(2 * time.Millisecond)
	}
	r.t.Fatalf("slot %s never attached", slot)
}

func (r *rig) cutover(slot string) mux.CutoverResult {
	r.t.Helper()
	res, err := r.m.Cutover(slot, 0)
	if err != nil {
		r.t.Fatalf("cutover to %s: %v (%+v)", slot, err, res)
	}
	if err := r.m.WaitHealthy(slot, 0, 3*time.Second); err != nil {
		r.t.Fatalf("slot %s not healthy: %v", slot, err)
	}
	return res
}

func (r *rig) dialWS() *websocket.Conn {
	r.t.Helper()
	c, _, err := websocket.Dial(context.Background(), "ws"+strings.TrimPrefix(r.srv.URL, "http")+"/ws", nil)
	if err != nil {
		r.t.Fatal(err)
	}
	r.t.Cleanup(func() { _ = c.CloseNow() })
	return c
}

// The headline property: a WebSocket stays open through many cutovers while
// the client streams, and every message is answered exactly once, in order.
func TestWebSocketSurvivesCutoversWithZeroLoss(t *testing.T) {
	r := newRig(t, mux.Config{})
	r.start("a", "")
	r.start("b", "")
	r.cutover("a")
	c := r.dialWS()
	const total = 3000
	var wg sync.WaitGroup
	wg.Add(1)
	var sendErr error
	go func() {
		defer wg.Done()
		for i := 1; i <= total; i++ {
			if err := c.Write(context.Background(), websocket.MessageText, []byte(fmt.Sprint(i))); err != nil {
				sendErr = err
				return
			}
			if i%50 == 0 {
				time.Sleep(time.Millisecond)
			}
		}
	}()
	cutDone := make(chan []mux.CutoverResult)
	go func() {
		var out []mux.CutoverResult
		for i := 0; i < 20; i++ {
			slot := []string{"b", "a"}[i%2]
			out = append(out, r.cutover(slot))
			time.Sleep(3 * time.Millisecond)
		}
		cutDone <- out
	}()
	seen := map[string]int{}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	for i := 1; i <= total; i++ {
		_, data, err := c.Read(ctx)
		if err != nil {
			t.Fatalf("connection dropped after %d replies: %v", i-1, err)
		}
		var rep echo.Reply
		if err := json.Unmarshal(data, &rep); err != nil {
			t.Fatal(err)
		}
		if rep.Data != fmt.Sprint(i) || rep.Seq != uint64(i) {
			t.Fatalf("reply %d out of order or duplicated: %+v", i, rep)
		}
		seen[rep.Slot]++
	}
	wg.Wait()
	if sendErr != nil {
		t.Fatal(sendErr)
	}
	cuts := <-cutDone
	if seen["a"] == 0 || seen["b"] == 0 {
		t.Fatalf("both slots should have served: %v", seen)
	}
	for _, cut := range cuts {
		if !cut.OK || cut.WindowMicros <= 0 {
			t.Fatalf("bad cutover %+v", cut)
		}
	}
	s := r.m.Snapshot()
	if s.Dropped != 0 || s.Pending != 0 || s.Cutovers != 21 {
		t.Fatalf("status %+v", s)
	}
	t.Logf("served by slot: %v; last window %d µs", seen, cuts[len(cuts)-1].WindowMicros)
}

func TestSSEStreamContinuesAcrossCutover(t *testing.T) {
	r := newRig(t, mux.Config{})
	r.start("a", "")
	r.start("b", "")
	r.cutover("a")
	req, _ := http.NewRequest("GET", r.srv.URL+"/events", nil)
	req.Header.Set("Accept", "text/event-stream")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	lines := bufio.NewScanner(resp.Body)
	next := func() echo.Reply {
		for lines.Scan() {
			if data, ok := strings.CutPrefix(lines.Text(), "data: "); ok {
				var rep echo.Reply
				if err := json.Unmarshal([]byte(data), &rep); err != nil {
					t.Fatal(err)
				}
				return rep
			}
		}
		t.Fatalf("SSE stream ended: %v", lines.Err())
		return echo.Reply{}
	}
	if rep := next(); rep.Slot != "a" || rep.Data != "hello" {
		t.Fatalf("first event %+v", rep)
	}
	res := r.cutover("b")
	if res.Replayed != 1 {
		t.Fatalf("live SSE connection should be re-announced: %+v", res)
	}
	if rep := next(); rep.Slot != "b" || rep.Data != "hello" {
		t.Fatalf("event after cutover %+v", rep)
	}
}

func TestPlainHTTPRequestDuringCutover(t *testing.T) {
	r := newRig(t, mux.Config{})
	r.start("a", "")
	r.start("b", "")
	r.cutover("a")
	var wg sync.WaitGroup
	errs := make(chan error, 200)
	for i := 0; i < 200; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			resp, err := http.Post(r.srv.URL+"/rpc", "text/plain", strings.NewReader(fmt.Sprint(i)))
			if err != nil {
				errs <- err
				return
			}
			defer resp.Body.Close()
			var rep echo.Reply
			if err := json.NewDecoder(resp.Body).Decode(&rep); err != nil || rep.Data != fmt.Sprint(i) {
				errs <- fmt.Errorf("request %d: %v %+v", i, err, rep)
			}
		}(i)
		if i == 100 {
			r.cutover("b")
		}
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}
}

// A worker that dies mid-stream: the client stays connected, frames are held
// and replayed to the standby once it is cut over (at-least-once).
func TestActiveCrashHoldsFramesAndReplays(t *testing.T) {
	r := newRig(t, mux.Config{})
	a := r.start("a", "")
	r.start("b", "")
	r.cutover("a")
	c := r.dialWS()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for i := 1; i <= 10; i++ {
		_ = c.Write(ctx, websocket.MessageText, []byte(fmt.Sprint(i)))
	}
	got := map[string]bool{}
	for len(got) < 10 {
		_, data, err := c.Read(ctx)
		if err != nil {
			t.Fatal(err)
		}
		var rep echo.Reply
		_ = json.Unmarshal(data, &rep)
		got[rep.Data] = true
	}
	a.Close() // crash
	deadline := time.Now().Add(2 * time.Second)
	for r.m.Snapshot().Active != "" && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	for i := 11; i <= 20; i++ {
		if err := c.Write(ctx, websocket.MessageText, []byte(fmt.Sprint(i))); err != nil {
			t.Fatalf("client disconnected while no worker was active: %v", err)
		}
	}
	time.Sleep(20 * time.Millisecond)
	if s := r.m.Snapshot(); s.Pending < 10 || s.Conns != 1 {
		t.Fatalf("frames should be held with the client connected: %+v", s)
	}
	r.cutover("b")
	for len(got) < 20 {
		_, data, err := c.Read(ctx)
		if err != nil {
			t.Fatal(err)
		}
		var rep echo.Reply
		_ = json.Unmarshal(data, &rep)
		if rep.Data != "" && rep.Data[0] != 'h' {
			got[rep.Data] = true
		}
	}
}

func TestQuiesceTimeoutKeepsOldWorkerActive(t *testing.T) {
	r := newRig(t, mux.Config{BarrierTimeout: 200 * time.Millisecond})
	r.start("a", "slow-quiesce")
	r.start("b", "")
	r.cutover("a")
	res, err := r.m.Cutover("b", 0)
	if err == nil || res.Code != "MUX_BARRIER_TIMEOUT" {
		t.Fatalf("want barrier timeout, got %v %+v", err, res)
	}
	if s := r.m.Snapshot(); s.Active != "a" || s.Paused {
		t.Fatalf("old worker must stay active and dispatch resume: %+v", s)
	}
}

func TestRefusedActivationFallsBackToOldWorker(t *testing.T) {
	r := newRig(t, mux.Config{BarrierTimeout: 200 * time.Millisecond})
	r.start("a", "")
	r.start("b", "refuse-activate")
	r.cutover("a")
	if _, err := r.m.Cutover("b", 0); err == nil {
		t.Fatal("activation of b should fail")
	}
	if s := r.m.Snapshot(); s.Active != "a" || s.Paused {
		t.Fatalf("a must be active again: %+v", s)
	}
	c := r.dialWS()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = c.Write(ctx, websocket.MessageText, []byte("x"))
	_, data, err := c.Read(ctx)
	var rep echo.Reply
	_ = json.Unmarshal(data, &rep)
	if err != nil || rep.Slot != "a" || strings.HasPrefix(rep.Data, "ERR") {
		t.Fatalf("a should serve with writes open again: %v %+v", err, rep)
	}
}

func TestUnknownSlotAndQueueLimit(t *testing.T) {
	r := newRig(t, mux.Config{PendingLimit: 4})
	if _, err := r.m.Cutover("z", 0); err == nil {
		t.Fatal("cutover to a missing slot must fail")
	}
	c := r.dialWS() // TOpen is queued (no active worker): 1
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for i := 0; i < 10; i++ {
		if c.Write(ctx, websocket.MessageText, []byte("x")) != nil {
			break
		}
	}
	_, _, err := c.Read(ctx)
	if websocket.CloseStatus(err) != websocket.StatusTryAgainLater {
		t.Fatalf("overflow should close with 1013, got %v", err)
	}
	if r.m.Snapshot().Dropped == 0 {
		t.Fatal("dropped frames must be counted")
	}
}

func TestAdminSocket(t *testing.T) {
	r := newRig(t, mux.Config{})
	r.start("a", "")
	admin, err := mux.DialAdmin(context.Background(), r.ctl)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	res, err := admin.Cutover("a", 0)
	if err != nil || !res.OK || res.Epoch != 1 {
		t.Fatalf("cutover %v %+v", err, res)
	}
	if err := admin.WaitHealthy("a", 0, 3*time.Second); err != nil {
		t.Fatal(err)
	}
	s, err := admin.Status()
	if err != nil || s.Active != "a" {
		t.Fatalf("status %v %+v", err, s)
	}
	if _, err := admin.Cutover("nope", 0); err == nil {
		t.Fatal("unknown slot accepted")
	}
}

// A worker that floods a connection the moment it opens overflows the client
// buffer on the worker-reader goroutine (deliver -> onSlow); WS and SSE clients
// that do not read are dropped and nobody else stalls. The ordering guarantee
// itself (onSlow set before publish) is pinned by TestOpenPublishesClientWithOnSlow.
func TestSlowClientFloodedAtOpenIsDroppedWithoutRace(t *testing.T) {
	r := newRig(t, mux.Config{ClientBuffer: 1})
	var w *worker.Worker
	opts := worker.Options{ControlPath: r.ctl, Slot: "a", Build: "flood"}
	opts.OnOpen = func(conn uint64, meta []byte, replay bool) {
		for i := 0; i < 256; i++ {
			_ = w.SendTo(conn, []byte(strings.Repeat("x", 32<<10)), false)
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var err error
	w, err = worker.Start(ctx, opts)
	if err != nil {
		t.Fatal(err)
	}
	go func() { _ = w.Serve() }()
	r.workers["a"] = w
	r.waitAttached("a")
	if _, err := r.m.Cutover("a", 0); err != nil {
		t.Fatal(err)
	}
	for round := 0; round < 5; round++ {
		// WS and SSE both register their onSlow through open().
		c := r.dialWS()
		req, _ := http.NewRequest("GET", r.srv.URL+"/events", nil)
		req.Header.Set("Accept", "text/event-stream")
		resp, err := http.DefaultClient.Do(req)
		if err == nil {
			defer resp.Body.Close()
		}
		_ = c
	}
	deadline := time.Now().Add(5 * time.Second)
	for r.m.Snapshot().Conns > 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if n := r.m.Snapshot().Conns; n != 0 {
		t.Fatalf("flooded clients that do not read must be dropped, %d left", n)
	}
}

// replies reads a WebSocket in the background (a Read with an expiring
// context would close the connection itself).
func replies(t *testing.T, c *websocket.Conn) <-chan echo.Reply {
	t.Helper()
	out := make(chan echo.Reply, 1024)
	go func() {
		for {
			_, data, err := c.Read(context.Background())
			if err != nil {
				close(out)
				return
			}
			var rep echo.Reply
			_ = json.Unmarshal(data, &rep)
			out <- rep
		}
	}()
	return out
}

// within runs f and fails the test if it does not return in d (a deadlock).
func within(t *testing.T, d time.Duration, what string, f func()) {
	t.Helper()
	done := make(chan struct{})
	go func() { defer close(done); f() }()
	select {
	case <-done:
	case <-time.After(d):
		t.Fatalf("%s did not return within %s (deadlock)", what, d)
	}
}

// Red team P0-2: the old worker stops consuming, its request ring fills and a
// client dispatch blocks on it. The cutover used to wait for that dispatch
// forever (and a TQuiesce push into the full ring would spin forever, holding
// the cutover lock). It must give up within the barrier timeout, keep the old
// worker as the only writer, and never wedge the mux lock.
func TestCutoverFromStalledWorkerTimesOutInsteadOfDeadlocking(t *testing.T) {
	r := newRig(t, mux.Config{RingBytes: 4096, BarrierTimeout: 200 * time.Millisecond})
	r.start("a", "hang-on-data")
	r.start("b", "")
	r.cutover("a")
	c := r.dialWS()
	payload := strings.Repeat("x", 1000)
	go func() {
		for i := 0; i < 32; i++ {
			if c.Write(context.Background(), websocket.MessageText, []byte(payload)) != nil {
				return
			}
		}
	}()
	time.Sleep(150 * time.Millisecond) // a hangs on the first message; four more fill its ring; the next blocks
	var res mux.CutoverResult
	var err error
	started := time.Now()
	within(t, 3*time.Second, "Cutover", func() { res, err = r.m.Cutover("b", 0) })
	if err == nil || res.Code != "MUX_BARRIER_TIMEOUT" {
		t.Fatalf("want MUX_BARRIER_TIMEOUT, got %v %+v", err, res)
	}
	if took := time.Since(started); took > time.Second {
		t.Fatalf("cutover took %s, want about the 200 ms barrier timeout", took)
	}
	var s mux.Status
	within(t, 500*time.Millisecond, "Snapshot", func() { s = r.m.Snapshot() })
	if s.Active != "a" {
		t.Fatalf("the stalled worker must stay the single writer: %+v", s)
	}
	if r.workers["b"].Gate.Active() {
		t.Fatal("b must not have been activated")
	}
}

// Red team P0-2: flushing the queue into a newly active worker that stops
// consuming used to push under the mux lock and block forever on its full
// ring, freezing every dispatch, status call and death handler. Now the flush
// gives up after the barrier timeout, the frames stay queued, and the mux
// keeps answering.
func TestFlushIntoStalledWorkerNeverHoldsTheMuxLock(t *testing.T) {
	r := newRig(t, mux.Config{RingBytes: 4096, BarrierTimeout: 200 * time.Millisecond})
	r.start("b", "hang-on-data")
	c := r.dialWS()
	payload := strings.Repeat("y", 1000)
	for i := 0; i < 20; i++ {
		if err := c.Write(context.Background(), websocket.MessageText, []byte(payload)); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(2 * time.Second)
	for r.m.Snapshot().Pending < 21 { // TOpen + 20 messages, no worker active yet
		if time.Now().After(deadline) {
			t.Fatalf("frames not queued: %+v", r.m.Snapshot())
		}
		time.Sleep(2 * time.Millisecond)
	}
	var res mux.CutoverResult
	var err error
	cutDone := make(chan struct{})
	go func() { defer close(cutDone); res, err = r.m.Cutover("b", 0) }()
	// While the flush is stuck on b's full ring, the mux lock must stay free.
	for i := 0; i < 5; i++ {
		within(t, 200*time.Millisecond, "Snapshot during a stalled flush", func() { _ = r.m.Snapshot() })
		time.Sleep(20 * time.Millisecond)
	}
	select {
	case <-cutDone:
	case <-time.After(3 * time.Second):
		t.Fatal("Cutover never returned: the flush blocked on the stalled worker")
	}
	if err != nil || !res.OK {
		t.Fatalf("the activation itself succeeded: %v %+v", err, res)
	}
	s := r.m.Snapshot()
	if s.Active != "b" || s.Pending == 0 || s.Dropped != 0 {
		t.Fatalf("unsent frames must stay queued, none dropped: %+v", s)
	}
}

// Red team P0-3: a target that answers TActive only after the barrier
// timeout. The mux falls back to the old worker, so the late one must be
// fenced off (its channel closed) and must never open its write gate: two
// open gates would be two writers.
func TestLateActivationIsFencedOff(t *testing.T) {
	r := newRig(t, mux.Config{BarrierTimeout: 200 * time.Millisecond})
	r.start("a", "")
	b := r.start("b", "slow-activate")
	r.cutover("a")
	res, err := r.m.Cutover("b", 0)
	if err == nil || res.Code != "MUX_ACTIVATE_FAILED" {
		t.Fatalf("want MUX_ACTIVATE_FAILED, got %v %+v", err, res)
	}
	if s := r.m.Snapshot(); s.Active != "a" || s.Paused {
		t.Fatalf("a must be active again: %+v", s)
	}
	// b finishes OnActivate 600 ms in; watch its gate well past that.
	for end := time.Now().Add(time.Second); time.Now().Before(end); time.Sleep(time.Millisecond) {
		if b.Gate.Active() {
			t.Fatal("the late activator opened its write gate next to the active worker")
		}
	}
	for _, w := range r.m.Snapshot().Workers {
		if strings.HasPrefix(w, "b:") {
			t.Fatalf("b must be detached (fenced off): %v", r.m.Snapshot().Workers)
		}
	}
	c := r.dialWS()
	got := replies(t, c)
	_ = c.Write(context.Background(), websocket.MessageText, []byte("x"))
	select {
	case rep := <-got:
		if rep.Slot != "a" || strings.HasPrefix(rep.Data, "ERR") {
			t.Fatalf("a must serve with writes open: %+v", rep)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no reply from a")
	}
}

// Red team P0-3: the target refuses activation and the quiesced old worker
// refuses to take the token back. The old code left the old worker as
// m.active anyway and fed it traffic it could only refuse (writes closed).
// Now nothing is active: traffic queues until a worker really activates.
func TestFailedReactivationQueuesInsteadOfFeedingQuiescedWorker(t *testing.T) {
	r := newRig(t, mux.Config{BarrierTimeout: 200 * time.Millisecond})
	r.start("a", "refuse-reactivate")
	r.start("b", "refuse-activate")
	r.cutover("a")
	c := r.dialWS()
	got := replies(t, c)
	if _, err := r.m.Cutover("b", 0); err == nil {
		t.Fatal("activation of b must fail")
	}
	if s := r.m.Snapshot(); s.Active != "" || s.Paused {
		t.Fatalf("no worker may be active (a is quiesced and refused the token): %+v", s)
	}
	_ = c.Write(context.Background(), websocket.MessageText, []byte("held"))
	select {
	case rep := <-got:
		t.Fatalf("traffic reached a worker that is not active: %+v", rep)
	case <-time.After(300 * time.Millisecond):
	}
	if s := r.m.Snapshot(); s.Pending == 0 || s.Conns != 1 {
		t.Fatalf("the frame must be held with the client connected: %+v", s)
	}
	r.start("c", "")
	r.cutover("c")
	select {
	case rep := <-got:
		if rep.Slot != "c" || rep.Data != "held" {
			t.Fatalf("the held frame must be served by c: %+v", rep)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("held frame never delivered")
	}
}

// Red team P1-3: OnQuiesce fails (its commit did not land). The worker must
// not claim TQuiesced: the cutover times out and the old worker stays the
// single writer, with its gate open again.
func TestFailedQuiesceCommitKeepsSingleWriter(t *testing.T) {
	r := newRig(t, mux.Config{BarrierTimeout: 200 * time.Millisecond})
	a := r.start("a", "fail-quiesce")
	b := r.start("b", "")
	r.cutover("a")
	res, err := r.m.Cutover("b", 0)
	if err == nil || res.Code != "MUX_BARRIER_TIMEOUT" {
		t.Fatalf("a failed quiesce must abort the cutover, got %v %+v", err, res)
	}
	if s := r.m.Snapshot(); s.Active != "a" || s.Paused {
		t.Fatalf("a must stay active: %+v", s)
	}
	if !a.Gate.Active() || b.Gate.Active() {
		t.Fatalf("exactly one writer: a=%v b=%v", a.Gate.Active(), b.Gate.Active())
	}
	c := r.dialWS()
	got := replies(t, c)
	_ = c.Write(context.Background(), websocket.MessageText, []byte("x"))
	select {
	case rep := <-got:
		if rep.Slot != "a" || strings.HasPrefix(rep.Data, "ERR") {
			t.Fatalf("a must keep serving with writes open: %+v", rep)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no reply from a")
	}
}
