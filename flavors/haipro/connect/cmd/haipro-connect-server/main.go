// Command haipro-connect-server is the self-hosted HaiPro Connect control
// plane and relay in one binary. State lives in one owner-only directory; no
// cloud service is involved.
//
//	haipro-connect-server serve   --state-dir DIR --public-url https://connect.example.com [...]
//	haipro-connect-server account create --state-dir DIR --name NAME [--token-file FILE]
//	haipro-connect-server account list|revoke ID
//	haipro-connect-server machines list|revoke ID
//	haipro-connect-server client-keys list|revoke ID
package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/server"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/store"
)

const usage = `haipro-connect-server: self-hosted HaiPro Connect control plane + relay

Commands:
  serve                     run the control plane and relay
  account create|list|revoke  manage owner accounts (bearer tokens)
  machines list|revoke      manage registered desktops
  client-keys list|revoke   manage registered phone device keys
  version

Run "haipro-connect-server <command> -h" for flags.
`

func main() {
	log.SetFlags(log.LstdFlags | log.Lmsgprefix)
	log.SetPrefix("haipro-connect-server: ")
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "serve":
		err = serve(os.Args[2:])
	case "account", "accounts":
		err = account(os.Args[2:])
	case "machines", "machine":
		err = machines(os.Args[2:])
	case "client-keys", "client-key":
		err = clientKeys(os.Args[2:])
	case "version":
		fmt.Println(server.Version)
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

func defaultStateDir() string {
	if v := os.Getenv("HAIPRO_CONNECT_STATE_DIR"); v != "" {
		return v
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".haipro-connect-server")
}

func serve(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	stateDir := fs.String("state-dir", defaultStateDir(), "state directory (0700)")
	publicURL := fs.String("public-url", "", "control-plane origin phones and daemons use, e.g. https://connect.example.com (required)")
	tunnelOrigin := fs.String("tunnel-origin", "", "relay origin returned to phones (default: the public URL)")
	listen := fs.String("listen", ":8443", "listen address (control plane, and relay unless -relay-listen is set)")
	relayListen := fs.String("relay-listen", "", "optional separate listen address for the relay origin")
	certFile := fs.String("tls-cert", "", "TLS certificate (PEM)")
	keyFile := fs.String("tls-key", "", "TLS private key (PEM)")
	selfSigned := fs.Bool("tls-self-signed", false, "development only: create and use a self-signed certificate in the state dir")
	tlsHosts := fs.String("tls-host", "", "comma-separated extra hostnames/IPs for -tls-self-signed")
	plain := fs.Bool("plain-http", false, "serve plain HTTP behind a TLS-terminating reverse proxy (public URLs stay https)")
	sessionTTL := fs.Duration("session-ttl", 15*time.Minute, "machine session lifetime (30s..1h)")
	tcpIdle := fs.Duration("tcp-idle-timeout", 30*time.Minute, "close a raw TCP connection (haipro-connect proxy) idle this long")
	trustXFF := fs.Bool("trust-forwarded-for", false, "key rate limits by X-Forwarded-For (only behind a trusted proxy)")
	_ = fs.Parse(args)
	if *publicURL == "" {
		return errors.New("-public-url is required")
	}
	if err := os.MkdirAll(*stateDir, 0o700); err != nil {
		return err
	}
	if err := crypto.CheckPrivate(*stateDir); err != nil {
		return fmt.Errorf("state dir must be 0700: %w", err)
	}
	srv, err := server.New(server.Config{StateDir: *stateDir, PublicURL: *publicURL, TunnelOrigin: *tunnelOrigin, SessionTTL: *sessionTTL, TrustForwardedFor: *trustXFF,
		TCPIdleTimeout: *tcpIdle})
	if err != nil {
		return err
	}
	defer srv.Close()
	switch {
	case *plain && (*certFile != "" || *selfSigned):
		return errors.New("-plain-http excludes TLS flags")
	case *selfSigned:
		var hosts []string
		if *tlsHosts != "" {
			hosts = strings.Split(*tlsHosts, ",")
		}
		if *certFile, *keyFile, err = server.SelfSignedCert(*stateDir, hosts); err != nil {
			return err
		}
		log.Printf("development certificate: %s (trust it on clients with --ca-file)", *certFile)
	case !*plain && (*certFile == "" || *keyFile == ""):
		return errors.New("give -tls-cert and -tls-key, -tls-self-signed, or -plain-http behind a TLS proxy")
	}
	var tlsCfg *tls.Config
	if !*plain {
		cert, err := tls.LoadX509KeyPair(*certFile, *keyFile)
		if err != nil {
			return err
		}
		tlsCfg = &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{cert}}
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	servers := []*http.Server{}
	start := func(addr string, h http.Handler, name string) error {
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			return err
		}
		if tlsCfg != nil {
			ln = tls.NewListener(ln, tlsCfg)
		}
		hs := &http.Server{Handler: h, ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 120 * time.Second, MaxHeaderBytes: 64 << 10}
		servers = append(servers, hs)
		log.Printf("%s listening on %s", name, ln.Addr())
		go func() {
			if err := hs.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
				log.Printf("%s: %v", name, err)
				stop()
			}
		}()
		return nil
	}
	if *relayListen != "" {
		if err := start(*listen, srv.ControlHandler(), "control plane"); err != nil {
			return err
		}
		if err := start(*relayListen, srv.RelayHandler(), "relay"); err != nil {
			return err
		}
	} else if err := start(*listen, srv.Handler(), "control plane + relay"); err != nil {
		return err
	}
	log.Printf("public URL %s, tunnel origin %s", srv.PublicURL(), srv.TunnelOrigin())
	<-ctx.Done()
	log.Printf("shutting down")
	srv.Close()
	shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for _, hs := range servers {
		_ = hs.Shutdown(shutdown)
	}
	return nil
}

