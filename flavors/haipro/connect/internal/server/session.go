package server

import (
	"errors"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/store"
)

// RelayHandler serves the tunnel origin: session endpoints and forwarding.
func (s *Server) RelayHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !s.relayLimit.allow(s.clientKey(r)) {
			protocol.WriteError(w, errRateLimited)
			return
		}
		var err error
		switch {
		case !strings.HasPrefix(r.RequestURI, "/") || strings.HasPrefix(r.RequestURI, "//"):
			err = protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "origin-form request target required")
		case r.URL.Path == protocol.PathSessionExchange:
			err = s.onlyPost(r, s.exchange, w)
		case r.URL.Path == protocol.PathSessionRefresh:
			err = s.onlyPost(r, s.refresh, w)
		case r.URL.Path == protocol.PathSessionRevoke:
			err = s.onlyPost(r, s.revokeSession, w)
		case strings.HasPrefix(r.URL.Path, protocol.PathTCPPrefix):
			err = s.tcpConnect(w, r)
		case strings.HasPrefix(r.URL.Path, protocol.ReservedRelayPrefix):
			err = protocol.Errorf(http.StatusNotFound, protocol.CodeNotFound, "reserved path")
		default:
			err = s.forward(w, r)
		}
		if err != nil {
			protocol.WriteError(w, err)
		}
	})
}

func (s *Server) onlyPost(r *http.Request, h func(http.ResponseWriter, *http.Request) error, w http.ResponseWriter) error {
	if r.Method != http.MethodPost {
		return protocol.Errorf(http.StatusMethodNotAllowed, protocol.CodeBadRequest, "POST required")
	}
	return h(w, r)
}

// expectedHTU is the htu the phone signs for this request on the tunnel origin.
func (s *Server) expectedHTU(r *http.Request) string {
	return s.cfg.TunnelOrigin + crypto.RawPath(r.RequestURI)
}

func (s *Server) exchange(w http.ResponseWriter, r *http.Request) error {
	proof, err := s.verifier.Verify(r.Header.Get("DPoP"), crypto.Expect{Method: http.MethodPost, HTU: s.expectedHTU(r)})
	if err != nil {
		return err
	}
	var req protocol.ExchangeRequest
	if err := decode(r, 8<<10, &req); err != nil {
		return err
	}
	now := s.cfg.Now()
	s.mu.Lock()
	pending := s.bootstraps[req.BootstrapCode]
	delete(s.bootstraps, req.BootstrapCode) // Single use, whatever happens next.
	s.mu.Unlock()
	if pending == nil || !pending.expires.After(now) {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeBootstrapInvalid, "bootstrap code unknown, used or expired")
	}
	if proof.JKT != pending.jkt {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "proof key is not the registered client key")
	}
	claims := crypto.SessionClaims{Issuer: s.cfg.PublicURL, Subject: pending.machineID, Audience: s.cfg.TunnelOrigin, Target: pending.target,
		ClientKey: pending.clientKeyID, Account: pending.accountID}
	claims.Confirm.JKT = pending.jkt
	if err := s.checkSessionParties(&claims); err != nil {
		return err
	}
	return s.issue(w, claims)
}

func (s *Server) issue(w http.ResponseWriter, claims crypto.SessionClaims) error {
	now := s.cfg.Now()
	claims.IssuedAt = now.Unix()
	claims.ExpiresAt = now.Add(s.cfg.SessionTTL).Unix()
	claims.ID = store.RandomID("ms_")
	token, err := crypto.IssueSession(s.key, claims)
	if err != nil {
		return err
	}
	protocol.WriteJSON(w, http.StatusOK, protocol.SessionResponse{MachineSessionToken: token, TokenType: "DPoP",
		ExpiresIn: int(s.cfg.SessionTTL / time.Second), MachineID: claims.Subject, Target: claims.Target})
	return nil
}

