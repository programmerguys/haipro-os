// Package echo is the reference slot worker used by tests, the local cutover
// benchmark and hotcut-echo-worker: it answers every client message with
// {slot, conn, seq, data} and greets every (re-announced) SSE connection.
package echo

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"strings"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/worker"
)

// Reply is what the echo worker sends back.
type Reply struct {
	Slot string `json:"slot"`
	Conn uint64 `json:"conn"`
	Seq  uint64 `json:"seq"`
	Data string `json:"data"`
}

// Faults inject failures (HOTCUT_FAULT, comma separated):
// exit-before-ready, fail-prewarm, refuse-activate, no-probe, exit-after-activate,
// slow-quiesce (3 s), crash-on-data, slow-activate (activation takes 600 ms),
// refuse-reactivate (accepts only its first activation), fail-quiesce (the
// quiesce commit fails), hang-on-data (the first message never returns, so the
// worker stops consuming its ring). One option is not a failure: fsync-quiesce
// makes the quiesce commit 64 KiB with fsync, like a real store releasing its writes.
type Faults map[string]bool

// ParseFaults reads a fault list.
func ParseFaults(s string) Faults {
	f := Faults{}
	for _, part := range strings.Split(s, ",") {
		if part = strings.TrimSpace(part); part != "" {
			f[part] = true
		}
	}
	return f
}

// Options builds the echo worker's options.
func Options(slot string, faults Faults) worker.Options {
	opts := worker.Options{Slot: slot, Build: "echo-" + slot}
	opts.Healthy = func() bool { return !faults["no-probe"] }
	opts.Prewarm = func(g *worker.WriteGate) error {
		if faults["exit-before-ready"] {
			os.Exit(3)
		}
		if faults["fail-prewarm"] {
			return errors.New("prewarm failed")
		}
		// A standby must not be able to write.
		if _, err := g.Begin(); !errors.Is(err, worker.ErrStandby) {
			return errors.New("gate open during standby")
		}
		for _, path := range strings.Split(os.Getenv("HOTCUT_WARM_FILES"), ":") {
			if path != "" {
				_, _ = worker.WarmFile(path)
			}
		}
		return nil
	}
	activations := 0
	opts.OnActivate = func() error {
		activations++
		if faults["refuse-activate"] || faults["refuse-reactivate"] && activations > 1 {
			return errors.New("refused")
		}
		if faults["slow-activate"] {
			time.Sleep(600 * time.Millisecond)
		}
		if faults["exit-after-activate"] {
			go func() { time.Sleep(50 * time.Millisecond); os.Exit(4) }()
		}
		return nil
	}
	opts.OnQuiesce = func() error {
		if faults["slow-quiesce"] {
			time.Sleep(3 * time.Second)
		}
		if faults["fail-quiesce"] {
			return errors.New("commit failed")
		}
		if faults["fsync-quiesce"] {
			return commit()
		}
		return nil
	}
	return opts
}

// Attach wires the data callbacks to a started worker's sender.
func Attach(opts worker.Options, slot string, faults Faults, send func(conn uint64, payload []byte, end bool) error,
	gate func() *worker.WriteGate) worker.Options {
	opts.OnOpen = func(conn uint64, meta []byte, replay bool) {
		var m wire.ConnMeta
		if json.Unmarshal(meta, &m) == nil && m.Kind == "sse" {
			b, _ := json.Marshal(Reply{Slot: slot, Conn: conn, Data: "hello"})
			_ = send(conn, b, false)
		}
	}
	opts.OnData = func(c *worker.Call) {
		if faults["crash-on-data"] {
			os.Exit(5)
		}
		if faults["hang-on-data"] {
			time.Sleep(time.Minute) // stops consuming: the request ring fills up behind us
		}
		// Every message is a tiny write transaction: it must be admitted.
		end, err := gate().Begin()
		if err != nil {
			b, _ := json.Marshal(Reply{Slot: slot, Conn: c.Conn, Seq: c.Seq, Data: "ERR:" + err.Error()})
			_ = c.Send(b, false)
			return
		}
		b, _ := json.Marshal(Reply{Slot: slot, Conn: c.Conn, Seq: c.Seq, Data: string(c.Payload)})
		end()
		_ = c.Send(b, false)
	}
	return opts
}

// Start runs the echo worker against a mux control socket and returns it as a
// warm standby; call Serve on it.
func Start(ctx context.Context, controlPath, slot string, faults Faults, notify *os.File) (*worker.Worker, error) {
	var w *worker.Worker
	opts := Attach(Options(slot, faults), slot, faults,
		func(conn uint64, payload []byte, end bool) error { return w.SendTo(conn, payload, end) },
		func() *worker.WriteGate { return w.Gate })
	opts.ControlPath, opts.Notify = controlPath, notify
	var err error
	w, err = worker.Start(ctx, opts)
	return w, err
}

var commitBuf = make([]byte, 64<<10)

// commit appends 64 KiB to a scratch journal and fsyncs it.
func commit() error {
	f, err := os.CreateTemp("", "hotcut-commit-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if _, err := f.Write(commitBuf); err != nil {
		return err
	}
	return f.Sync()
}
