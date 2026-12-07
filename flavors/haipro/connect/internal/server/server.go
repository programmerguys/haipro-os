// Package server is the self-hosted HaiPro Connect control plane and the
// phone-facing half of the relay.
//
// Control plane (PublicURL): account-bearer endpoints to register phone
// client keys and desktop machines, list and revoke them, and issue one-time
// session bootstrap codes; plus the daemon tunnel endpoint.
//
// Relay (TunnelOrigin): /_taku/session/{exchange,refresh,revoke} and every
// other path, which is authenticated (EdDSA machine session token bound by
// DPoP to the phone's key) and forwarded through the machine's tunnel.
package server

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/relay"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/store"
)

// Version is reported by /healthz.
const Version = "1.0.0"

// Config configures a server.
type Config struct {
	// StateDir holds state.json and server-key.json (0700 directory, 0600 files).
	StateDir string
	// PublicURL is the control-plane origin the phone and daemons use, https://host[:port].
	PublicURL string
	// TunnelOrigin is the relay origin returned to phones, https://host[:port].
	// It may equal PublicURL: relay traffic is then recognized by its DPoP
	// authorization or a /_taku/ path.
	TunnelOrigin string
	// SessionTTL is the machine session lifetime (default 15 min, 30 s..1 h).
	SessionTTL time.Duration
	// BootstrapTTL is the lifetime of a one-time bootstrap code (default 60 s).
	BootstrapTTL time.Duration
	// Skew is the accepted DPoP iat distance (default 60 s).
	Skew time.Duration
	// MaxBodyBytes bounds a relayed request body (default 8 MiB).
	MaxBodyBytes int64
	// ControlRate and RelayRate are per-client requests per second (bursts are 3x); <0 disables.
	ControlRate, RelayRate float64
	// TCPIdleTimeout closes a raw TCP connection with no traffic for this long (default 30 min).
	TCPIdleTimeout time.Duration
	// MaxTCPPerMachine bounds concurrent raw TCP connections per machine (default 32).
	MaxTCPPerMachine int
	// TrustForwardedFor keys rate limits by the first X-Forwarded-For address (behind a trusted proxy only).
	TrustForwardedFor bool
	Logf              func(format string, args ...any)
	Now               func() time.Time
}

// Server is a running control plane + relay.
type Server struct {
	cfg          Config
	store        *store.Store
	key          *crypto.Identity
	hub          *relay.Hub
	verifier     *crypto.Verifier
	controlHost  string
	tunnelHost   string
	sameOrigin   bool
	controlLimit *limiter
	relayLimit   *limiter
	acctLimit    *limiter

	tcp tcpRegistry

	mu         sync.Mutex
	bootstraps map[string]*pendingBootstrap
	stop       chan struct{}
	stopOnce   sync.Once
}

type pendingBootstrap struct {
	accountID, clientKeyID, jkt, machineID, target string
	expires                                        time.Time
}

