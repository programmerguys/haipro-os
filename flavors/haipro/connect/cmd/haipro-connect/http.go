package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/client"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/daemon"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

type headerList []string

func (h *headerList) String() string { return strings.Join(*h, ", ") }
func (h *headerList) Set(v string) error {
	*h = append(*h, v)
	return nil
}

// httpCmd sends a single DPoP-authenticated HTTP request to a machine's http:// target.
func httpCmd(args []string) error {
	fs := flag.NewFlagSet("http", flag.ExitOnError)
	dir := dirFlag(fs)
	serverURL := fs.String("server", os.Getenv("HAIPRO_CONNECT_SERVER"), "control-plane URL ($HAIPRO_CONNECT_SERVER; default: config.json)")
	tokenFile := fs.String("account-token-file", os.Getenv("HAIPRO_CONNECT_ACCOUNT_TOKEN_FILE"), "owner-only account token file")
	keyFile := fs.String("client-key-file", os.Getenv("HAIPRO_CONNECT_CLIENT_KEY_FILE"), "P-256 client key")
	caFile := fs.String("ca-file", os.Getenv("HAIPRO_CONNECT_CA_FILE"), "PEM CA bundle")
	machine := fs.String("machine", os.Getenv("HAIPRO_CONNECT_MACHINE"), "machine ID or name (required)")
	target := fs.String("target", envOr("HAIPRO_CONNECT_TARGET", "haipro"), "http:// target name on that machine")
	method := fs.String("method", http.MethodGet, "HTTP method")
	rawPath := fs.String("path", "/", "request path and optional query (e.g. /glasses/status)")
	data := fs.String("data", "", "request body string, or @- to read stdin")
	tokenHeader := fs.String("visor-token-file", "", "optional file whose trimmed content is sent as X-Visor-Token")
	label := fs.String("label", "", "device label shown in the client-key list")
	var headers headerList
	fs.Var(&headers, "H", "extra header 'Key: Value' (repeatable)")
	_ = fs.Parse(args)
	if fs.NArg() != 0 {
		return fmt.Errorf("unexpected arguments: %v", fs.Args())
	}
	if *machine == "" {
		return errors.New("http needs -machine (ID or name)")
	}
	if !protocol.ValidTarget(*target) {
		return fmt.Errorf("target name %q must match [a-z0-9]{1,16}", *target)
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
		return errors.New("http needs -server (or $HAIPRO_CONNECT_SERVER, or a registered daemon in -dir)")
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
	key, _, err := crypto.LoadOrCreateClientKey(*keyFile)
	if err != nil {
		return fmt.Errorf("client key: %w", err)
	}
	httpClient, err := daemon.HTTPClient(*caFile, 0)
	if err != nil {
		return err
	}
	if *label == "" {
		host, _ := os.Hostname()
		*label = "haipro-connect http@" + host
	}
	extra := http.Header{}
	for _, raw := range headers {
		k, v, ok := strings.Cut(raw, ":")
		if !ok || strings.TrimSpace(k) == "" {
			return fmt.Errorf("invalid header %q (expected 'Key: Value')", raw)
		}
		extra.Add(strings.TrimSpace(k), strings.TrimSpace(v))
	}
	if *tokenHeader != "" {
		tok, err := daemon.ReadTokenFile(*tokenHeader)
		if err != nil {
			return fmt.Errorf("visor token: %w", err)
		}
		extra.Set("X-Visor-Token", tok)
	}
	var body []byte
	if *data == "@-" {
		body, err = io.ReadAll(io.LimitReader(os.Stdin, 16<<20))
		if err != nil {
			return err
		}
	} else if *data != "" {
		body = []byte(*data)
	}
	if len(body) > 0 && extra.Get("Content-Type") == "" {
		extra.Set("Content-Type", "application/json")
	}
	c := &client.Client{Server: origin, AccountToken: token, Key: key, HTTP: httpClient, DeviceLabel: *label}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	machineID, err := c.ResolveMachine(ctx, *machine)
	if err != nil {
		return err
	}
	resp, err := c.DoHTTP(ctx, machineID, *target, strings.ToUpper(*method), *rawPath, body, extra)
	if err != nil {
		return err
	}
	if len(resp.Body) > 0 {
		_, _ = os.Stdout.Write(resp.Body)
		if resp.Body[len(resp.Body)-1] != '\n' {
			fmt.Fprintln(os.Stdout)
		}
	}
	if resp.Status >= 400 {
		return fmt.Errorf("HTTP %d", resp.Status)
	}
	return nil
}
