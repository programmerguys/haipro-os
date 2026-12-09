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

func newRig(t *testing.T, cfg mux.Config) *rig {
	t.Helper()
	cfg.Logf = t.Logf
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
