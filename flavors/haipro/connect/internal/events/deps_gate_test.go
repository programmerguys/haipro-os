package events

import (
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

const modulePath = "github.com/programmerguys/haipro-os/flavors/haipro/connect"

func goTool(t *testing.T) string {
	t.Helper()
	if p := filepath.Join(runtime.GOROOT(), "bin", "go"); fileExists(p) {
		return p
	}
	p, err := exec.LookPath("go")
	if err != nil {
		t.Fatal("go tool not found; the daemon dependency gate cannot run")
	}
	return p
}

func fileExists(p string) bool { _, err := os.Stat(p); return err == nil }

func listDeps(t *testing.T, pkg string, env ...string) []string {
	t.Helper()
	cmd := exec.Command(goTool(t), "list", "-deps", pkg)
	cmd.Env = append(os.Environ(), env...)
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("go list -deps %s %v: %v\n%s", pkg, env, err, out)
	}
	return strings.Fields(string(out))
}

// TestDaemonNeverLinksSQLite is the D7 gate: the phone/desktop daemon must
// stay free of the event store and any SQLite driver, on every target it ships for.
func TestDaemonNeverLinksSQLite(t *testing.T) {
	targets := [][]string{
		nil, // host
		{"GOOS=linux", "GOARCH=arm64", "CGO_ENABLED=0"},
		{"GOOS=android", "GOARCH=arm64", "CGO_ENABLED=0"},
		{"GOOS=darwin", "GOARCH=arm64", "CGO_ENABLED=0"},
	}
	for _, env := range targets {
		deps := listDeps(t, modulePath+"/cmd/haipro-connect", env...)
		if len(deps) < 10 {
			t.Fatalf("%v: suspiciously short dependency list %v", env, deps)
		}
		for _, d := range deps {
			if strings.Contains(strings.ToLower(d), "sqlite") || d == modulePath+"/internal/events" {
				t.Errorf("%v: cmd/haipro-connect depends on %s", env, d)
			}
		}
	}
}

// TestDepsGateDetectsSQLite proves the gate's matcher would fire: this package
// itself must show the driver in its dependency list.
func TestDepsGateDetectsSQLite(t *testing.T) {
	for _, d := range listDeps(t, modulePath+"/internal/events") {
		if d == "modernc.org/sqlite" {
			return
		}
	}
	t.Fatal("modernc.org/sqlite missing from internal/events deps; the gate is not testing anything")
}
