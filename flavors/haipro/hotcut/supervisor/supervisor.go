// Package supervisor is haipro-supervisor: it keeps two worker slots
// (/data/haipro/slots/{a,b}), starts the inactive one as a Warm Standby next
// to the active one, asks broker-mux to cut over, and rolls back by itself if
// the new worker is not healthy within 3 s.
//
//	verify(Ed25519, SHA-256, rollback floor, quarantine)
//	─► spawn with a notification pipe ─► 1 byte "ready" (prewarmed, read-only, ≤ ReadyTimeout)
//	─► mux.Cutover (old quiesces, new activates; clients never notice)
//	─► probation (3 s): probe answered and still alive at the end ─► commit: active=new, floor↑, stop old
//	                                                        └──► rollback: mux.Cutover(old warm standby), stop new, quarantine build
//
// Deploy runs all of it before returning. DeployAsync returns as soon as the
// cutover took effect (traffic is on the new worker) and leaves health check,
// probation and the commit-or-rollback verdict to a background goroutine that
// still holds the operation lock; Deployment.Wait / LastDeployment report it.
//
// Failures before the cutover never touch traffic: the old worker simply
// stays active. The state file is replaced atomically, so a power cut leaves
// either the old or the new decision, never a mix.
package supervisor

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"sync"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/mux"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/worker"
)

// MuxControl is what the supervisor needs from broker-mux (*mux.Mux in
// process, *mux.Admin over the control socket).
type MuxControl interface {
	Cutover(slot string, pid int) (mux.CutoverResult, error)
	WaitHealthy(slot string, pid int, timeout time.Duration) error
}

// Config configures a Supervisor.
type Config struct {
	SlotsDir    string // default /data/haipro/slots
	StateDir    string // default /data/haipro/supervisor
	TrustFile   string // read-only location, e.g. /system_ext/etc/haipro/slot-trust.json
	ControlPath string // the mux control socket, passed to workers
	Mux         MuxControl
	// ReadyTimeout bounds spawn -> readiness byte (default 3 s).
	ReadyTimeout time.Duration
	// HealthTimeout is the post-cutover watchdog and probation window (default 3 s):
	// the new worker must answer the probe within it and still be alive at its end.
	HealthTimeout time.Duration
	// Env is added to every worker's environment.
	Env  []string
	Logf func(format string, args ...any)
}

// State is persisted in <StateDir>/supervisor.json.
type State struct {
	Version    int               `json:"version"`
	Active     string            `json:"active"`
	LastGood   string            `json:"lastGood"`
	Floor      uint64            `json:"floor"`
	Builds     map[string]string `json:"builds"`
	Quarantine []string          `json:"quarantine"`
}

// Report describes one deploy or boot.
type Report struct {
	Slot          string            `json:"slot"`
	BuildID       string            `json:"buildId,omitempty"`
	OK            bool              `json:"ok"`
	Code          string            `json:"code,omitempty"`
	ReadyMicros   int64             `json:"readyMicros,omitempty"`
	Cutover       mux.CutoverResult `json:"cutover"`
	HealthyMicros int64             `json:"healthyMicros,omitempty"`
	// RolledBack is true only when the old worker is active again.
	RolledBack     bool   `json:"rolledBack,omitempty"`
	RollbackMicros int64  `json:"rollbackMicros,omitempty"`
	RollbackError  string `json:"rollbackError,omitempty"`
	// Phase is set by DeployAsync: "probation" while the verdict is pending,
	// then "committed", "rolledBack" or "failed". Empty for synchronous calls.
	Phase string `json:"phase,omitempty"`
	// CutoverMicros is deploy start -> cutover effective (what DeployAsync waits for).
	CutoverMicros int64 `json:"cutoverMicros,omitempty"`
}

// Deployment phases reported by DeployAsync.
const (
	PhaseProbation  = "probation"
	PhaseCommitted  = "committed"
	PhaseRolledBack = "rolledBack"
	PhaseFailed     = "failed"
)

// Deployment is one DeployAsync in flight or finished.
type Deployment struct {
	ID   uint64
	done chan struct{}
	mu   sync.Mutex
	rep  Report
	err  error
}

// Done is closed once the verdict (commit or rollback) is in.
func (d *Deployment) Done() <-chan struct{} { return d.done }

