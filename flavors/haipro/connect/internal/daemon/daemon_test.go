package daemon

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/gate"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

func TestBackoffWhileServerIsDown(t *testing.T) {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	addr := ln.Addr().String()
	ln.Close() // Nobody listens: every dial fails.
	id, _ := crypto.GenerateIdentity()
	server, _ := crypto.GenerateIdentity()
	g, _ := gate.New("m_1", server.Public, map[string]string{"haipro": "127.0.0.1:8787"})
	dir := t.TempDir()
	d := &Daemon{Config: &Config{Server: "https://" + addr, MachineID: "m_1", ServerKey: protocol.ServerKey{KID: server.KID, PublicKey: server.PublicKeyString()}},
		Identity: id, Gate: g, Dir: dir, BackoffMin: 10 * time.Millisecond, BackoffMax: 40 * time.Millisecond, Logf: t.Logf}
	ctx, cancel := context.WithTimeout(context.Background(), 400*time.Millisecond)
	defer cancel()
	if err := d.Run(ctx); err != nil {
		t.Fatalf("Run returns nil when stopped: %v", err)
	}
	st := d.Snapshot()
	if st.State != "stopped" || st.Attempts < 4 || st.LastError == "" {
		t.Fatalf("status %+v", st)
	}
	data, err := os.ReadFile(filepath.Join(dir, StatusFile))
	var onDisk Status
	if err != nil || json.Unmarshal(data, &onDisk) != nil || onDisk.State != "stopped" || onDisk.Targets[0] != "haipro" {
		t.Fatalf("status file %s %v", data, err)
	}
}

func TestConfigFiles(t *testing.T) {
	dir := t.TempDir()
	if _, err := LoadConfig(dir); err == nil {
		t.Fatal("missing config must explain how to register")
	}
	server, _ := crypto.GenerateIdentity()
	c := &Config{Server: "https://connect.example.com", MachineID: "m_1", ServerKey: protocol.ServerKey{KID: server.KID, PublicKey: server.PublicKeyString()}}
	if err := SaveConfig(dir, c); err != nil {
		t.Fatal(err)
	}
	got, err := LoadConfig(dir)
	if err != nil || got.MachineID != "m_1" {
		t.Fatal(err)
	}
	_ = os.Chmod(filepath.Join(dir, ConfigFile), 0o640)
	if _, err := LoadConfig(dir); err == nil {
		t.Fatal("loose config accepted")
	}
	tok := filepath.Join(dir, "token")
	_ = os.WriteFile(tok, []byte("hpc_abc\n"), 0o600)
	if v, err := ReadTokenFile(tok); err != nil || v != "hpc_abc" {
		t.Fatal("token file")
	}
	_ = os.Chmod(tok, 0o644)
	if _, err := ReadTokenFile(tok); err == nil {
		t.Fatal("loose token file accepted")
	}
}

func TestDNSOverride(t *testing.T) {
	got, err := ParseDNSServers(" 192.0.2.53, [2001:db8::53]:5353 ,198.51.100.53:53")
	if err != nil || strings.Join(got, ",") != "192.0.2.53:53,[2001:db8::53]:5353,198.51.100.53:53" {
		t.Fatalf("%v %v", got, err)
	}
	for _, bad := range []string{"", ",", "dns.example.com", "192.0.2.53:0", "192.0.2.53:x"} {
		if _, err := ParseDNSServers(bad); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
	// With the override set, lookups go to the configured server, not the system one.
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	t.Setenv(DNSEnv, pc.LocalAddr().String())
	res, err := resolver()
	if err != nil || res == nil {
		t.Fatalf("resolver: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	go func() { _, _ = res.LookupHost(ctx, "relay.invalid") }()
	_ = pc.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := pc.ReadFrom(make([]byte, 512)); err != nil {
		t.Fatalf("no query reached the configured DNS server: %v", err)
	}
	t.Setenv(DNSEnv, "not-an-ip")
	if _, err := HTTPClient("", 0); err == nil {
		t.Fatal("invalid override accepted")
	}
}

// Red team P1-5: the tunnel epoch never goes backwards, not across a restart
// with the wall clock stepped back (it is persisted in Dir), and it is never
// 0 (a pre-1970 clock would otherwise read as a legacy daemon).
func TestTunnelEpochSurvivesRestartAndClockStepBack(t *testing.T) {
	dir := t.TempDir()
	base := time.Unix(1_800_000_000, 0)
	d1 := &Daemon{Dir: dir, now: func() time.Time { return base }, Logf: t.Logf}
	e1 := d1.nextEpoch()
	if e1 != uint64(base.UnixNano()) || d1.nextEpoch() != e1+1 {
		t.Fatalf("first daemon: %d", e1)
	}
	// Restart with the clock an hour behind (NTP step, RTC drift).
	d2 := &Daemon{Dir: dir, now: func() time.Time { return base.Add(-time.Hour) }, Logf: t.Logf}
	if e2 := d2.nextEpoch(); e2 != e1+2 {
		t.Fatalf("after a restart with the clock stepped back: %d, want %d", e2, e1+2)
	}
	// No state directory: monotonic in memory, and never 0 even before 1970.
	d3 := &Daemon{now: func() time.Time { return time.Unix(0, -5) }, Logf: t.Logf}
	if a, b := d3.nextEpoch(), d3.nextEpoch(); a == 0 || b <= a {
		t.Fatalf("pre-1970 clock: %d then %d", a, b)
	}
	d4 := &Daemon{now: func() time.Time { return time.Unix(0, 0) }, Logf: t.Logf}
	if e := d4.nextEpoch(); e == 0 {
		t.Fatal("epoch 0 is the legacy marker and must never be sent")
	}
}

// Red team P2: Rotate on a daemon without a live tunnel answers at once
// instead of blocking until the caller's deadline.
func TestRotateWithoutTunnelFailsFast(t *testing.T) {
	d := &Daemon{Logf: t.Logf}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	started := time.Now()
	if err := d.Rotate(ctx); err != ErrNotConnected {
		t.Fatalf("want ErrNotConnected, got %v", err)
	}
	if took := time.Since(started); took > 200*time.Millisecond {
		t.Fatalf("Rotate blocked for %s", took)
	}
}