// New opens the state directory and builds a server.
func New(cfg Config) (*Server, error) {
	var err error
	if cfg.StateDir == "" {
		return nil, errors.New("StateDir is required")
	}
	if cfg.PublicURL, err = protocol.NormalizeOrigin(cfg.PublicURL); err != nil {
		return nil, fmt.Errorf("public URL: %w", err)
	}
	if cfg.TunnelOrigin == "" {
		cfg.TunnelOrigin = cfg.PublicURL
	}
	if cfg.TunnelOrigin, err = protocol.NormalizeOrigin(cfg.TunnelOrigin); err != nil {
		return nil, fmt.Errorf("tunnel origin: %w", err)
	}
	if cfg.SessionTTL == 0 {
		cfg.SessionTTL = crypto.DefaultSessionTTL
	}
	if cfg.SessionTTL < 30*time.Second || cfg.SessionTTL > time.Hour {
		return nil, errors.New("session TTL must be between 30s and 1h")
	}
	if cfg.BootstrapTTL == 0 {
		cfg.BootstrapTTL = time.Minute
	}
	if cfg.Skew == 0 {
		cfg.Skew = crypto.DefaultSkew
	}
	if cfg.MaxBodyBytes == 0 {
		cfg.MaxBodyBytes = 8 << 20
	}
	if cfg.ControlRate == 0 {
		cfg.ControlRate = 10
	}
	if cfg.RelayRate == 0 {
		cfg.RelayRate = 50
	}
	if cfg.TCPIdleTimeout == 0 {
		cfg.TCPIdleTimeout = 30 * time.Minute
	}
	if cfg.Logf == nil {
		cfg.Logf = log.Printf
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	st, err := store.Open(filepath.Join(cfg.StateDir, "state.json"))
	if err != nil {
		return nil, err
	}
	st.SetClock(cfg.Now)
	key, err := crypto.LoadOrCreateIdentity(filepath.Join(cfg.StateDir, "server-key.json"))
	if err != nil {
		return nil, fmt.Errorf("server key: %w", err)
	}
	s := &Server{cfg: cfg, store: st, key: key, bootstraps: map[string]*pendingBootstrap{},
		controlHost: strings.TrimPrefix(cfg.PublicURL, "https://"), tunnelHost: strings.TrimPrefix(cfg.TunnelOrigin, "https://")}
	s.sameOrigin = s.controlHost == s.tunnelHost
	s.verifier = &crypto.Verifier{Skew: cfg.Skew, Replay: crypto.NewReplayCache(200_000), Now: cfg.Now}
	s.hub = relay.NewHub(machineAuth{s}, cfg.PublicURL, cfg.TunnelOrigin)
	s.hub.Logf = cfg.Logf
	s.hub.MaxTCPPerMachine = cfg.MaxTCPPerMachine
	s.controlLimit = newLimiter(cfg.ControlRate, 3*cfg.ControlRate)
	s.relayLimit = newLimiter(cfg.RelayRate, 3*cfg.RelayRate)
	s.acctLimit = newLimiter(2, 20)
	s.stop = make(chan struct{})
	go s.sweep(30 * time.Second)
	return s, nil
}

// sweep drops tunnels of machines revoked out of band (admin CLI), raw TCP
// connections whose session parties were revoked, and expired bootstrap codes.
func (s *Server) sweep(every time.Duration) {
	t := time.NewTicker(every)
	defer t.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-t.C:
		}
		for _, m := range s.store.Machines("") {
			if s.hub.Status(m.ID).Online {
				if _, err := (machineAuth{s}).MachineKey(m.ID); err != nil {
					s.hub.Disconnect(m.ID)
				}
			}
		}
		s.recheckTCP()
		now := s.cfg.Now()
		s.mu.Lock()
		for c, p := range s.bootstraps {
			if !p.expires.After(now) {
				delete(s.bootstraps, c)
			}
		}
		s.mu.Unlock()
	}
}

// PublicURL is the normalized control-plane origin.
func (s *Server) PublicURL() string { return s.cfg.PublicURL }

// TunnelOrigin is the normalized relay origin.
func (s *Server) TunnelOrigin() string { return s.cfg.TunnelOrigin }

// Store exposes the registry (admin CLI and tests).
func (s *Server) Store() *store.Store { return s.store }

// Hub exposes the tunnel hub (tests).
func (s *Server) Hub() *relay.Hub { return s.hub }

// ServerKey is the public session-token key daemons pin.
func (s *Server) ServerKey() protocol.ServerKey {
	return protocol.ServerKey{KID: s.key.KID, PublicKey: s.key.PublicKeyString()}
}

// Close drops every tunnel and stops background work.
func (s *Server) Close() {
	s.stopOnce.Do(func() { close(s.stop) })
	s.hub.Close()
}

// Handler serves both halves on one listener: the relay for requests to the
// tunnel host (when it differs from the control host), for DPoP-authorized
// requests and for every path outside /connect/ and /healthz; the control
// plane for the rest.
func (s *Server) Handler() http.Handler {
	control, relayH := s.ControlHandler(), s.RelayHandler()
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if s.isRelayRequest(r) {
			relayH.ServeHTTP(w, r)
			return
		}
		control.ServeHTTP(w, r)
	})
}

func (s *Server) isRelayRequest(r *http.Request) bool {
	if !s.sameOrigin && strings.EqualFold(r.Host, s.tunnelHost) {
		return true
	}
	if strings.HasPrefix(r.URL.Path, protocol.ReservedRelayPrefix) {
		return true
	}
	if _, dpop := protocol.DPoPToken(r.Header); dpop {
		return true
	}
	// The control plane owns only /connect/ and /healthz; anything else is a relay path.
	return !strings.HasPrefix(r.URL.Path, "/connect/") && r.URL.Path != protocol.PathHealth
}