// Report is the latest view: Phase "probation" until Done is closed.
func (d *Deployment) Report() Report {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.rep
}

// Wait blocks until the verdict and returns the same result a synchronous Deploy would have.
func (d *Deployment) Wait() (Report, error) {
	<-d.done
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.rep, d.err
}

func (d *Deployment) finish(rep Report, err error) {
	switch {
	case err == nil:
		rep.Phase = PhaseCommitted
	case rep.RolledBack:
		rep.Phase = PhaseRolledBack
	default:
		rep.Phase = PhaseFailed
	}
	d.mu.Lock()
	d.rep, d.err = rep, err
	d.mu.Unlock()
	close(d.done)
}

type proc struct {
	slot, build string
	cmd         *exec.Cmd
	exited      chan struct{}
}

func (p *proc) pid() int { return p.cmd.Process.Pid }

// Supervisor manages the slots.
//
// Every operation that starts or replaces workers (Boot, Deploy, Watch's
// crash restart) runs under opMu, one at a time: two overlapping deploys
// would otherwise both spawn, both cut over and each stop "the old" worker,
// leaving an orphan or two actives. Every process is tracked under mu from
// the moment it is spawned (staging until committed, then procs), so
// Shutdown can always find and kill all of them, including one that is
// still waiting for its ready byte or sitting in probation.
type Supervisor struct {
	cfg     Config
	keys    map[string]ed25519.PublicKey
	opMu    sync.Mutex
	mu      sync.Mutex
	state   State
	procs   map[string]*proc   // committed (active) worker per slot
	staging map[*proc]struct{} // spawned, not committed: ready wait, cutover, probation
	closed  bool
	ctx     context.Context // ends at Shutdown
	cancel  context.CancelFunc
	bg      sync.WaitGroup // DeployAsync verdicts still running; Shutdown waits for them
	deploys uint64
	last    *Deployment // most recent DeployAsync, under mu
}

// errShuttingDown refuses work after Shutdown started.
var errShuttingDown = errors.New("SUPERVISOR_SHUTTING_DOWN")

// errBusy: DeployAsync never queues behind another operation (that is what Deploy is for).
var errBusy = errors.New("SUPERVISOR_BUSY")

// New loads the trust file and the state.
func New(cfg Config) (*Supervisor, error) {
	if cfg.SlotsDir == "" {
		cfg.SlotsDir = "/data/haipro/slots"
	}
	if cfg.StateDir == "" {
		cfg.StateDir = "/data/haipro/supervisor"
	}
	if cfg.ReadyTimeout == 0 {
		cfg.ReadyTimeout = 3 * time.Second
	}
	if cfg.HealthTimeout == 0 {
		cfg.HealthTimeout = 3 * time.Second
	}
	if cfg.Mux == nil {
		return nil, errors.New("SUPERVISOR_MUX_REQUIRED")
	}
	keys, err := LoadTrust(cfg.TrustFile)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(cfg.StateDir, 0o700); err != nil {
		return nil, err
	}
	s := &Supervisor{cfg: cfg, keys: keys, procs: map[string]*proc{}, staging: map[*proc]struct{}{}}
	s.ctx, s.cancel = context.WithCancel(context.Background())
	s.state = State{Version: 1, Builds: map[string]string{}}
	if raw, err := os.ReadFile(s.statePath()); err == nil {
		var st State
		if json.Unmarshal(raw, &st) == nil && st.Version == 1 {
			if st.Builds == nil {
				st.Builds = map[string]string{}
			}
			s.state = st
		} else {
			_ = os.Rename(s.statePath(), s.statePath()+".invalid")
		}
	}
	return s, nil
}

func (s *Supervisor) logf(format string, args ...any) {
	if s.cfg.Logf != nil {
		s.cfg.Logf(format, args...)
	} else {
		log.Printf(format, args...)
	}
}

func (s *Supervisor) statePath() string { return filepath.Join(s.cfg.StateDir, "supervisor.json") }

func (s *Supervisor) saveLocked() error {
	raw, _ := json.MarshalIndent(s.state, "", "  ")
	return writeAtomic(s.statePath(), append(raw, '\n'))
}

// Snapshot returns a copy of the state.
func (s *Supervisor) Snapshot() State {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.state
	st.Builds = map[string]string{}
	for k, v := range s.state.Builds {
		st.Builds[k] = v
	}
	st.Quarantine = append([]string(nil), s.state.Quarantine...)
	return st
}

