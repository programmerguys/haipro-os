package supervisor_test

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/supervisor"
)

// The non-blocking deploy answers at the cutover, then commits in the background
// with the same zero-loss guarantees as Deploy.
func TestDeployAsyncReturnsAtCutoverThenCommits(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	s := e.stream()
	time.Sleep(30 * time.Millisecond)
	e.install("b", "build-2", 2, "")
	started := time.Now()
	d, rep, err := e.sup.DeployAsync("b")
	returned := time.Since(started)
	if err != nil || d == nil || rep.Phase != supervisor.PhaseProbation || rep.OK || rep.CutoverMicros <= 0 {
		t.Fatalf("async deploy must answer at the cutover: %v %+v", err, rep)
	}
	if returned > time.Second {
		t.Fatalf("DeployAsync took %s; it must not wait out the 3 s probation", returned)
	}
	if e.m.Snapshot().Active != "b" {
		t.Fatalf("traffic must already be on b: %+v", e.m.Snapshot())
	}
	if st := e.sup.Snapshot(); st.Active != "a" || st.Floor != 1 {
		t.Fatalf("nothing is committed during probation: %+v", st)
	}
	if last := e.sup.LastDeployment(); last != d || last.Report().Phase != supervisor.PhaseProbation {
		t.Fatalf("status must show the pending verdict: %+v", last.Report())
	}
	final, err := d.Wait()
	verdictAfter := time.Since(started)
	if err != nil || !final.OK || final.Phase != supervisor.PhaseCommitted || final.RolledBack {
		t.Fatalf("verdict %v %+v", err, final)
	}
	if verdictAfter < 3*time.Second {
		t.Fatalf("verdict after %s: probation must still last 3 s", verdictAfter)
	}
	time.Sleep(30 * time.Millisecond)
	if bySlot := s.finish(t); bySlot["b"] == 0 {
		t.Fatalf("b must have answered: %v", bySlot)
	}
	if st := e.sup.Snapshot(); st.Active != "b" || st.Floor != 2 || st.Builds["b"] != "build-2" {
		t.Fatalf("committed state %+v", st)
	}
	if pids := e.sup.PIDs(); pids["a"] != 0 || pids["b"] == 0 {
		t.Fatalf("old worker must be stopped after the commit: %v", pids)
	}
	t.Logf("DeployAsync answered after %s (cutover %d µs); verdict after %s", returned.Round(time.Microsecond), rep.CutoverMicros, verdictAfter.Round(time.Millisecond))
}

func TestDeployAsyncRollsBackInTheBackground(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	s := e.stream()
	time.Sleep(20 * time.Millisecond)
	e.install("b", "build-sick", 2, "no-probe")
	d, rep, err := e.sup.DeployAsync("b")
	if err != nil || rep.Phase != supervisor.PhaseProbation {
		t.Fatalf("a health failure is found after the cutover, so the call itself succeeds: %v %+v", err, rep)
	}
	final, err := d.Wait()
	if err == nil || !final.RolledBack || final.Code != "MUX_HEALTH_TIMEOUT" || final.Phase != supervisor.PhaseRolledBack {
		t.Fatalf("want a background rollback, got %v %+v", err, final)
	}
	time.Sleep(20 * time.Millisecond)
	s.finish(t)
	if st := e.sup.Snapshot(); st.Active != "a" || e.m.Snapshot().Active != "a" || len(st.Quarantine) != 1 {
		t.Fatalf("must be back on a with build-sick quarantined: %+v %+v", st, e.m.Snapshot())
	}
	if got := e.sup.LastDeployment().Report(); got.Phase != supervisor.PhaseRolledBack {
		t.Fatalf("status after the verdict: %+v", got)
	}
}

