// Command haipro-connect is the desktop side of HaiPro Connect: a daemon
// that keeps an outbound tunnel to your self-hosted relay and forwards
// verified phone requests to loopback services only.
//
//	haipro-connect keygen
//	haipro-connect register --server https://connect.example.com --account-token-file FILE
//	haipro-connect targets add haipro http://127.0.0.1:8787
//	haipro-connect targets add ssh tcp://127.0.0.1:2222
//	haipro-connect serve
//	haipro-connect status
//	haipro-connect proxy --machine pixel9 --target ssh   (ssh ProxyCommand)
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"sort"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/daemon"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/gate"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

const usage = `haipro-connect: HaiPro Connect desktop daemon and loopback gate

Commands:
  keygen                         create this machine's Ed25519 identity (0600)
  register                       enroll the identity with your control plane
  targets list|add|remove|check  manage the loopback target allowlist
  serve                          run the daemon (outbound tunnel + gate)
  status                         show daemon state (and server view with --account-token-file)
  proxy                          connect stdin/stdout (ssh ProxyCommand) or -listen 127.0.0.1:PORT
                                 to a machine's tcp:// target, e.g.
                                 ssh -o ProxyCommand="haipro-connect proxy -machine pixel9 -target ssh" root@pixel9
  http                           send a DPoP-authenticated HTTP request to a machine's http:// target

Every command takes -dir (default ~/.haipro-connect or $HAIPRO_CONNECT_DIR).
`

func main() {
	log.SetFlags(log.LstdFlags | log.Lmsgprefix)
	log.SetPrefix("haipro-connect: ")
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "keygen":
		err = keygen(os.Args[2:])
	case "register":
		err = register(os.Args[2:])
	case "targets", "target":
		err = targets(os.Args[2:])
	case "serve":
		err = serve(os.Args[2:])
	case "status":
		err = status(os.Args[2:])
	case "proxy", "dial":
		err = proxy(os.Args[2:])
	case "http":
		err = httpCmd(os.Args[2:])
	case "-h", "--help", "help":
		fmt.Print(usage)
	default:
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(1)
	}
}

func dirFlag(fs *flag.FlagSet) *string {
	def := os.Getenv("HAIPRO_CONNECT_DIR")
	if def == "" {
		def = daemon.DefaultDir()
	}
	return fs.String("dir", def, "daemon directory (0700)")
}

func ensureDir(dir string) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	return crypto.CheckPrivate(dir)
}

func printJSON(v any) error {
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	return enc.Encode(v)
}

func keygen(args []string) error {
	fs := flag.NewFlagSet("keygen", flag.ExitOnError)
	dir := dirFlag(fs)
	_ = fs.Parse(args)
	if err := ensureDir(*dir); err != nil {
		return err
	}
	path := filepath.Join(*dir, daemon.IdentityFile)
	id, err := crypto.GenerateIdentity()
	if err != nil {
		return err
	}
	if err := id.Save(path); err != nil {
		return fmt.Errorf("%w (an identity already exists; it is never overwritten)", err)
	}
	return printJSON(map[string]string{"identity": path, "publicKey": id.PublicKeyString(), "kid": id.KID})
}

func register(args []string) error {
	fs := flag.NewFlagSet("register", flag.ExitOnError)
	dir := dirFlag(fs)
	serverURL := fs.String("server", "", "control-plane URL, e.g. https://connect.example.com (required)")
	tokenFile := fs.String("account-token-file", "", "owner-only file with your account token (required)")
	host, _ := os.Hostname()
	name := fs.String("name", host, "machine name shown to the phone owner")
	caFile := fs.String("ca-file", "", "PEM CA bundle to trust instead of the system roots (self-signed servers)")
	_ = fs.Parse(args)
	if *serverURL == "" || *tokenFile == "" {
		return errors.New("register needs -server and -account-token-file")
	}
	id, err := crypto.LoadIdentity(filepath.Join(*dir, daemon.IdentityFile))
	if err != nil {
		return fmt.Errorf("load identity (run `haipro-connect keygen` first): %w", err)
	}
	token, err := daemon.ReadTokenFile(*tokenFile)
	if err != nil {
		return err
	}
	if *caFile != "" {
		abs, err := filepath.Abs(*caFile)
		if err != nil {
			return err
		}
		*caFile = abs
	}
	cfg, err := daemon.Register(*serverURL, token, *name, *caFile, id)
	if err != nil {
		return err
	}
	if err := daemon.SaveConfig(*dir, cfg); err != nil {
		return err
	}
	return printJSON(map[string]any{"machineId": cfg.MachineID, "name": cfg.MachineName, "server": cfg.Server, "tunnelOrigin": cfg.TunnelOrigin,
		"serverKeyId": cfg.ServerKey.KID})
}

