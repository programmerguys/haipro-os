package worker

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/ring"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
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

func openFDs(t *testing.T) int {
	t.Helper()
	entries, err := os.ReadDir("/dev/fd")
	if err != nil {
		t.Skip("no /dev/fd")
	}
	return len(entries)
}

// fakeMux answers every worker hello with a welcome carrying the files make returns.
func fakeMux(t *testing.T, make func() []*os.File) string {
	t.Helper()
	dir, err := os.MkdirTemp("/tmp", "hw")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	path := filepath.Join(dir, "c.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = l.Close() })
	go func() {
		for {
			c, err := l.AcceptUnix()
			if err != nil {
				return
			}
			ctl := wire.NewControl(c)
			var hello wire.Hello
			if ctl.Read(&hello) == nil {
				files := make()
				_ = ctl.Write(wire.Welcome{OK: true, Bytes: 4096}, files...)
				for _, f := range files {
					_ = f.Close()
				}
			}
			// Keep the connection until the worker hangs up.
			go func() { _, _ = io.Copy(io.Discard, c); _ = c.Close() }()
		}
	}()
	return path
}

func bogusFile(t *testing.T) *os.File {
	f, err := os.CreateTemp(t.TempDir(), "bogus")
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.Write([]byte("not a ring"))
	return f
}

func goodRing(t *testing.T) *os.File {
	r, err := ring.Create("w", 4096)
	if err != nil {
		t.Fatal(err)
	}
	fd, err := syscall.Dup(int(r.File().Fd()))
	if err != nil {
		t.Fatal(err)
	}
	_ = r.Close()
	return os.NewFile(uintptr(fd), "ring")
}

// Red team P1-2: every failure path of Start closes the descriptors it was
// handed and unmaps what it mapped. Without a GC in between, a leaked
// *os.File keeps its descriptor open, so the process fd count shows it.
func TestStartFailuresLeakNoDescriptors(t *testing.T) {
	cases := map[string]struct {
		files   func() []*os.File
		prewarm func(*WriteGate) error
	}{
		"first ring corrupt":  {files: func() []*os.File { return []*os.File{bogusFile(t), goodRing(t)} }},
		"second ring corrupt": {files: func() []*os.File { return []*os.File{goodRing(t), bogusFile(t)} }},
		"prewarm fails": {files: func() []*os.File { return []*os.File{goodRing(t), goodRing(t)} },
			prewarm: func(*WriteGate) error { return errors.New("prewarm failed") }},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			path := fakeMux(t, tc.files)
			try := func() {
				ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
				defer cancel()
				w, err := Start(ctx, Options{ControlPath: path, Slot: "a", Prewarm: tc.prewarm})
				if err == nil {
					w.Close()
					t.Fatal("start must fail")
				}
			}
			try() // warm up lazily created runtime descriptors (kqueue, ...)
			time.Sleep(20 * time.Millisecond)
			before := openFDs(t)
			for i := 0; i < 20; i++ {
				try()
			}
			time.Sleep(50 * time.Millisecond) // let the fake mux close its side
			if after := openFDs(t); after > before {
				t.Fatalf("%d descriptors leaked over 20 failed starts", after-before)
			}
		})
	}
}
