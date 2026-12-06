// Package gate is the desktop's loopback gate: the only path from a relayed
// phone request to a local service.
//
// It enforces three boundaries before any byte reaches a local port:
//
//  1. Target allowlist. Only targets named in the owner's targets file exist,
//     and each maps to an http:// URL whose host is the literal 127.0.0.1 or
//     ::1 (no hostnames, so DNS can never point a target elsewhere). The
//     dialer re-checks that every connection goes to a loopback address.
//  2. End-to-end proof check. The session token (EdDSA, pinned server key)
//     and the phone's DPoP proof are verified again here, so a relay cannot
//     replay a request, move it to another path or method, or aim it at
//     another machine or target.
//  3. Header hygiene. Authorization, DPoP, cookies and hop-by-hop headers are
//     removed; the HaiPro HMAC headers pass through untouched so the bridge's
//     own signature check stays end to end.
package gate

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// TargetsFile is the owner's target map: {"targets": {"haipro": "http://127.0.0.1:8787"}}.
type TargetsFile struct {
	Targets map[string]string `json:"targets"`
}

// ValidateTargetURL accepts only http://127.0.0.1:port or http://[::1]:port
// with no credentials, path, query or fragment, and returns its host:port.
func ValidateTargetURL(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return "", fmt.Errorf("target URL invalid: %w", err)
	}
	if u.Scheme != "http" {
		return "", errors.New("target URL must be http:// (the gate only talks to loopback)")
	}
	if u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") || u.Opaque != "" {
		return "", errors.New("target URL must be scheme://host:port only")
	}
	host := u.Hostname()
	ip := net.ParseIP(host)
	if ip == nil || !(ip.Equal(net.IPv4(127, 0, 0, 1)) || ip.Equal(net.IPv6loopback)) {
		return "", fmt.Errorf("target host must be the literal 127.0.0.1 or ::1, not %q", host)
	}
	port := u.Port()
	if port == "" {
		return "", errors.New("target URL needs an explicit port")
	}
	return net.JoinHostPort(ip.String(), port), nil
}

// LoadTargets reads and validates a targets file (must be owner-only).
func LoadTargets(path string) (map[string]string, error) {
	if err := crypto.CheckPrivate(path); err != nil {
		return nil, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f TargetsFile
	if err := json.Unmarshal(data, &f); err != nil {
		return nil, fmt.Errorf("targets file invalid: %w", err)
	}
	return ValidateTargets(f.Targets)
}

// ValidateTargets checks every name and URL and returns name -> host:port.
func ValidateTargets(in map[string]string) (map[string]string, error) {
	out := map[string]string{}
	for name, raw := range in {
		if !protocol.ValidTarget(name) {
			return nil, fmt.Errorf("target name %q must match [a-z0-9]{1,16}", name)
		}
		addr, err := ValidateTargetURL(raw)
		if err != nil {
			return nil, fmt.Errorf("target %q: %w", name, err)
		}
		out[name] = addr
	}
	return out, nil
}

// SaveTargets writes a targets file atomically (0600).
func SaveTargets(path string, targets map[string]string) error {
	if _, err := ValidateTargets(targets); err != nil {
		return err
	}
	data, err := json.MarshalIndent(TargetsFile{Targets: targets}, "", "  ")
	if err != nil {
		return err
	}
	return crypto.WriteFileAtomic(path, append(data, '\n'))
}

// Gate forwards verified requests to loopback targets.
type Gate struct {
	MachineID string
	ServerKey ed25519.PublicKey
	// Skew is the DPoP iat window here (default 120 s: the relay already enforced 60 s).
	Skew time.Duration
	// ResponseHeaderTimeout bounds the wait for a local answer (default 60 s).
	ResponseHeaderTimeout time.Duration
	Now                   func() time.Time

	mu       sync.RWMutex
	targets  map[string]string
	verifier *crypto.Verifier
	client   *http.Client
}

// New builds a gate for a validated target map.
func New(machineID string, serverKey ed25519.PublicKey, targets map[string]string) (*Gate, error) {
	checked := map[string]string{}
	for name, addr := range targets {
		host, _, err := net.SplitHostPort(addr)
		ip := net.ParseIP(host)
		if err != nil || !protocol.ValidTarget(name) || ip == nil || !ip.IsLoopback() {
			return nil, fmt.Errorf("target %q is not a loopback address", name)
		}
		checked[name] = addr
	}
	g := &Gate{MachineID: machineID, ServerKey: serverKey, Skew: 2 * crypto.DefaultSkew, ResponseHeaderTimeout: 60 * time.Second, Now: time.Now, targets: checked}
	g.verifier = &crypto.Verifier{Skew: g.Skew, Replay: crypto.NewReplayCache(100_000), Now: g.now}
	dialer := &net.Dialer{Timeout: 5 * time.Second}
	transport := &http.Transport{
		Proxy: nil, // Never route loopback traffic through an environment proxy.
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, _, err := net.SplitHostPort(addr)
			if ip := net.ParseIP(host); err != nil || ip == nil || !ip.IsLoopback() {
				return nil, fmt.Errorf("gate: refusing non-loopback address %q", addr)
			}
			conn, err := dialer.DialContext(ctx, network, addr)
			if err != nil {
				return nil, err
			}
			if remote, ok := conn.RemoteAddr().(*net.TCPAddr); !ok || !remote.IP.IsLoopback() {
				conn.Close()
				return nil, fmt.Errorf("gate: connection left loopback")
			}
			return conn, nil
		},
		MaxIdleConnsPerHost:   8,
		IdleConnTimeout:       30 * time.Second,
		DisableCompression:    true,
		ResponseHeaderTimeout: g.ResponseHeaderTimeout,
	}
	g.client = &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	return g, nil
}