func (s *Supervisor) policyLocked() Policy {
	q := map[string]bool{}
	for _, b := range s.state.Quarantine {
		q[b] = true
	}
	return Policy{Floor: s.state.Floor, Quarantine: q}
}

func (s *Supervisor) quarantineLocked(build string) {
	if build == "" {
		return
	}
	for _, b := range s.state.Quarantine {
		if b == build {
			return
		}
	}
	s.state.Quarantine = append(s.state.Quarantine, build)
	if len(s.state.Quarantine) > 64 {
		s.state.Quarantine = s.state.Quarantine[len(s.state.Quarantine)-64:]
	}
	_ = s.saveLocked()
}

func validSlot(slot string) bool { return slot == "a" || slot == "b" }

func other(slot string) string {
	if slot == "a" {
		return "b"
	}
	return "a"
}

// launch verifies a slot and starts its worker as a warm standby.
func (s *Supervisor) launch(slot string) (*proc, Manifest, time.Duration, error) {
	s.mu.Lock()
	policy := s.policyLocked()
	s.mu.Unlock()
	man, payload, err := Verify(filepath.Join(s.cfg.SlotsDir, slot), s.keys, policy)
	if err != nil {
		return nil, man, 0, err
	}
	readR, readW, err := os.Pipe()
	if err != nil {
		return nil, man, 0, err
	}
	defer readR.Close()
	cmd := exec.Command(payload, man.Args...)
	cmd.Dir = filepath.Join(s.cfg.SlotsDir, slot)
	cmd.Env = append(append(os.Environ(), s.cfg.Env...),
		worker.EnvControl+"="+s.cfg.ControlPath, worker.EnvSlot+"="+slot, worker.EnvBuild+"="+man.BuildID, worker.EnvNotifyFD+"=3")
	cmd.ExtraFiles = []*os.File{readW}
	cmd.Stdout, cmd.Stderr = os.Stderr, os.Stderr
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	started := time.Now()
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		_ = readW.Close()
		return nil, man, 0, errShuttingDown
	}
	if err := cmd.Start(); err != nil {
		s.mu.Unlock()
		_ = readW.Close()
		return nil, man, 0, fmt.Errorf("SUPERVISOR_SPAWN_FAILED: %w", err)
	}
	p := &proc{slot: slot, build: man.BuildID, cmd: cmd, exited: make(chan struct{})}
	s.staging[p] = struct{}{} // tracked before anything can fail or Shutdown can miss it
	s.mu.Unlock()
	_ = readW.Close()
	go func() { _ = cmd.Wait(); close(p.exited) }()
	_ = readR.SetReadDeadline(started.Add(s.cfg.ReadyTimeout))
	var one [1]byte
	n, rerr := readR.Read(one[:])
	if n == 1 && one[0] == 'R' {
		return p, man, time.Since(started), nil
	}
	s.discard(p)
	if s.ctx.Err() != nil {
		return nil, man, 0, errShuttingDown
	}
	if errors.Is(rerr, os.ErrDeadlineExceeded) {
		return nil, man, 0, errors.New("SUPERVISOR_READY_TIMEOUT")
	}
	if rerr == io.EOF || rerr == nil {
		return nil, man, 0, errors.New("SUPERVISOR_WORKER_EXITED")
	}
	return nil, man, 0, errors.New("SUPERVISOR_READY_FAILED")
}

// signalGroup signals the worker's whole process group (it is started with
// Setpgid, so the group id is its pid): helpers it forked die with it.
func (p *proc) signalGroup(sig syscall.Signal) {
	if err := syscall.Kill(-p.pid(), sig); err != nil && err != syscall.ESRCH {
		_ = p.cmd.Process.Signal(sig)
	}
}

// stop terminates a worker and everything in its process group (SIGTERM,
// then SIGKILL after grace). It returns once the worker was reaped.
func (s *Supervisor) stop(p *proc, grace time.Duration) {
	if p == nil {
		return
	}
	select {
	case <-p.exited:
		p.signalGroup(syscall.SIGKILL) // the leader is gone; its children must not linger
		return
	default:
	}
	if grace > 0 {
		p.signalGroup(syscall.SIGTERM)
		select {
		case <-p.exited:
		case <-time.After(grace):
		}
	}
	p.signalGroup(syscall.SIGKILL)
	<-p.exited
	p.signalGroup(syscall.SIGKILL) // members that ignored SIGTERM and outlived the leader
}

