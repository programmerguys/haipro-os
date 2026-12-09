package e2e

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// Make-before-break: rotating the tunnel under load never fails a request,
// and a stream already in flight on the old tunnel finishes on it.
func TestTunnelRotationMakeBeforeBreak(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	p := f.newPhone()
	p.register()
	p.session("haipro")
	firstEpoch := f.dmn.Snapshot().TunnelEpoch
	if firstEpoch == 0 || f.srv.Hub().Status(f.cfg.MachineID).Epoch != firstEpoch {
		t.Fatalf("daemon and relay should agree on a tunnel epoch: %d vs %+v", firstEpoch, f.srv.Hub().Status(f.cfg.MachineID))
	}

	// A long-lived SSE response, in flight on the first tunnel.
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
	if line, err := reader.ReadString('\n'); err != nil || line != "data: first\n" {
		t.Fatalf("first event: %q %v", line, err)
	}

	// Continuous short requests from several goroutines during every rotation.
	var ok, failed atomic.Int64
	var failures sync.Map
	stop := make(chan struct{})
	var wg sync.WaitGroup
	for w := 0; w < 4; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; ; i++ {
				select {
				case <-stop:
					return
				default:
				}
				a := p.relayed("GET", fmt.Sprintf("/load/%d/%d", w, i), nil, nil)
				if a.status == 200 {
					ok.Add(1)
				} else {
					failed.Add(1)
					failures.Store(fmt.Sprintf("%d/%d", w, i), fmt.Sprintf("%d %s", a.status, a.body))
				}
			}
		}(w)
	}
	time.Sleep(50 * time.Millisecond)
	epochs := []uint64{firstEpoch}
	for r := 0; r < 5; r++ {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		err := f.dmn.Rotate(ctx)
		cancel()
		if err != nil {
			t.Fatalf("rotation %d: %v", r, err)
		}
		e := f.dmn.Snapshot().TunnelEpoch
		if e <= epochs[len(epochs)-1] {
			t.Fatalf("epoch must grow: %v then %d", epochs, e)
		}
		epochs = append(epochs, e)
		deadline := time.Now().Add(2 * time.Second)
		for f.srv.Hub().Status(f.cfg.MachineID).Epoch != e && time.Now().Before(deadline) {
			time.Sleep(time.Millisecond)
		}
		if got := f.srv.Hub().Status(f.cfg.MachineID).Epoch; got != e {
			t.Fatalf("relay routes epoch %d, daemon says %d", got, e)
		}
		time.Sleep(40 * time.Millisecond)
	}
	close(stop)
	wg.Wait()
	failures.Range(func(k, v any) bool { t.Errorf("request %v failed: %v", k, v); return true })
	if failed.Load() != 0 || ok.Load() < 20 {
		t.Fatalf("%d ok, %d failed", ok.Load(), failed.Load())
	}
	// The SSE response started on the first tunnel is still alive and completes.
	close(f.sseGo)
	rest, _ := io.ReadAll(reader)
	if !strings.Contains(string(rest), "data: second") {
		t.Fatalf("in-flight stream across 5 rotations: %q", rest)
	}
	st := f.dmn.Snapshot()
	if st.Rotations != 5 || st.State != "connected" {
		t.Fatalf("daemon status %+v", st)
	}
	t.Logf("%d requests ok across 5 rotations, epochs %v", ok.Load(), epochs)
}

func TestRotateWithoutTunnelOrAfterStop(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")
	f.stopDaemon()
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	if err := f.dmn.Rotate(ctx); err == nil {
		t.Fatal("rotate without a running daemon must fail")
	}
}
