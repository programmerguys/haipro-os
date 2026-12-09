package worker

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestWriteGateRefusesStandbyAndDrainsOnClose(t *testing.T) {
	g := NewWriteGate()
	if _, err := g.Begin(); !errors.Is(err, ErrStandby) {
		t.Fatalf("standby must refuse writes, got %v", err)
	}
	g.openWith("tok")
	if !g.Active() || g.Token() != "tok" {
		t.Fatal("gate should be open with the token")
	}
	end, err := g.Begin()
	if err != nil {
		t.Fatal(err)
	}
	closed := make(chan struct{})
	go func() { g.close(); close(closed) }()
	select {
	case <-closed:
		t.Fatal("close must wait for the open write transaction")
	case <-time.After(50 * time.Millisecond):
	}
	if _, err := g.Begin(); !errors.Is(err, ErrStandby) {
		t.Fatal("no new write may start while quiescing")
	}
	end()
	end() // idempotent
	select {
	case <-closed:
	case <-time.After(time.Second):
		t.Fatal("close did not return after the write ended")
	}
	if g.Active() || g.Token() != "" {
		t.Fatal("gate must be back in standby")
	}
}

func TestWarmFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "hot.db")
	if err := os.WriteFile(path, make([]byte, 3<<20), 0o600); err != nil {
		t.Fatal(err)
	}
	n, err := WarmFile(path)
	if err != nil || n != 3<<20 {
		t.Fatalf("warm %d %v", n, err)
	}
	if _, err := WarmFile(filepath.Join(t.TempDir(), "missing")); err == nil {
		t.Fatal("missing file must fail")
	}
}

func TestFromEnv(t *testing.T) {
	t.Setenv(EnvControl, "/run/x.sock")
	t.Setenv(EnvSlot, "b")
	t.Setenv(EnvBuild, "b-1")
	t.Setenv(EnvNotifyFD, "1") // stdout is never taken as the notification descriptor
	o := FromEnv(Options{})
	if o.ControlPath != "/run/x.sock" || o.Slot != "b" || o.Build != "b-1" || o.Notify != nil {
		t.Fatalf("%+v", o)
	}
}