func loadTargetsOrEmpty(path string) (map[string]string, error) {
	if _, err := os.Stat(path); errors.Is(err, os.ErrNotExist) {
		return map[string]string{}, nil
	}
	if err := crypto.CheckPrivate(path); err != nil {
		return nil, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f gate.TargetsFile
	if err := json.Unmarshal(data, &f); err != nil {
		return nil, err
	}
	if f.Targets == nil {
		f.Targets = map[string]string{}
	}
	return f.Targets, nil
}

func targets(args []string) error {
	if len(args) < 1 {
		return errors.New("targets list|add NAME URL|remove NAME|check (URL: http:// or tcp:// to 127.0.0.1 / [::1] with a port)")
	}
	fs := flag.NewFlagSet("targets "+args[0], flag.ExitOnError)
	dir := dirFlag(fs)
	_ = fs.Parse(args[1:])
	rest := fs.Args()
	if err := ensureDir(*dir); err != nil {
		return err
	}
	path := filepath.Join(*dir, daemon.TargetsFile)
	current, err := loadTargetsOrEmpty(path)
	if err != nil {
		return err
	}
	switch args[0] {
	case "list":
		return printJSON(gate.TargetsFile{Targets: current})
	case "add", "set":
		if len(rest) != 2 {
			return errors.New("targets add NAME http://127.0.0.1:PORT | tcp://127.0.0.1:PORT")
		}
		if !protocol.ValidTarget(rest[0]) {
			return fmt.Errorf("target name %q must match [a-z0-9]{1,16}", rest[0])
		}
		if _, err := gate.ValidateTargetURL(rest[1]); err != nil {
			return err
		}
		current[rest[0]] = rest[1]
		if err := gate.SaveTargets(path, current); err != nil {
			return err
		}
		fmt.Fprintln(os.Stderr, "saved; restart `haipro-connect serve` to advertise the change")
		return printJSON(gate.TargetsFile{Targets: current})
	case "remove", "rm":
		if len(rest) != 1 {
			return errors.New("targets remove NAME")
		}
		if _, ok := current[rest[0]]; !ok {
			return fmt.Errorf("no target %q", rest[0])
		}
		delete(current, rest[0])
		return gate.SaveTargets(path, current)
	case "check":
		checked, err := gate.ValidateTargets(current)
		if err != nil {
			return err
		}
		names := make([]string, 0, len(checked))
		for name := range checked {
			names = append(names, name)
		}
		sort.Strings(names)
		failed := 0
		for _, name := range names {
			conn, err := net.DialTimeout("tcp", checked[name].Addr, 2*time.Second)
			state := "listening"
			if err != nil {
				state, failed = "not listening", failed+1
			} else {
				conn.Close()
			}
			fmt.Printf("%-16s %-4s %-24s %s\n", name, checked[name].Kind, checked[name].Addr, state)
		}
		if len(names) == 0 {
			return errors.New("no targets; add one with `haipro-connect targets add haipro http://127.0.0.1:8787`")
		}
		if failed > 0 {
			return fmt.Errorf("%d target(s) not listening", failed)
		}
		return nil
	}
	return errors.New("targets list|add|remove|check")
}

func serve(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	dir := dirFlag(fs)
	backoffMax := fs.Duration("backoff-max", 60*time.Second, "longest reconnect delay")
	_ = fs.Parse(args)
	if err := crypto.CheckPrivate(*dir); err != nil {
		return fmt.Errorf("daemon dir: %w", err)
	}
	id, err := crypto.LoadIdentity(filepath.Join(*dir, daemon.IdentityFile))
	if err != nil {
		return fmt.Errorf("load identity: %w", err)
	}
	cfg, err := daemon.LoadConfig(*dir)
	if err != nil {
		return err
	}
	routes, err := gate.LoadTargets(filepath.Join(*dir, daemon.TargetsFile))
	if err != nil {
		return fmt.Errorf("targets: %w (add one with `haipro-connect targets add haipro http://127.0.0.1:8787`)", err)
	}
	if len(routes) == 0 {
		return errors.New("no targets configured")
	}
	serverKey, err := crypto.ParseEd25519(cfg.ServerKey.PublicKey)
	if err != nil {
		return err
	}
	g, err := gate.NewRoutes(cfg.MachineID, serverKey, routes)
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	d := &daemon.Daemon{Config: cfg, Identity: id, Gate: g, Dir: *dir, BackoffMax: *backoffMax}
	// SIGHUP rotates the tunnel make-before-break (network change, relay
	// upgrade, a new daemon build taking over): the old tunnel keeps serving
	// until the new one carries the traffic.
	hup := make(chan os.Signal, 1)
	signal.Notify(hup, syscall.SIGHUP)
	defer signal.Stop(hup)
	go func() {
		for {
			select {
			case <-ctx.Done():
				return
			case <-hup:
				rctx, cancel := context.WithTimeout(ctx, 30*time.Second)
				if err := d.Rotate(rctx); err != nil {
					log.Printf("tunnel rotation: %v", err)
				}
				cancel()
			}
		}
	}()
	log.Printf("machine %s -> %s, targets %v", cfg.MachineID, cfg.Server, g.Targets())
	return d.Run(ctx)
}

func status(args []string) error {
	fs := flag.NewFlagSet("status", flag.ExitOnError)
	dir := dirFlag(fs)
	tokenFile := fs.String("account-token-file", "", "also ask the control plane for its view of this machine")
	_ = fs.Parse(args)
	out := map[string]any{"dir": *dir}
	if id, err := crypto.LoadIdentity(filepath.Join(*dir, daemon.IdentityFile)); err == nil {
		out["publicKey"], out["kid"] = id.PublicKeyString(), id.KID
	} else {
		out["identityError"] = err.Error()
	}
	cfg, cfgErr := daemon.LoadConfig(*dir)
	if cfgErr == nil {
		out["machineId"], out["server"], out["tunnelOrigin"] = cfg.MachineID, cfg.Server, cfg.TunnelOrigin
	} else {
		out["configError"] = cfgErr.Error()
	}
	if routes, err := loadTargetsOrEmpty(filepath.Join(*dir, daemon.TargetsFile)); err == nil {
		out["targets"] = routes
	}
	if data, err := os.ReadFile(filepath.Join(*dir, daemon.StatusFile)); err == nil {
		var st daemon.Status
		if json.Unmarshal(data, &st) == nil {
			out["daemon"] = st
		}
	} else {
		out["daemon"] = map[string]string{"state": "never started"}
	}
	if *tokenFile != "" && cfgErr == nil {
		remote, err := machineFromServer(cfg, *tokenFile)
		if err != nil {
			out["serverError"] = err.Error()
		} else {
			out["serverView"] = remote
		}
	}
	return printJSON(out)
}

func machineFromServer(cfg *daemon.Config, tokenFile string) (any, error) {
	token, err := daemon.ReadTokenFile(tokenFile)
	if err != nil {
		return nil, err
	}
	client, err := daemon.HTTPClient(cfg.CAFile, 15*time.Second)
	if err != nil {
		return nil, err
	}
	req, _ := http.NewRequest(http.MethodGet, cfg.Server+protocol.PathMachines+"/"+cfg.MachineID, nil)
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("control plane answered %d: %s", resp.StatusCode, data)
	}
	var v any
	return v, json.Unmarshal(data, &v)
}
