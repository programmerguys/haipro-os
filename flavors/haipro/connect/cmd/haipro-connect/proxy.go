package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/client"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/daemon"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/tcpbridge"
)

// Default file names in the -dir directory used by `proxy`.
const (
	clientKeyFileName    = "client-key.json"
	accountTokenFileName = "account.token"
)

func envOr(name, def string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return def
}

// proxy bridges stdin/stdout (ssh ProxyCommand) or a local loopback port to
// a machine's tcp:// target.
func proxy(args []string) error {
	fs := flag.NewFlagSet("proxy", flag.ExitOnError)
	dir := dirFlag(fs)
	serverURL := fs.String("server", os.Getenv("HAIPRO_CONNECT_SERVER"), "control-plane URL ($HAIPRO_CONNECT_SERVER; default: the server in <dir>/config.json)")
	tokenFile := fs.String("account-token-file", os.Getenv("HAIPRO_CONNECT_ACCOUNT_TOKEN_FILE"), "owner-only account token file ($HAIPRO_CONNECT_ACCOUNT_TOKEN_FILE; default <dir>/"+accountTokenFileName+")")
	keyFile := fs.String("client-key-file", os.Getenv("HAIPRO_CONNECT_CLIENT_KEY_FILE"), "P-256 client key ($HAIPRO_CONNECT_CLIENT_KEY_FILE; default <dir>/"+clientKeyFileName+", created 0600 on first use)")
	caFile := fs.String("ca-file", os.Getenv("HAIPRO_CONNECT_CA_FILE"), "PEM CA bundle to trust instead of the system roots ($HAIPRO_CONNECT_CA_FILE)")
	machine := fs.String("machine", os.Getenv("HAIPRO_CONNECT_MACHINE"), "machine ID or name (required)")
	target := fs.String("target", envOr("HAIPRO_CONNECT_TARGET", "ssh"), "tcp:// target name on that machine")
	listen := fs.String("listen", "", "serve this local loopback address (e.g. 127.0.0.1:2222) instead of stdin/stdout")
	idle := fs.Duration("idle-timeout", 0, "close a connection idle this long (0: only the server and gate limits apply)")
	label := fs.String("label", "", "device label shown in the client-key list (default: haipro-connect proxy@<hostname>)")
	verbose := fs.Bool("v", false, "log connection events to stderr")
	_ = fs.Parse(args)
	if fs.NArg() != 0 {
		return fmt.Errorf("unexpected arguments: %v", fs.Args())
	}
	if *machine == "" {
		return errors.New("proxy needs -machine (ID or name)")
	}
	if !protocol.ValidTarget(*target) {
		return fmt.Errorf("target name %q must match [a-z0-9]{1,16}", *target)
	}
	if *listen != "" {
		host, _, err := net.SplitHostPort(*listen)
		if ip := net.ParseIP(host); err != nil || ip == nil || !ip.IsLoopback() {
			return fmt.Errorf("-listen must be a loopback address such as 127.0.0.1:2222, not %q", *listen)
		}
	}
	logf := func(format string, a ...any) {
		if *verbose {
			log.Printf(format, a...)
		}
	}
	if *serverURL == "" || *caFile == "" {
		if cfg, err := daemon.LoadConfig(*dir); err == nil {
			if *serverURL == "" {
				*serverURL = cfg.Server
				if *caFile == "" {
					*caFile = cfg.CAFile
				}
			}
		}
	}
	if *serverURL == "" {
		return errors.New("proxy needs -server (or $HAIPRO_CONNECT_SERVER, or a registered daemon in -dir)")
	}
	origin, err := protocol.NormalizeOrigin(*serverURL)
	if err != nil {
		return err
	}
	if *tokenFile == "" {
		*tokenFile = filepath.Join(*dir, accountTokenFileName)
	}
	token, err := daemon.ReadTokenFile(*tokenFile)
	if err != nil {
		return fmt.Errorf("account token: %w", err)
	}
	if *keyFile == "" {
		if err := ensureDir(*dir); err != nil {
			return err
		}
		*keyFile = filepath.Join(*dir, clientKeyFileName)
	}
	key, created, err := crypto.LoadOrCreateClientKey(*keyFile)
	if err != nil {
		return fmt.Errorf("client key: %w", err)
	}
	if created {
		fmt.Fprintf(os.Stderr, "haipro-connect: created client key %s\n", *keyFile)
	}
	httpClient, err := daemon.HTTPClient(*caFile, 0)
	if err != nil {
		return err
	}
	if *label == "" {
		host, _ := os.Hostname()
		*label = "haipro-connect proxy@" + host
	}
	c := &client.Client{Server: origin, AccountToken: token, Key: key, HTTP: httpClient, DeviceLabel: *label}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	machineID, err := c.ResolveMachine(ctx, *machine)
	if err != nil {
		return err
	}
	if *listen != "" {
		return listenAndForward(ctx, c, *listen, machineID, *target, *idle, logf)
	}
	ws, err := c.DialTCP(ctx, machineID, *target)
	if err != nil {
		return err
	}
	logf("connected to %s/%s", machineID, *target)
	done := make(chan error, 1)
	go func() {
		_, err := tcpbridge.Join(ws, stdio{}, tcpbridge.Options{Idle: *idle, AbortGrace: 500 * time.Millisecond})
		done <- err
	}()
	select {
	case err = <-done:
	case <-ctx.Done():
		_ = ws.Close()
		err = nil
	}
	logf("closed: %v", err)
	return err
}

// stdio is stdin/stdout as a half-closable stream: closing stdout tells the
// parent (ssh) that the remote side finished sending.
type stdio struct{}

func (stdio) Read(p []byte) (int, error)  { return os.Stdin.Read(p) }
func (stdio) Write(p []byte) (int, error) { return os.Stdout.Write(p) }
func (stdio) CloseWrite() error           { return os.Stdout.Close() }
func (stdio) Close() error {
	_ = os.Stdout.Close()
	return os.Stdin.Close()
}

// listenAndForward accepts on a loopback address and opens one tunnel per connection.
func listenAndForward(ctx context.Context, c *client.Client, addr, machineID, target string, idle time.Duration, logf func(string, ...any)) error {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}
	defer ln.Close()
	fmt.Fprintf(os.Stderr, "haipro-connect: forwarding %s -> %s/%s\n", ln.Addr(), machineID, target)
	stop := context.AfterFunc(ctx, func() { ln.Close() })
	defer stop()
	return serveListener(ctx, ln, func(ctx context.Context) (tcpbridge.HalfCloser, error) { return c.DialTCP(ctx, machineID, target) }, idle, logf)
}

// serveListener bridges every accepted connection to a freshly dialed remote stream.
func serveListener(ctx context.Context, ln net.Listener, dial func(context.Context) (tcpbridge.HalfCloser, error), idle time.Duration,
	logf func(string, ...any)) error {
	for {
		conn, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				time.Sleep(50 * time.Millisecond)
				continue
			}
			return err
		}
		local, ok := conn.(*net.TCPConn)
		if !ok {
			conn.Close()
			continue
		}
		go func() {
			remote, err := dial(ctx)
			if err != nil {
				log.Printf("tunnel for %s refused: %v", local.RemoteAddr(), err)
				local.Close()
				return
			}
			logf("%s connected", local.RemoteAddr())
			stats, err := tcpbridge.Join(local, remote, tcpbridge.Options{Idle: idle})
			logf("%s closed (%d bytes up, %d down): %v", local.RemoteAddr(), stats.AToB, stats.BToA, err)
		}()
	}
}