// discard stops a worker that was never committed and forgets it.
func (s *Supervisor) discard(p *proc) {
	s.stop(p, 0)
	s.mu.Lock()
	delete(s.staging, p)
	s.mu.Unlock()
}

// verificationFailure is a refusal that says nothing about the build's runtime health.
func verificationFailure(err error) bool {
	switch err.Error() {
	case "SUPERVISOR_MANIFEST_MISSING", "SUPERVISOR_SIGNATURE_MISSING", "SUPERVISOR_MANIFEST_INVALID",
		"SUPERVISOR_SIGNATURE_INVALID", "SUPERVISOR_BUILD_QUARANTINED", "SUPERVISOR_ROLLBACK_INDEX",
		"SUPERVISOR_PAYLOAD_MISSING", "SUPERVISOR_PAYLOAD_SHA256":
		return true
	}
	return false
}

// Boot starts the recorded active slot (or a), falling back to the other slot.
func (s *Supervisor) Boot() (Report, error) {
	s.opMu.Lock()
	defer s.opMu.Unlock()
	s.mu.Lock()
	first := s.state.Active
	if !validSlot(first) {
		first = "a"
	}
	s.mu.Unlock()
	rep, err := s.activate(first, true)
	if err == nil {
		return rep, nil
	}
	s.logf("supervisor: boot of slot %s failed (%v); trying slot %s", first, err, other(first))
	rep2, err2 := s.activate(other(first), true)
	if err2 != nil {
		return rep2, fmt.Errorf("SUPERVISOR_NO_BOOTABLE_SLOT: %v / %v", err, err2)
	}
	return rep2, nil
}

// Deploy hot-swaps to slot, which must not be the active one, and returns
// after the probation verdict (committed, or rolled back).
func (s *Supervisor) Deploy(slot string) (Report, error) {
	if !validSlot(slot) {
		return Report{Slot: slot, Code: "SUPERVISOR_SLOT_INVALID"}, errors.New("SUPERVISOR_SLOT_INVALID")
	}
	s.opMu.Lock()
	defer s.opMu.Unlock()
	if rep, err := s.refuseActiveLocked(slot); err != nil {
		return rep, err
	}
	return s.activate(slot, false)
}

func (s *Supervisor) refuseActiveLocked(slot string) (Report, error) {
	s.mu.Lock()
	active := s.state.Active
	running := s.procs[active] != nil
	s.mu.Unlock()
	if slot == active && running {
		return Report{Slot: slot, Code: "SUPERVISOR_SLOT_ACTIVE"}, errors.New("SUPERVISOR_SLOT_ACTIVE")
	}
	return Report{}, nil
}

// DeployAsync is the non-blocking Deploy: it returns once the cutover took
// effect (Report.Phase "probation", the new worker carries the traffic) and
// finishes health check, the probation window and the commit-or-rollback in
// the background. Failures before the cutover (verification, start, cutover)
// return synchronously with Phase "failed", exactly like Deploy. It never
// waits for another operation: one in progress (Boot, Deploy, a previous
// DeployAsync still on probation, a crash restart) is SUPERVISOR_BUSY.
// The background verdict keeps the operation lock, so nothing can overlap
// it; Shutdown cuts the probation short and waits for it.
func (s *Supervisor) DeployAsync(slot string) (*Deployment, Report, error) {
	if !validSlot(slot) {
		return nil, Report{Slot: slot, Code: "SUPERVISOR_SLOT_INVALID", Phase: PhaseFailed}, errors.New("SUPERVISOR_SLOT_INVALID")
	}
	if !s.opMu.TryLock() {
		return nil, Report{Slot: slot, Code: errBusy.Error(), Phase: PhaseFailed}, errBusy
	}
	if rep, err := s.refuseActiveLocked(slot); err != nil {
		s.opMu.Unlock()
		rep.Phase = PhaseFailed
		return nil, rep, err
	}
	started := time.Now()
	pend, rep, err := s.cutover(slot)
	if err != nil {
		s.opMu.Unlock()
		rep.Phase = PhaseFailed
		return nil, rep, err
	}
	rep.CutoverMicros = time.Since(started).Microseconds()
	rep.Phase = PhaseProbation
	s.mu.Lock()
	if s.closed {
		// Shutdown began between the cutover and here: run the verdict inline,
		// it sees the shutdown at once and discards the new worker.
		s.mu.Unlock()
		final, ferr := s.probate(pend, rep)
		s.opMu.Unlock()
		final.Phase = PhaseFailed
		return nil, final, ferr
	}
	s.deploys++
	d := &Deployment{ID: s.deploys, done: make(chan struct{}), rep: rep}
	s.last = d
	s.bg.Add(1)
	s.mu.Unlock()
	go func() {
		defer s.bg.Done()
		final, ferr := s.probate(pend, rep)
		s.opMu.Unlock()
		d.finish(final, ferr)
	}()
	return d, rep, nil
}