func (s *Server) clientKey(r *http.Request) string {
	if s.cfg.TrustForwardedFor {
		if fwd := r.Header.Get("X-Forwarded-For"); fwd != "" {
			return strings.TrimSpace(strings.Split(fwd, ",")[0])
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

var errRateLimited = protocol.Errorf(http.StatusTooManyRequests, protocol.CodeRateLimited, "slow down")

// ---------------------------------------------------------------- control plane

// ControlHandler serves the control-plane API.
func (s *Server) ControlHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET "+protocol.PathHealth, func(w http.ResponseWriter, r *http.Request) {
		protocol.WriteJSON(w, http.StatusOK, map[string]any{"ok": true, "version": Version, "tunnelOrigin": s.cfg.TunnelOrigin})
	})
	mux.HandleFunc("GET "+protocol.PathTunnel, s.hub.ServeTunnel)
	mux.HandleFunc("POST "+protocol.PathClientKeys, s.account(s.registerClientKey))
	mux.HandleFunc("GET "+protocol.PathClientKeys, s.account(s.listClientKeys))
	mux.HandleFunc("DELETE "+protocol.PathClientKeys+"/{id}", s.account(s.revokeClientKey))
	mux.HandleFunc("POST "+protocol.PathClientKeys+"/{id}/revoke", s.account(s.revokeClientKey))
	mux.HandleFunc("POST "+protocol.PathMachines, s.account(s.registerMachine))
	mux.HandleFunc("GET "+protocol.PathMachines, s.account(s.listMachines))
	mux.HandleFunc("GET "+protocol.PathMachines+"/{id}", s.account(s.getMachine))
	mux.HandleFunc("POST "+protocol.PathMachines+"/{id}/revoke", s.account(s.revokeMachine))
	mux.HandleFunc("POST "+protocol.PathMachines+"/{id}"+protocol.SuffixBootstrap, s.account(s.bootstrap))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !s.controlLimit.allow(s.clientKey(r)) {
			protocol.WriteError(w, errRateLimited)
			return
		}
		if _, pattern := mux.Handler(r); pattern == "" {
			protocol.WriteError(w, protocol.Errorf(http.StatusNotFound, protocol.CodeNotFound, "no such endpoint"))
			return
		}
		mux.ServeHTTP(w, r)
	})
}

type accountHandler func(w http.ResponseWriter, r *http.Request, acct *store.Account) error

func (s *Server) account(h accountHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := protocol.BearerToken(r)
		var acct *store.Account
		if ok {
			acct, ok = s.store.AccountByToken(token)
		}
		if !ok {
			protocol.WriteError(w, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "account token required"))
			return
		}
		if err := h(w, r, acct); err != nil {
			protocol.WriteError(w, err)
		}
	}
}

func decode(r *http.Request, limit int64, v any) error {
	data, err := io.ReadAll(io.LimitReader(r.Body, limit+1))
	if err != nil {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "body unreadable")
	}
	if int64(len(data)) > limit {
		return protocol.Errorf(http.StatusRequestEntityTooLarge, protocol.CodeTooLarge, "body too large")
	}
	if err := json.Unmarshal(data, v); err != nil {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "invalid JSON")
	}
	return nil
}

func label(s string, max int) string {
	s = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f {
			return -1
		}
		return r
	}, strings.TrimSpace(s))
	if len([]rune(s)) > max {
		s = string([]rune(s)[:max])
	}
	return s
}

func publicClientKey(k *store.ClientKey) protocol.ClientKey {
	return protocol.ClientKey{ID: k.ID, DPoPJKT: k.JKT, Platform: k.Platform, DeviceLabel: k.DeviceLabel, CreatedAt: k.CreatedAt, RevokedAt: k.RevokedAt}
}

