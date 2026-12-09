// hotcut-bench is the local cutover micro-benchmark: an in-process broker-mux
// on loopback, two real worker processes (this binary re-executed with
// -worker, so SCM_RIGHTS and the shared rings cross a process boundary), K
// WebSocket clients streaming continuously, and N cutovers A<->B. It reports
// the cutover window (dispatch paused -> resumed) and the client-observed
// round trip during cutovers, and fails if any client disconnected or any
// message was lost, duplicated or reordered.
//
//	go run ./cmd/hotcut-bench -cutovers 200 -clients 8 -out bench.json
//
// Numbers from a Mac are logic-level evidence only; device conclusions need
// the same run on the Pixel 9 (contract gate G4).
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/internal/echo"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/mux"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/worker"
)

type sample struct {
	sent  time.Time
	rttUs int64
}

type summary struct {
	N    int     `json:"n"`
	P50  float64 `json:"p50"`
	P95  float64 `json:"p95"`
	P99  float64 `json:"p99"`
	Max  float64 `json:"max"`
	Unit string  `json:"unit"`
}

func summarize(values []float64, unit string) summary {
	if len(values) == 0 {
		return summary{Unit: unit}
	}
	v := append([]float64(nil), values...)
	sort.Float64s(v)
	at := func(q float64) float64 {
		i := int(q*float64(len(v)-1) + 0.5)
		return v[i]
	}
	return summary{N: len(v), P50: at(0.50), P95: at(0.95), P99: at(0.99), Max: v[len(v)-1], Unit: unit}
}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "-worker" {
		runWorker()
		return
	}
	cutovers := flag.Int("cutovers", 200, "number of cutovers")
	clients := flag.Int("clients", 8, "concurrent WebSocket clients")
	interval := flag.Duration("interval", time.Millisecond, "per-client send interval")
	gap := flag.Duration("gap", 15*time.Millisecond, "pause between cutovers")
	out := flag.String("out", "", "write raw results (JSON) here")
	fsync := flag.Bool("quiesce-fsync", false, "the old worker commits 64 KiB with fsync while quiescing")
	flag.Parse()
	if *fsync {
		_ = os.Setenv("HOTCUT_FAULT", "fsync-quiesce")
	}
	if err := bench(*cutovers, *clients, *interval, *gap, *out); err != nil {
		log.Fatal(err)
	}
}

func runWorker() {
	opts := worker.FromEnv(worker.Options{})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	w, err := echo.Start(ctx, opts.ControlPath, opts.Slot, echo.ParseFaults(os.Getenv("HOTCUT_FAULT")), opts.Notify)
	cancel()
	if err != nil {
		log.Fatal(err)
	}
	_ = w.Serve()
}

func spawn(self, control, slot string) (*exec.Cmd, time.Duration, error) {
	r, w, err := os.Pipe()
	if err != nil {
		return nil, 0, err
	}
	defer r.Close()
	cmd := exec.Command(self, "-worker")
	cmd.Env = append(os.Environ(), worker.EnvControl+"="+control, worker.EnvSlot+"="+slot, worker.EnvNotifyFD+"=3")
	cmd.ExtraFiles = []*os.File{w}
	cmd.Stderr = os.Stderr
	start := time.Now()
	if err := cmd.Start(); err != nil {
		_ = w.Close()
		return nil, 0, err
	}
	_ = w.Close()
	_ = r.SetReadDeadline(start.Add(5 * time.Second))
	var one [1]byte
	if n, err := r.Read(one[:]); n != 1 {
		_ = cmd.Process.Kill()
		return nil, 0, fmt.Errorf("worker %s never became ready: %v", slot, err)
	}
	return cmd, time.Since(start), nil
}