func (g *Gate) now() time.Time {
	if g.Now != nil {
		return g.Now()
	}
	return time.Now()
}

// Targets lists the served target names.
func (g *Gate) Targets() []string {
	g.mu.RLock()
	defer g.mu.RUnlock()
	names := make([]string, 0, len(g.targets))
	for name := range g.targets {
		names = append(names, name)
	}
	sort.Strings(names)
	return names
}

// Verify re-checks the session token and DPoP proof carried by a relayed request.
func (g *Gate) Verify(req *protocol.StreamRequest) error {
	token, ok := protocol.DPoPToken(req.Header)
	if !ok {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "no session token at the gate")
	}
	claims, err := crypto.VerifySession(g.ServerKey, token, "", g.now())
	if err != nil {
		return err
	}
	if claims.Subject != g.MachineID {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "session is for another machine")
	}
	if claims.Target != req.Target {
		return protocol.Errorf(http.StatusForbidden, protocol.CodeForbiddenTarget, "session is for another target")
	}
	if !strings.HasPrefix(req.RequestURI, "/") || strings.HasPrefix(req.RequestURI, "//") || strings.HasPrefix(req.RequestURI, protocol.ReservedRelayPrefix) {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "path refused")
	}
	if _, err := g.verifier.Verify(req.Header.Get("DPoP"), crypto.Expect{Method: req.Method, HTU: claims.Audience + crypto.RawPath(req.RequestURI),
		AccessToken: token, JKT: claims.Confirm.JKT}); err != nil {
		return err
	}
	return nil
}

// Serve handles one relayed request: verify, map the target, forward and
// stream the answer to w. respond is called once with the response head.
func (g *Gate) Serve(ctx context.Context, req *protocol.StreamRequest, body io.Reader, respond func(protocol.StreamResponse) error, w io.Writer) error {
	if err := g.Verify(req); err != nil {
		return writeError(respond, w, err)
	}
	g.mu.RLock()
	addr, ok := g.targets[req.Target]
	g.mu.RUnlock()
	if !ok {
		return writeError(respond, w, protocol.Errorf(http.StatusForbidden, protocol.CodeForbiddenTarget, "target %q is not in the gate allowlist", req.Target))
	}
	out, err := http.NewRequestWithContext(ctx, req.Method, "http://"+addr+req.RequestURI, body)
	if err != nil {
		return writeError(respond, w, protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "request invalid"))
	}
	out.Header = cleanHeaders(req.Header)
	out.ContentLength = req.BodyLength
	if req.BodyLength == 0 {
		out.Body = http.NoBody
	}
	out.Host = addr
	resp, err := g.client.Do(out)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return writeError(respond, w, protocol.Errorf(http.StatusBadGateway, protocol.CodeTargetUnreachable, "local target %q is not answering", req.Target))
	}
	defer resp.Body.Close()
	header := resp.Header.Clone()
	protocol.StripHopHeaders(header)
	if err := respond(protocol.StreamResponse{Status: resp.StatusCode, Header: header}); err != nil {
		return err
	}
	buf := make([]byte, 32<<10)
	for {
		n, readErr := resp.Body.Read(buf)
		if n > 0 {
			if _, err := w.Write(buf[:n]); err != nil {
				return err
			}
		}
		if readErr == io.EOF {
			return nil
		}
		if readErr != nil {
			return readErr
		}
	}
}

// cleanHeaders drops credentials meant for the relay and hop-by-hop headers.
func cleanHeaders(in http.Header) http.Header {
	h := in.Clone()
	if h == nil {
		h = http.Header{}
	}
	protocol.StripHopHeaders(h)
	for _, name := range []string{"Authorization", "Dpop", "Cookie", "Host", "Content-Length", "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto", "Forwarded"} {
		h.Del(name)
	}
	return h
}

func writeError(respond func(protocol.StreamResponse) error, w io.Writer, err error) error {
	var e *protocol.Error
	if !errors.As(err, &e) {
		e = &protocol.Error{Status: http.StatusBadGateway, Code: protocol.CodeInternal}
	}
	var body protocol.ErrorBody
	body.Error.Code, body.Error.Message = e.Code, e.Message
	data, _ := json.Marshal(body)
	header := http.Header{"Content-Type": {"application/json"}, "Cache-Control": {"no-store"}}
	if err := respond(protocol.StreamResponse{Status: e.Status, Header: header}); err != nil {
		return err
	}
	_, werr := w.Write(data)
	return werr
}