// LastDeployment is the most recent DeployAsync (nil if none): its Report
// says whether the verdict is still pending.
func (s *Supervisor) LastDeployment() *Deployment {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.last
}

// pending is a worker that carries the traffic but has not passed probation.
type pending struct {
	slot, oldSlot string
	boot          bool
	p, old        *proc
	man           Manifest
}

func (s *Supervisor) activate(slot string, boot bool) (Report, error) {
	pend, rep, err := s.cutoverAs(slot, boot)
	if err != nil {
		return rep, err
	}
	return s.probate(pend, rep)
}

func (s *Supervisor) cutover(slot string) (*pending, Report, error) { return s.cutoverAs(slot, false) }

// cutoverAs verifies and starts slot, then moves the traffic to it. Any error
// leaves the old worker active.
func (s *Supervisor) cutoverAs(slot string, boot bool) (*pending, Report, error) {
	rep := Report{Slot: slot}
	fail := func(code string) (*pending, Report, error) {
		rep.Code = code
		return nil, rep, errors.New(code)
	}
	p, man, ready, err := s.launch(slot)
	rep.BuildID, rep.ReadyMicros = man.BuildID, ready.Microseconds()
	if err != nil {
		if !verificationFailure(err) && !errors.Is(err, errShuttingDown) {
			s.mu.Lock()
			s.quarantineLocked(man.BuildID)
			s.mu.Unlock()
		}
		return fail(codeOf(err))
	}
	s.mu.Lock()
	oldSlot := s.state.Active
	old := s.procs[oldSlot]
	if oldSlot == slot {
		old = nil
	}
	s.mu.Unlock()
	if s.ctx.Err() != nil {
		s.discard(p)
		return fail(errShuttingDown.Error())
	}
	cut, err := s.cfg.Mux.Cutover(slot, p.pid())
	rep.Cutover = cut
	if err != nil {
		s.discard(p)
		s.mu.Lock()
		s.quarantineLocked(man.BuildID)
		s.mu.Unlock()
		return fail(codeOf(err))
	}
	return &pending{slot: slot, oldSlot: oldSlot, boot: boot, p: p, old: old, man: man}, rep, nil
}

