package server

import (
	"net/http"
	"strings"
	"sync"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/tcpbridge"
)

// tcpBridge is one live raw TCP connection, re-checked by the sweep so that
// revoking a session, client key, machine or account cuts it within seconds.
type tcpBridge struct {
	claims crypto.SessionClaims
	ws     *tcpbridge.WSConn
	once   sync.Once
}

func (b *tcpBridge) cut(code string) { b.once.Do(func() { go b.ws.CloseWithError(code) }) }

type tcpRegistry struct {
	mu   sync.Mutex
	live map[*tcpBridge]struct{}
}

func (r *tcpRegistry) add(b *tcpBridge) {
	r.mu.Lock()
	if r.live == nil {
		r.live = map[*tcpBridge]struct{}{}
	}
	r.live[b] = struct{}{}
	r.mu.Unlock()
}

func (r *tcpRegistry) remove(b *tcpBridge) {
	r.mu.Lock()
	delete(r.live, b)
	r.mu.Unlock()
}

func (r *tcpRegistry) snapshot() []*tcpBridge {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]*tcpBridge, 0, len(r.live))
	for b := range r.live {
		out = append(out, b)
	}
	return out
}

// OpenTCPBridges reports the raw TCP connections in flight (tests, health).
func (s *Server) OpenTCPBridges() int { return len(s.tcp.snapshot()) }

// cutTCPSession cuts the raw TCP connections opened with an explicitly
// revoked session. (A refresh also revokes the old token, but rotation must
// not cut connections already open, so the sweep does not look at it.)
func (s *Server) cutTCPSession(sessionID string) {
	for _, b := range s.tcp.snapshot() {
		if b.claims.ID == sessionID {
			b.cut(protocol.CodeUnauthorized)
		}
	}
}

// recheckTCP cuts every raw TCP connection whose account, client key or
// machine is no longer active.
func (s *Server) recheckTCP() {
	for _, b := range s.tcp.snapshot() {
		if err := s.checkSessionParties(&b.claims); err != nil {
			code := protocol.CodeOf(err)
			if code == "" {
				code = protocol.CodeUnauthorized
			}
			b.cut(code)
		}
	}
}

func isWebSocketUpgrade(r *http.Request) bool {
	upgrade := false
	for _, v := range r.Header.Values("Connection") {
		for _, part := range strings.Split(v, ",") {
			upgrade = upgrade || strings.EqualFold(strings.TrimSpace(part), "upgrade")
		}
	}
	return upgrade && strings.EqualFold(r.Header.Get("Upgrade"), "websocket")
}

// tcpConnect serves GET {tunnelOrigin}/_taku/tcp/{machineId}/{target}: the
// same DPoP session check as any relayed request (the session must be for
// exactly this machine and target), then a raw TCP stream to the machine's
// gate, then the WebSocket upgrade. Every refusal before the upgrade is a
// normal JSON error response, so clients see the usual codes.
func (s *Server) tcpConnect(w http.ResponseWriter, r *http.Request) error {
	if r.Method != http.MethodGet {
		return protocol.Errorf(http.StatusMethodNotAllowed, protocol.CodeBadRequest, "GET required")
	}
	machineID, target, ok := protocol.ParseTCPPath(r.URL.Path)
	if !ok || r.RequestURI != protocol.TCPPath(machineID, target) {
		return protocol.Errorf(http.StatusNotFound, protocol.CodeNotFound, "TCP path must be /_taku/tcp/{machineId}/{target}")
	}
	claims, _, err := s.authenticate(r)
	if err != nil {
		return err
	}
	if claims.Subject != machineID || claims.Target != target {
		return protocol.Errorf(http.StatusForbidden, protocol.CodeForbiddenTarget, "session is for another machine or target")
	}
	if !isWebSocketUpgrade(r) {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "WebSocket upgrade required")
	}
	header := http.Header{}
	header.Set("Authorization", r.Header.Get("Authorization"))
	header.Set("DPoP", r.Header.Get("DPoP"))
	req := protocol.StreamRequest{Kind: protocol.StreamKindTCP, Method: http.MethodGet, Target: target, RequestURI: r.RequestURI,
		Header: header, RemoteAddr: s.clientKey(r)}
	stream, release, err := s.hub.DialTCP(r.Context(), machineID, req)
	if err != nil {
		return err
	}
	defer release()
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		_ = (tcpbridge.Stream{S: stream}).Close()
		return nil // Accept already answered.
	}
	b := &tcpBridge{claims: *claims, ws: tcpbridge.NewWSConn(conn)}
	s.tcp.add(b)
	defer s.tcp.remove(b)
	s.cfg.Logf("relay: tcp %s/%s open (client key %s)", machineID, target, claims.ClientKey)
	stats, err := tcpbridge.Join(b.ws, tcpbridge.Stream{S: stream}, tcpbridge.Options{Idle: s.cfg.TCPIdleTimeout})
	if err != nil {
		s.cfg.Logf("relay: tcp %s/%s closed: %v (%d bytes up, %d down)", machineID, target, err, stats.AToB, stats.BToA)
	} else {
		s.cfg.Logf("relay: tcp %s/%s closed (%d bytes up, %d down)", machineID, target, stats.AToB, stats.BToA)
	}
	return nil
}