func (s *Server) registerClientKey(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	var req protocol.RegisterClientKeyRequest
	if err := decode(r, 16<<10, &req); err != nil {
		return err
	}
	var jwk crypto.JWK
	if len(req.PublicKeyJWK) == 0 || json.Unmarshal(req.PublicKeyJWK, &jwk) != nil {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "publicKeyJwk required")
	}
	if _, err := jwk.PublicKey(); err != nil {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "publicKeyJwk must be a public EC P-256 key")
	}
	platform := label(req.Platform, 32)
	if platform == "" {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "platform required")
	}
	key, err := s.store.UpsertClientKey(acct.ID, jwk, platform, label(req.DeviceLabel, 64))
	if err != nil {
		if err.Error() == protocol.CodeClientKeyRevoked {
			return protocol.Errorf(http.StatusForbidden, protocol.CodeClientKeyRevoked, "this device key was revoked; create a new one")
		}
		return err
	}
	s.cfg.Logf("control: client key %s registered for %s (%s)", key.ID, acct.ID, key.DeviceLabel)
	protocol.WriteJSON(w, http.StatusOK, protocol.RegisterClientKeyResponse{ClientKey: publicClientKey(key)})
	return nil
}

func (s *Server) listClientKeys(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	keys := s.store.ClientKeys(acct.ID)
	out := make([]protocol.ClientKey, 0, len(keys))
	for i := range keys {
		out = append(out, publicClientKey(&keys[i]))
	}
	protocol.WriteJSON(w, http.StatusOK, map[string]any{"clientKeys": out})
	return nil
}

func (s *Server) revokeClientKey(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	id := r.PathValue("id")
	if err := s.store.RevokeClientKey(acct.ID, id); err != nil {
		return protocol.Errorf(http.StatusNotFound, protocol.CodeNotFound, "no such client key")
	}
	s.recheckTCP()
	s.cfg.Logf("control: client key %s revoked", id)
	protocol.WriteJSON(w, http.StatusOK, map[string]any{"revoked": true, "id": id})
	return nil
}

func (s *Server) publicMachine(m *store.Machine) protocol.Machine {
	st := s.hub.Status(m.ID)
	targets := m.Targets
	if targets == nil {
		targets = []string{}
	}
	return protocol.Machine{ID: m.ID, Name: m.Name, PublicKey: m.PublicKey, Targets: targets, Online: st.Online && m.RevokedAt == 0,
		CreatedAt: m.CreatedAt, LastSeenAt: m.LastSeenAt, RevokedAt: m.RevokedAt}
}

func (s *Server) registerMachine(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	var req protocol.RegisterMachineRequest
	if err := decode(r, 8<<10, &req); err != nil {
		return err
	}
	if _, err := crypto.ParseEd25519(req.PublicKey); err != nil {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "publicKey must be a base64url Ed25519 key")
	}
	name := label(req.Name, 64)
	if name == "" {
		name = "desktop"
	}
	m, err := s.store.UpsertMachine(acct.ID, name, req.PublicKey)
	if err != nil {
		switch err.Error() {
		case protocol.CodeMachineRevoked:
			return protocol.Errorf(http.StatusForbidden, protocol.CodeMachineRevoked, "this machine key was revoked; run keygen again")
		case "MACHINE_KEY_IN_USE":
			return protocol.Errorf(http.StatusConflict, "MACHINE_KEY_IN_USE", "this machine key belongs to another account")
		}
		return err
	}
	s.cfg.Logf("control: machine %s (%s) registered for %s", m.ID, m.Name, acct.ID)
	protocol.WriteJSON(w, http.StatusOK, protocol.RegisterMachineResponse{Machine: s.publicMachine(m), ServerKey: s.ServerKey(), TunnelOrigin: s.cfg.TunnelOrigin})
	return nil
}

func (s *Server) listMachines(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	machines := s.store.Machines(acct.ID)
	out := make([]protocol.Machine, 0, len(machines))
	for i := range machines {
		out = append(out, s.publicMachine(&machines[i]))
	}
	protocol.WriteJSON(w, http.StatusOK, map[string]any{"machines": out})
	return nil
}

func (s *Server) ownedMachine(acct *store.Account, id string) (*store.Machine, error) {
	m, ok := s.store.Machine(id)
	if !ok || m.AccountID != acct.ID {
		return nil, protocol.Errorf(http.StatusNotFound, protocol.CodeNotFound, "no such machine")
	}
	return m, nil
}