func openStore(fs *flag.FlagSet, args []string) (*store.Store, []string, error) {
	stateDir := fs.String("state-dir", defaultStateDir(), "state directory")
	_ = fs.Parse(args)
	if err := os.MkdirAll(*stateDir, 0o700); err != nil {
		return nil, nil, err
	}
	st, err := store.Open(filepath.Join(*stateDir, "state.json"))
	return st, fs.Args(), err
}

func printJSON(v any) error {
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	return enc.Encode(v)
}

func account(args []string) error {
	if len(args) < 1 {
		return errors.New("account create|list|revoke")
	}
	fs := flag.NewFlagSet("account "+args[0], flag.ExitOnError)
	switch args[0] {
	case "create":
		name := fs.String("name", "owner", "account name")
		tokenFile := fs.String("token-file", "", "write the bearer token to this new file (0600) instead of stdout")
		st, _, err := openStore(fs, args[1:])
		if err != nil {
			return err
		}
		acct, token, err := st.CreateAccount(*name)
		if err != nil {
			return err
		}
		if *tokenFile != "" {
			if _, err := os.Stat(*tokenFile); err == nil {
				return fmt.Errorf("%s exists; refusing to overwrite", *tokenFile)
			}
			if err := crypto.WriteFileAtomic(*tokenFile, []byte(token+"\n")); err != nil {
				return err
			}
			fmt.Fprintf(os.Stderr, "account %s created; token written to %s (0600)\n", acct.ID, *tokenFile)
			return printJSON(map[string]any{"id": acct.ID, "name": acct.Name, "tokenFile": *tokenFile})
		}
		fmt.Fprintf(os.Stderr, "account %s created; the token below is shown once\n", acct.ID)
		return printJSON(map[string]any{"id": acct.ID, "name": acct.Name, "token": token})
	case "list":
		st, _, err := openStore(fs, args[1:])
		if err != nil {
			return err
		}
		return printJSON(st.Accounts())
	case "revoke":
		st, rest, err := openStore(fs, args[1:])
		if err != nil {
			return err
		}
		if len(rest) != 1 {
			return errors.New("account revoke [-state-dir DIR] ID")
		}
		return st.RevokeAccount(rest[0])
	}
	return errors.New("account create|list|revoke")
}

func machines(args []string) error {
	if len(args) < 1 {
		return errors.New("machines list|revoke")
	}
	fs := flag.NewFlagSet("machines "+args[0], flag.ExitOnError)
	st, rest, err := openStore(fs, args[1:])
	if err != nil {
		return err
	}
	switch args[0] {
	case "list":
		return printJSON(st.Machines(""))
	case "revoke":
		if len(rest) != 1 {
			return errors.New("machines revoke [-state-dir DIR] ID")
		}
		// A running server notices the change on the next request and refuses the tunnel and its sessions.
		return st.RevokeMachine("", rest[0])
	}
	return errors.New("machines list|revoke")
}

func clientKeys(args []string) error {
	if len(args) < 1 {
		return errors.New("client-keys list|revoke")
	}
	fs := flag.NewFlagSet("client-keys "+args[0], flag.ExitOnError)
	st, rest, err := openStore(fs, args[1:])
	if err != nil {
		return err
	}
	switch args[0] {
	case "list":
		return printJSON(st.ClientKeys(""))
	case "revoke":
		if len(rest) != 1 {
			return errors.New("client-keys revoke [-state-dir DIR] ID")
		}
		return st.RevokeClientKey("", rest[0])
	}
	return errors.New("client-keys list|revoke")
}