// probate runs the health check and the probation window for a worker that
// already carries the traffic, then commits it or rolls back to the old one.
func (s *Supervisor) probate(pend *pending, rep Report) (Report, error) {
	slot, oldSlot, boot, p, old, man := pend.slot, pend.oldSlot, pend.boot, pend.p, pend.old, pend.man
	fail := func(code string) (Report, error) {
		rep.Code = code
		return rep, errors.New(code)
	}
	cut := rep.Cutover
	healthStart := time.Now()
	err := s.cfg.Mux.WaitHealthy(slot, p.pid(), s.cfg.HealthTimeout)
	if err == nil {
		rep.HealthyMicros = time.Since(healthStart).Microseconds()
		// Probation: the old worker stays a warm standby for the whole watchdog
		// window, so a crash shortly after the first answer still rolls back.
		select {
		case <-p.exited:
			err = errors.New("SUPERVISOR_WORKER_DIED_IN_PROBATION")
		case <-s.ctx.Done():
			err = errShuttingDown
		case <-time.After(time.Until(healthStart.Add(s.cfg.HealthTimeout))):
		}
	}
	if err != nil && s.ctx.Err() != nil {
		// Shutting down: nothing to roll back to or quarantine; Shutdown stops the rest.
		s.discard(p)
		return fail(errShuttingDown.Error())
	}
	if err != nil {
		rbStart := time.Now()
		if old != nil {
			_, rbErr := s.cfg.Mux.Cutover(oldSlot, old.pid())
			if rbErr != nil {
				// The new worker would not quiesce (hung): the mux kept it active to
				// avoid two writers. Kill it, so the mux sees it gone, then activate
				// the old worker for real; otherwise traffic would wait forever.
				s.logf("supervisor: rollback cutover to %s failed (%v); killing the new worker and retrying", oldSlot, rbErr)
				s.stop(p, 0) // still in staging until discard below
				rbErr = s.cutoverUntil(oldSlot, old.pid(), 3*time.Second)
			}
			if rbErr == nil {
				rep.RolledBack = true
			} else {
				rep.RollbackError = codeOf(rbErr)
				s.logf("supervisor: rollback to %s failed: %v", oldSlot, rbErr)
			}
		}
		s.discard(p)
		rep.RollbackMicros = time.Since(rbStart).Microseconds()
		s.mu.Lock()
		s.quarantineLocked(man.BuildID)
		s.mu.Unlock()
		s.logf("supervisor: slot %s build %s unhealthy (%v); rolled back to %s", slot, man.BuildID, err, oldSlot)
		return fail(codeOf(err))
	}
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		s.discard(p)
		return fail(errShuttingDown.Error())
	}
	delete(s.staging, p)
	s.procs[slot] = p
	delete(s.procs, other(slot))
	s.state.Active, s.state.LastGood = slot, slot
	s.state.Builds[slot] = man.BuildID
	if man.RollbackIndex > s.state.Floor {
		s.state.Floor = man.RollbackIndex
	}
	err = s.saveLocked()
	s.mu.Unlock()
	if err != nil {
		s.logf("supervisor: cannot persist state: %v", err)
	}
	if old != nil {
		s.stop(old, 2*time.Second)
	}
	rep.OK = true
	kind := "deploy"
	if boot {
		kind = "boot"
	}
	s.logf("supervisor: %s slot %s build %s committed (ready %d µs, window %d µs)", kind, slot, man.BuildID, rep.ReadyMicros, cut.WindowMicros)
	return rep, nil
}