func TestDeployAsyncNeverQueuesAndPreCutoverFailuresAreSynchronous(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	// Verification refusals happen before any traffic moves: answered at once, Phase failed.
	if err := os.MkdirAll(filepath.Join(e.dir, "slots", "b"), 0o755); err != nil {
		t.Fatal(err)
	}
	if d, rep, err := e.sup.DeployAsync("b"); err == nil || d != nil || rep.Phase != supervisor.PhaseFailed || rep.Code != "SUPERVISOR_MANIFEST_MISSING" {
		t.Fatalf("missing manifest: %v %+v", err, rep)
	}
	if _, rep, err := e.sup.DeployAsync("a"); err == nil || rep.Code != "SUPERVISOR_SLOT_ACTIVE" {
		t.Fatalf("active slot: %v %+v", err, rep)
	}
	if _, rep, err := e.sup.DeployAsync("c"); err == nil || rep.Code != "SUPERVISOR_SLOT_INVALID" {
		t.Fatalf("bad slot: %v %+v", err, rep)
	}
	e.install("b", "build-2", 2, "")
	d, _, err := e.sup.DeployAsync("b")
	if err != nil {
		t.Fatal(err)
	}
	// While b is on probation nothing else may start; the async call refuses instead of blocking.
	started := time.Now()
	if _, rep, err := e.sup.DeployAsync("a"); err == nil || rep.Code != "SUPERVISOR_BUSY" || time.Since(started) > 100*time.Millisecond {
		t.Fatalf("second async deploy must be refused at once: %v %+v after %s", err, rep, time.Since(started))
	}
	// A synchronous Deploy queues behind the verdict (opMu) and then sees b active.
	if _, err := e.sup.Deploy("b"); err == nil {
		t.Fatal("after the verdict b is active; deploying onto it must be refused")
	}
	select {
	case <-d.Done():
	default:
		t.Fatal("the sync Deploy returned before the async verdict: operations overlapped")
	}
	if rep, err := d.Wait(); err != nil || rep.Phase != supervisor.PhaseCommitted {
		t.Fatalf("verdict %v %+v", err, rep)
	}
}

func TestShutdownDuringAsyncProbationEndsTheVerdict(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	e.install("b", "build-2", 2, "")
	d, _, err := e.sup.DeployAsync("b")
	if err != nil {
		t.Fatal(err)
	}
	if e.m.Snapshot().Active != "b" {
		t.Fatalf("b must carry the traffic during probation: %+v", e.m.Snapshot())
	}
	started := time.Now()
	e.sup.Shutdown()
	if took := time.Since(started); took > 2500*time.Millisecond {
		t.Fatalf("shutdown took %s", took)
	}
	select {
	case <-d.Done():
	default:
		t.Fatal("Shutdown returned while the async verdict was still running")
	}
	rep, err := d.Wait()
	if err == nil || rep.Code != "SUPERVISOR_SHUTTING_DOWN" || rep.Phase != supervisor.PhaseFailed {
		t.Fatalf("verdict after shutdown: %v %+v", err, rep)
	}
	if pids := e.sup.PIDs(); len(pids) != 0 {
		t.Fatalf("no worker may stay tracked after Shutdown: %v", pids)
	}
	if q := e.sup.Snapshot().Quarantine; len(q) != 0 {
		t.Fatalf("a shutdown is not the build's fault: quarantine %v", q)
	}
}

func TestAdminSocketAsyncDeployAndStatus(t *testing.T) {
	e := newEnv(t)
	e.install("a", "build-1", 1, "")
	if _, err := e.sup.Boot(); err != nil {
		t.Fatal(err)
	}
	dir, err := os.MkdirTemp("/tmp", "sup-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "admin.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	served := make(chan struct{})
	go func() { _ = e.sup.ServeAdmin(ctx, l); close(served) }()
	defer func() { cancel(); <-served }()
	type answer struct {
		OK         bool              `json:"ok"`
		Code       string            `json:"code"`
		Deployment uint64            `json:"deployment"`
		Report     supervisor.Report `json:"report"`
	}
	call := func(op, slot string, async bool) answer {
		raw, _ := supervisor.CallWith(ctx, path, op, slot, async)
		var a answer
		if err := json.Unmarshal(raw, &a); err != nil {
			t.Fatalf("%s: %v (%s)", op, err, raw)
		}
		return a
	}
	if a := call("deploy-status", "", false); a.OK || a.Code != "SUPERVISOR_NO_DEPLOYMENT" {
		t.Fatalf("no deployment yet: %+v", a)
	}
	e.install("b", "build-2", 2, "")
	started := time.Now()
	a := call("deploy", "b", true)
	if !a.OK || a.Deployment == 0 || a.Report.Phase != supervisor.PhaseProbation || time.Since(started) > time.Second {
		t.Fatalf("async admin deploy: %+v after %s", a, time.Since(started))
	}
	if st := call("deploy-status", "", false); !st.OK || st.Deployment != a.Deployment || st.Report.Phase != supervisor.PhaseProbation {
		t.Fatalf("status during probation: %+v", st)
	}
	if _, err := e.sup.LastDeployment().Wait(); err != nil {
		t.Fatal(err)
	}
	if st := call("deploy-status", "", false); !st.OK || st.Report.Phase != supervisor.PhaseCommitted || !st.Report.OK {
		t.Fatalf("status after the verdict: %+v", st)
	}
}
