// haipro-supervisor manages the A/B worker slots behind broker-mux.
//
//	haipro-supervisor keygen -out signing-key.json            # private key (0600) + trust file on stdout
//	haipro-supervisor sign -key signing-key.json -slot-dir /data/haipro/slots/b -build b-42 -rollback-index 42 -payload worker
//	haipro-supervisor run -trust /system_ext/etc/haipro/slot-trust.json -mux-control /data/haipro/run/broker-mux.sock
//	haipro-supervisor deploy -slot b                          # hot-swap with 3 s watchdog rollback
//	haipro-supervisor deploy -slot b -async                   # answer at the cutover; probation runs on
//	haipro-supervisor deploy-status                           # verdict of the last -async deploy
//	haipro-supervisor status
package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/mux"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/supervisor"
)

const defaultAdmin = "/data/haipro/run/haipro-supervisor.sock"

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: haipro-supervisor keygen|sign|run|deploy|deploy-status|status [flags]")
		os.Exit(2)
	}
	cmd, args := os.Args[1], os.Args[2:]
	var err error
	switch cmd {
	case "keygen":
		err = keygen(args)
	case "sign":
		err = sign(args)
	case "run":
		err = run(args)
	case "deploy", "deploy-status", "status":
		err = call(cmd, args)
	default:
		err = fmt.Errorf("unknown command %q", cmd)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "haipro-supervisor:", err)
		os.Exit(1)
	}
}

type keyFile struct {
	Schema     string `json:"schema"`
	KeyID      string `json:"keyId"`
	PrivateKey string `json:"privateKey"` // base64 seed
}

func keygen(args []string) error {
	fs := flag.NewFlagSet("keygen", flag.ExitOnError)
	out := fs.String("out", "", "where to write the private key (0600; never commit it)")
	_ = fs.Parse(args)
	if *out == "" {
		return fmt.Errorf("-out is required")
	}
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	raw, _ := json.MarshalIndent(keyFile{Schema: "haipro.slot-key/1", KeyID: supervisor.KeyID(pub), PrivateKey: base64.StdEncoding.EncodeToString(priv.Seed())}, "", "  ")
	if err := os.WriteFile(*out, append(raw, '\n'), 0o600); err != nil {
		return err
	}
	_, err = os.Stdout.Write(supervisor.TrustFor(pub))
	return err
}

func sign(args []string) error {
	fs := flag.NewFlagSet("sign", flag.ExitOnError)
	key := fs.String("key", "", "private key file from keygen")
	dir := fs.String("slot-dir", "", "slot directory holding the payload")
	build := fs.String("build", "", "build id")
	index := fs.Uint64("rollback-index", 0, "monotonic rollback index")
	payload := fs.String("payload", "worker", "payload file name inside the slot directory")
	_ = fs.Parse(args)
	raw, err := os.ReadFile(*key)
	if err != nil {
		return err
	}
	var k keyFile
	if err := json.Unmarshal(raw, &k); err != nil {
		return err
	}
	seed, err := base64.StdEncoding.DecodeString(k.PrivateKey)
	if err != nil || len(seed) != ed25519.SeedSize {
		return fmt.Errorf("invalid key file")
	}
	m, err := supervisor.Sign(*dir, ed25519.NewKeyFromSeed(seed), *build, *index, *payload, fs.Args())
	if err != nil {
		return err
	}
	out, _ := json.MarshalIndent(m, "", "  ")
	fmt.Println(string(out))
	return nil
}

func run(args []string) error {
	fs := flag.NewFlagSet("run", flag.ExitOnError)
	slots := fs.String("slots", "/data/haipro/slots", "slot root ({a,b})")
	state := fs.String("state", "/data/haipro/supervisor", "state directory")
	trust := fs.String("trust", "/system_ext/etc/haipro/slot-trust.json", "read-only trust file")
	muxControl := fs.String("mux-control", "/data/haipro/run/broker-mux.sock", "broker-mux control socket")
	admin := fs.String("admin", defaultAdmin, "supervisor admin socket (0600)")
	_ = fs.Parse(args)
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	var m *mux.Admin
	var err error
	for i := 0; i < 50; i++ {
		dctx, cancel := context.WithTimeout(ctx, time.Second)
		m, err = mux.DialAdmin(dctx, *muxControl)
		cancel()
		if err == nil {
			break
		}
		time.Sleep(200 * time.Millisecond)
	}
	if err != nil {
		return fmt.Errorf("broker-mux unreachable: %w", err)
	}
	sup, err := supervisor.New(supervisor.Config{SlotsDir: *slots, StateDir: *state, TrustFile: *trust, ControlPath: *muxControl, Mux: m})
	if err != nil {
		return err
	}
	defer sup.Shutdown()
	rep, err := sup.Boot()
	out, _ := json.Marshal(rep)
	log.Printf("haipro-supervisor: boot %s", out)
	if err != nil {
		return err
	}
	go sup.Watch(ctx)
	_ = os.MkdirAll(filepath.Dir(*admin), 0o700)
	_ = os.Remove(*admin)
	old := syscall.Umask(0o077)
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: *admin, Net: "unix"})
	syscall.Umask(old)
	if err != nil {
		return err
	}
	return sup.ServeAdmin(ctx, l)
}

func call(op string, args []string) error {
	fs := flag.NewFlagSet(op, flag.ExitOnError)
	admin := fs.String("admin", defaultAdmin, "supervisor admin socket")
	slot := fs.String("slot", "", "slot to deploy (a or b)")
	async := fs.Bool("async", false, "deploy: return once the cutover took effect; poll deploy-status for the verdict")
	_ = fs.Parse(args)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	raw, err := supervisor.CallWith(ctx, *admin, op, strings.TrimSpace(*slot), *async)
	if raw != nil {
		fmt.Println(string(raw))
	}
	return err
}