// cutoverUntil retries a cutover while the mux is still noticing a killed
// worker; it gives up at once if the target itself is gone.
func (s *Supervisor) cutoverUntil(slot string, pid int, within time.Duration) error {
	deadline := time.Now().Add(within)
	for {
		_, err := s.cfg.Mux.Cutover(slot, pid)
		if err == nil || codeOf(err) == "MUX_SLOT_NOT_ATTACHED" || time.Now().After(deadline) {
			return err
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func codeOf(err error) string {
	msg := err.Error()
	for i, c := range msg {
		if c == ':' || c == ' ' {
			return msg[:i]
		}
	}
	return msg
}

// Watch restarts the active worker if it dies (clients stay connected; the
// mux holds and replays their frames) until ctx ends. A restart is an
// operation like Deploy and never overlaps one.
func (s *Supervisor) Watch(ctx context.Context) {
	for {
		s.mu.Lock()
		p := s.procs[s.state.Active]
		s.mu.Unlock()
		if p == nil {
			select {
			case <-ctx.Done():
				return
			case <-s.ctx.Done():
				return
			case <-time.After(200 * time.Millisecond):
				continue
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-s.ctx.Done():
			return
		case <-p.exited:
		}
		s.opMu.Lock()
		s.mu.Lock()
		still := !s.closed && s.procs[p.slot] == p
		if still {
			delete(s.procs, p.slot)
		}
		s.mu.Unlock()
		if !still || ctx.Err() != nil {
			s.opMu.Unlock()
			continue
		}
		p.signalGroup(syscall.SIGKILL) // whatever the dead worker forked goes with it
		s.logf("supervisor: active worker slot %s exited; restarting", p.slot)
		var failed bool
		if _, err := s.activate(p.slot, true); err != nil {
			if _, err2 := s.activate(other(p.slot), true); err2 != nil {
				s.logf("supervisor: no worker could be restarted: %v / %v", err, err2)
				failed = true
			}
		}
		s.opMu.Unlock()
		if failed {
			select {
			case <-ctx.Done():
				return
			case <-s.ctx.Done():
				return
			case <-time.After(time.Second):
			}
		}
	}
}

// Shutdown stops every worker: committed ones and those still being started,
// cut over or on probation (an operation in progress sees the shutdown and
// gives up without touching the mux). Nothing can be launched after it.
func (s *Supervisor) Shutdown() {
	s.mu.Lock()
	s.closed = true
	s.cancel()
	type victim struct {
		p     *proc
		grace time.Duration
	}
	var all []victim
	for _, p := range s.procs {
		all = append(all, victim{p, 2 * time.Second})
	}
	for p := range s.staging {
		all = append(all, victim{p, 0})
	}
	s.procs = map[string]*proc{}
	s.staging = map[*proc]struct{}{}
	s.mu.Unlock()
	var wg sync.WaitGroup
	for _, v := range all {
		wg.Add(1)
		go func() {
			defer wg.Done()
			s.stop(v.p, v.grace)
		}()
	}
	wg.Wait()
	// A DeployAsync verdict sees the cancelled context at once and gives up;
	// wait for it so nothing logs or touches the mux after Shutdown returns.
	s.bg.Wait()
}

// PIDs lists running workers by slot (for tests and status).
func (s *Supervisor) PIDs() map[string]int {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]int{}
	for slot, p := range s.procs {
		out[slot] = p.pid()
	}
	return out
}

// request is one line on the supervisor's admin socket.
type request struct {
	Op   string `json:"op"` // deploy, deploy-status, status
	Slot string `json:"slot,omitempty"`
	// Async makes "deploy" answer once the cutover took effect (Report.Phase
	// "probation"); poll "deploy-status" for the verdict.
	Async bool `json:"async,omitempty"`
}

type response struct {
	OK         bool    `json:"ok"`
	Code       string  `json:"code,omitempty"`
	Report     *Report `json:"report,omitempty"`
	State      *State  `json:"state,omitempty"`
	Deployment uint64  `json:"deployment,omitempty"`
}

// ServeAdmin answers deploy/status requests on a root-only Unix socket.
func (s *Supervisor) ServeAdmin(ctx context.Context, l *net.UnixListener) error {
	stop := context.AfterFunc(ctx, func() { _ = l.Close() })
	defer stop()
	for {
		c, err := l.AcceptUnix()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		go func() {
			defer c.Close()
			ctl := wire.NewControl(c)
			var req request
			if ctl.Read(&req) != nil {
				return
			}
			var resp response
			switch req.Op {
			case "deploy":
				if req.Async {
					d, rep, err := s.DeployAsync(req.Slot)
					resp = response{OK: err == nil, Code: rep.Code, Report: &rep}
					if d != nil {
						resp.Deployment = d.ID
					}
					break
				}
				rep, err := s.Deploy(req.Slot)
				resp = response{OK: err == nil, Code: rep.Code, Report: &rep}
			case "deploy-status":
				d := s.LastDeployment()
				if d == nil {
					resp.Code = "SUPERVISOR_NO_DEPLOYMENT"
					break
				}
				rep := d.Report()
				resp = response{OK: true, Code: rep.Code, Report: &rep, Deployment: d.ID}
			case "status":
				st := s.Snapshot()
				resp = response{OK: true, State: &st}
			default:
				resp.Code = "SUPERVISOR_OP_INVALID"
			}
			_ = ctl.Write(resp)
		}()
	}
}

// Call sends one request to a running supervisor.
func Call(ctx context.Context, path, op, slot string) (json.RawMessage, error) {
	return CallWith(ctx, path, op, slot, false)
}

// CallWith is Call with the async flag ("deploy" answers at the cutover).
func CallWith(ctx context.Context, path, op, slot string, async bool) (json.RawMessage, error) {
	var d net.Dialer
	c, err := d.DialContext(ctx, "unix", path)
	if err != nil {
		return nil, err
	}
	defer c.Close()
	ctl := wire.NewControl(c.(*net.UnixConn))
	if err := ctl.Write(request{Op: op, Slot: slot, Async: async}); err != nil {
		return nil, err
	}
	var raw json.RawMessage
	if err := ctl.Read(&raw); err != nil {
		return nil, err
	}
	var resp response
	_ = json.Unmarshal(raw, &resp)
	if !resp.OK {
		return raw, errors.New(resp.Code)
	}
	return raw, nil
}

// SortedQuarantine is for display.
func (st State) SortedQuarantine() []string {
	q := append([]string(nil), st.Quarantine...)
	sort.Strings(q)
	return q
}