// checkSessionParties re-checks, on every use, that the account, the client
// key and the machine behind a session are still active.
func (s *Server) checkSessionParties(c *crypto.SessionClaims) error {
	if !s.accountActive(c.Account) {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "account disabled")
	}
	key, ok := s.store.ClientKey(c.ClientKey)
	if !ok || key.RevokedAt != 0 || key.AccountID != c.Account || key.JKT != c.Confirm.JKT {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "client key revoked")
	}
	m, ok := s.store.Machine(c.Subject)
	if !ok || m.AccountID != c.Account {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "unknown machine")
	}
	if m.RevokedAt != 0 {
		return protocol.Errorf(http.StatusForbidden, protocol.CodeMachineRevoked, "machine revoked")
	}
	return nil
}

// authenticate checks "Authorization: DPoP <token>" and its proof for this request.
func (s *Server) authenticate(r *http.Request) (*crypto.SessionClaims, string, error) {
	token, ok := protocol.DPoPToken(r.Header)
	if !ok {
		return nil, "", protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "DPoP session token required")
	}
	claims, err := crypto.VerifySession(s.key.Public, token, s.cfg.TunnelOrigin, s.cfg.Now())
	if err != nil {
		return nil, "", err
	}
	if s.store.SessionRevoked(claims.ID) {
		return nil, "", protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "session revoked")
	}
	if err := s.checkSessionParties(claims); err != nil {
		return nil, "", err
	}
	if _, err := s.verifier.Verify(r.Header.Get("DPoP"), crypto.Expect{Method: r.Method, HTU: s.expectedHTU(r), AccessToken: token, JKT: claims.Confirm.JKT}); err != nil {
		return nil, "", err
	}
	return claims, token, nil
}

func (s *Server) refresh(w http.ResponseWriter, r *http.Request) error {
	claims, _, err := s.authenticate(r)
	if err != nil {
		return err
	}
	if err := s.store.RevokeSession(claims.ID, claims.ExpiresAt); err != nil {
		return err
	}
	next := *claims
	return s.issue(w, next)
}

func (s *Server) revokeSession(w http.ResponseWriter, r *http.Request) error {
	claims, _, err := s.authenticate(r)
	if err != nil {
		return err
	}
	if err := s.store.RevokeSession(claims.ID, claims.ExpiresAt); err != nil {
		return err
	}
	s.cutTCPSession(claims.ID)
	protocol.WriteJSON(w, http.StatusOK, map[string]any{"revoked": true})
	return nil
}

func (s *Server) forward(w http.ResponseWriter, r *http.Request) error {
	claims, _, err := s.authenticate(r)
	if err != nil {
		return err
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, s.cfg.MaxBodyBytes+1))
	if err != nil {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "body unreadable")
	}
	if int64(len(body)) > s.cfg.MaxBodyBytes {
		return protocol.Errorf(http.StatusRequestEntityTooLarge, protocol.CodeTooLarge, "body too large")
	}
	header := r.Header.Clone()
	protocol.StripHopHeaders(header)
	header.Del("Content-Length")
	req := protocol.StreamRequest{Method: r.Method, Target: claims.Target, RequestURI: r.RequestURI, Header: header, RemoteAddr: s.clientKey(r)}
	resp, respBody, err := s.hub.Forward(r.Context(), claims.Subject, req, body)
	if err != nil {
		return err
	}
	defer respBody.Close()
	out := w.Header()
	for name, values := range resp.Header {
		out[name] = append([]string(nil), values...)
	}
	protocol.StripHopHeaders(out)
	w.WriteHeader(resp.Status)
	flusher := http.NewResponseController(w)
	buf := make([]byte, 32<<10)
	for {
		n, readErr := respBody.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return nil
			}
			_ = flusher.Flush() // Server-sent events reach the phone as they arrive.
		}
		if readErr != nil {
			if !errors.Is(readErr, io.EOF) {
				s.cfg.Logf("relay: response from %s cut: %v", claims.Subject, readErr)
			}
			return nil
		}
	}
}