func (s *Server) getMachine(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	m, err := s.ownedMachine(acct, r.PathValue("id"))
	if err != nil {
		return err
	}
	protocol.WriteJSON(w, http.StatusOK, map[string]any{"machine": s.publicMachine(m)})
	return nil
}

func (s *Server) revokeMachine(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	m, err := s.ownedMachine(acct, r.PathValue("id"))
	if err != nil {
		return err
	}
	if err := s.store.RevokeMachine(acct.ID, m.ID); err != nil {
		return err
	}
	s.hub.Disconnect(m.ID)
	s.cfg.Logf("control: machine %s revoked", m.ID)
	protocol.WriteJSON(w, http.StatusOK, map[string]any{"revoked": true, "id": m.ID})
	return nil
}

func (s *Server) bootstrap(w http.ResponseWriter, r *http.Request, acct *store.Account) error {
	if !s.acctLimit.allow("bootstrap|" + acct.ID) {
		return errRateLimited
	}
	m, err := s.ownedMachine(acct, r.PathValue("id"))
	if err != nil {
		return err
	}
	if m.RevokedAt != 0 {
		return protocol.Errorf(http.StatusForbidden, protocol.CodeMachineRevoked, "machine revoked")
	}
	var req protocol.BootstrapRequest
	if err := decode(r, 4<<10, &req); err != nil {
		return err
	}
	if req.Target == "" {
		req.Target = protocol.DefaultTarget
	}
	if !protocol.ValidTarget(req.Target) {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "target must match [a-z0-9]{1,16}")
	}
	key, ok := s.store.ClientKey(req.ClientKeyID)
	if !ok || key.AccountID != acct.ID {
		return protocol.Errorf(http.StatusNotFound, protocol.CodeNotFound, "no such client key")
	}
	if key.RevokedAt != 0 {
		return protocol.Errorf(http.StatusForbidden, protocol.CodeClientKeyRevoked, "client key revoked")
	}
	served := false
	for _, t := range m.Targets {
		served = served || t == req.Target
	}
	if !served {
		return protocol.Errorf(http.StatusNotFound, protocol.CodeTargetNotFound, "machine does not serve target %q", req.Target)
	}
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return err
	}
	code := crypto.B64.EncodeToString(raw)
	now := s.cfg.Now()
	s.mu.Lock()
	for c, p := range s.bootstraps {
		if !p.expires.After(now) {
			delete(s.bootstraps, c)
		}
	}
	if len(s.bootstraps) > 10_000 {
		s.mu.Unlock()
		return errRateLimited
	}
	s.bootstraps[code] = &pendingBootstrap{accountID: acct.ID, clientKeyID: key.ID, jkt: key.JKT, machineID: m.ID, target: req.Target, expires: now.Add(s.cfg.BootstrapTTL)}
	s.mu.Unlock()
	protocol.WriteJSON(w, http.StatusOK, protocol.BootstrapResponse{TunnelOrigin: s.cfg.TunnelOrigin, BootstrapCode: code, Target: req.Target,
		MachineID: m.ID, ExpiresIn: int(s.cfg.BootstrapTTL / time.Second)})
	return nil
}

// ---------------------------------------------------------------- machine auth for the relay

type machineAuth struct{ s *Server }

func (a machineAuth) MachineKey(id string) (ed25519.PublicKey, error) {
	m, ok := a.s.store.Machine(id)
	if !ok {
		return nil, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "unknown machine")
	}
	if m.RevokedAt != 0 {
		return nil, protocol.Errorf(http.StatusForbidden, protocol.CodeMachineRevoked, "machine revoked")
	}
	if !a.s.accountActive(m.AccountID) {
		return nil, protocol.Errorf(http.StatusForbidden, protocol.CodeMachineSuspended, "account disabled")
	}
	return crypto.ParseEd25519(m.PublicKey)
}

func (a machineAuth) Connected(id string, targets []string) {
	if err := a.s.store.MachineConnected(id, targets); err != nil {
		a.s.cfg.Logf("control: cannot record machine %s: %v", id, err)
	}
}

func (s *Server) accountActive(id string) bool {
	for _, a := range s.store.Accounts() {
		if a.ID == id {
			return a.RevokedAt == 0
		}
	}
	return false
}