func bench(cutovers, clients int, interval, gap time.Duration, out string) error {
	self, err := os.Executable()
	if err != nil {
		return err
	}
	dir, err := os.MkdirTemp("/tmp", "hcb")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	control := filepath.Join(dir, "c.sock")
	m := mux.New(mux.Config{Logf: func(string, ...any) {}})
	cl, err := net.ListenUnix("unix", &net.UnixAddr{Name: control, Net: "unix"})
	if err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { _ = m.ServeControl(ctx, cl) }()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return err
	}
	srv := &http.Server{Handler: m.Handler()}
	go func() { _ = srv.Serve(ln) }()
	defer srv.Close()

	var readies []float64
	procs := map[string]*exec.Cmd{}
	for _, slot := range []string{"a", "b"} {
		cmd, ready, err := spawn(self, control, slot)
		if err != nil {
			return err
		}
		defer func() { _ = cmd.Process.Kill(); _ = cmd.Wait() }()
		procs[slot] = cmd
		readies = append(readies, float64(ready.Microseconds())/1000)
	}
	waitAttached := func(slot string) error {
		deadline := time.Now().Add(3 * time.Second)
		for time.Now().Before(deadline) {
			for _, w := range m.Snapshot().Workers {
				if strings.HasPrefix(w, slot+":") {
					return nil
				}
			}
			time.Sleep(time.Millisecond)
		}
		return fmt.Errorf("slot %s not attached", slot)
	}
	for _, slot := range []string{"a", "b"} {
		if err := waitAttached(slot); err != nil {
			return err
		}
	}
	if _, err := m.Cutover("a", 0); err != nil {
		return err
	}
	if err := m.WaitHealthy("a", 0, 3*time.Second); err != nil {
		return err
	}

	url := "ws://" + ln.Addr().String() + "/bench"
	type clientResult struct {
		samples []sample
		sent    int
		err     error
	}
	results := make([]*clientResult, clients)
	stop := make(chan struct{})
	var wg sync.WaitGroup
	for i := 0; i < clients; i++ {
		res := &clientResult{}
		results[i] = res
		c, _, err := websocket.Dial(ctx, url, nil)
		if err != nil {
			return err
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer c.CloseNow()
			sentAt := make([]time.Time, 0, 1<<16)
			var mu sync.Mutex
			readDone := make(chan struct{})
			go func() {
				defer close(readDone)
				next := 1
				for {
					rctx, rcancel := context.WithTimeout(ctx, 10*time.Second)
					_, data, err := c.Read(rctx)
					rcancel()
					if err != nil {
						res.err = fmt.Errorf("client dropped after %d replies: %w", next-1, err)
						return
					}
					var rep echo.Reply
					if err := json.Unmarshal(data, &rep); err != nil {
						res.err = err
						return
					}
					if rep.Data == "END" {
						return
					}
					if rep.Data != fmt.Sprint(next) {
						res.err = fmt.Errorf("reply %q where %d was expected (loss, duplicate or reorder)", rep.Data, next)
						return
					}
					mu.Lock()
					t0 := sentAt[next-1]
					mu.Unlock()
					res.samples = append(res.samples, sample{sent: t0, rttUs: time.Since(t0).Microseconds()})
					next++
				}
			}()
			ticker := time.NewTicker(interval)
			defer ticker.Stop()
			n := 0
		loop:
			for {
				select {
				case <-stop:
					break loop
				case <-ticker.C:
				}
				n++
				mu.Lock()
				sentAt = append(sentAt, time.Now())
				mu.Unlock()
				if err := c.Write(ctx, websocket.MessageText, []byte(fmt.Sprint(n))); err != nil {
					res.err = fmt.Errorf("client write failed: %w", err)
					n--
					break
				}
			}
			res.sent = n
			if res.err == nil {
				_ = c.Write(ctx, websocket.MessageText, []byte("END"))
			}
			<-readDone
			_ = c.Close(websocket.StatusNormalClosure, "")
		}()
	}

	time.Sleep(200 * time.Millisecond) // steady state before the first cutover
	type cutRecord struct {
		start    time.Time
		WindowUs int64 `json:"windowUs"`
		Quiesce  int64 `json:"quiesceUs"`
		Queued   int   `json:"queued"`
		Replayed int   `json:"replayed"`
		HealthUs int64 `json:"healthyUs"`
	}
	var cuts []cutRecord
	var windows, healthy []float64
	for i := 0; i < cutovers; i++ {
		slot := []string{"b", "a"}[i%2]
		started := time.Now()
		res, err := m.Cutover(slot, 0)
		if err != nil {
			close(stop)
			return fmt.Errorf("cutover %d: %v", i, err)
		}
		if err := m.WaitHealthy(slot, 0, 3*time.Second); err != nil {
			close(stop)
			return fmt.Errorf("cutover %d health: %v", i, err)
		}
		h := time.Since(started).Microseconds()
		cuts = append(cuts, cutRecord{start: started, WindowUs: res.WindowMicros, Quiesce: res.QuiesceMicro, Queued: res.Queued, Replayed: res.Replayed, HealthUs: h})
		windows = append(windows, float64(res.WindowMicros)/1000)
		healthy = append(healthy, float64(h)/1000)
		time.Sleep(gap)
	}
	time.Sleep(100 * time.Millisecond)
	close(stop)
	wg.Wait()

	var all, during, steady []float64
	total := 0
	for i, r := range results {
		if r.err != nil {
			return fmt.Errorf("client %d: %w", i, r.err)
		}
		if len(r.samples) != r.sent {
			return fmt.Errorf("client %d: %d replies for %d messages", i, len(r.samples), r.sent)
		}
		total += r.sent
		for _, s := range r.samples {
			ms := float64(s.rttUs) / 1000
			all = append(all, ms)
			in := false
			for _, c := range cuts {
				end := c.start.Add(time.Duration(c.WindowUs) * time.Microsecond)
				if !s.sent.Before(c.start.Add(-2*time.Millisecond)) && s.sent.Before(end.Add(2*time.Millisecond)) {
					in = true
					break
				}
			}
			if in {
				during = append(during, ms)
			} else {
				steady = append(steady, ms)
			}
		}
	}
	report := map[string]any{
		"host":                  fmt.Sprintf("%s/%s %s, %d CPUs", runtime.GOOS, runtime.GOARCH, runtime.Version(), runtime.NumCPU()),
		"clients":               clients,
		"cutovers":              cutovers,
		"messages":              total,
		"lostOrReordered":       0,
		"clientDisconnects":     0,
		"workerReadyMs":         summarize(readies, "ms"),
		"cutoverWindowMs":       summarize(windows, "ms"),
		"cutoverToHealthyMs":    summarize(healthy, "ms"),
		"rttSteadyMs":           summarize(steady, "ms"),
		"rttDuringCutoverMs":    summarize(during, "ms"),
		"rttAllMs":              summarize(all, "ms"),
		"muxStatus":             m.Snapshot(),
		"boundary":              "Mac loopback, logic-level evidence; Pixel 9 numbers are required for gate G4",
		"windowDefinition":      "dispatch paused -> old quiesced -> new activated -> queue flushed -> dispatch resumed",
		"interMessageIntervalS": interval.Seconds(),
		"quiesceCommit":         map[bool]string{true: "64 KiB write + fsync per quiesce", false: "none"}[os.Getenv("HOTCUT_FAULT") == "fsync-quiesce"],
	}
	pretty, _ := json.MarshalIndent(report, "", "  ")
	fmt.Println(string(pretty))
	if out != "" {
		report["cuts"] = cuts
		raw, _ := json.MarshalIndent(report, "", "  ")
		if err := os.WriteFile(out, append(raw, '\n'), 0o644); err != nil {
			return err
		}
	}
	if m.Snapshot().Dropped != 0 {
		return errors.New("mux dropped frames")
	}
	return nil
}
