package daemon

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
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
