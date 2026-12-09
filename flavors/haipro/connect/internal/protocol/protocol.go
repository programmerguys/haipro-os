// Package protocol defines the HaiPro Connect wire contract shared by the
// self-hosted control plane, the relay and the desktop daemon.
//
// The phone-facing half (paths, JSON fields, error codes) is fixed by the
// HaiPro OS broker client ConnectRelayTransport.java and documented in
// docs/haipro-phase4.md; the desktop-facing half (tunnel handshake and stream
// framing) is defined here.
package protocol

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"strings"
)

// Phone-facing paths (control plane origin).
const (
	PathClientKeys       = "/connect/v1/client-keys"
	PathMachines         = "/connect/v1/machines"
	PathTunnel           = "/connect/v1/tunnel"
	SuffixBootstrap      = "/session-bootstrap"
	PathHealth           = "/healthz"
	ReservedRelayPrefix  = "/_taku/"
	PathSessionExchange  = "/_taku/session/exchange"
	PathSessionRefresh   = "/_taku/session/refresh"
	PathSessionRevoke    = "/_taku/session/revoke"
	DefaultTarget        = "default"
	DefaultSessionSecond = 900
	PlatformTakuOS       = "taku-os"
)

// Error codes. The relay-level ones (RelayCodes) make the phone drop its
// session or report CONNECT_<code>; see ConnectRelayTransport.RELAY_ERRORS.
const (
	CodeMachineOffline    = "MACHINE_OFFLINE"
	CodeMachineRevoked    = "MACHINE_REVOKED"
	CodeMachineSuspended  = "MACHINE_SUSPENDED"
	CodeTargetNotFound    = "TARGET_NOT_FOUND"
	CodeRateLimited       = "RATE_LIMITED"
	CodeClockSkew         = "ERR_CLOCK_SKEW"
	CodeReplay            = "ERR_REPLAY_DETECTED"
	CodeUnauthorized      = "ERR_UNAUTHORIZED"
	CodeForbiddenTarget   = "ERR_FORBIDDEN_TARGET"
	CodeBadRequest        = "BAD_REQUEST"
	CodeNotFound          = "NOT_FOUND"
	CodeClientKeyRevoked  = "CLIENT_KEY_REVOKED"
	CodeBootstrapInvalid  = "BOOTSTRAP_CODE_INVALID"
	CodeTargetUnreachable = "TARGET_UNREACHABLE"
	CodeInternal          = "INTERNAL"
	CodeTooLarge          = "PAYLOAD_TOO_LARGE"
	CodeStaleEpoch        = "TUNNEL_EPOCH_STALE"
)

// Error is a coded failure that maps to an HTTP status and the JSON body
// {"error":{"code":"...","message":"..."}}.
type Error struct {
	Status  int
	Code    string
	Message string
}

func (e *Error) Error() string {
	if e.Message == "" {
		return e.Code
	}
	return e.Code + ": " + e.Message
}

// Errorf builds a coded error.
func Errorf(status int, code, format string, args ...any) *Error {
	return &Error{Status: status, Code: code, Message: fmt.Sprintf(format, args...)}
}

// CodeOf returns the code of a protocol error, or "" for any other error.
func CodeOf(err error) string {
	var e *Error
	if errors.As(err, &e) {
		return e.Code
	}
	return ""
}

// ErrorBody is the JSON error envelope.
type ErrorBody struct {
	Error struct {
		Code    string `json:"code"`
		Message string `json:"message,omitempty"`
	} `json:"error"`
}

// WriteError writes err as the JSON envelope; non-protocol errors become 500 INTERNAL
// without leaking their text.
func WriteError(w http.ResponseWriter, err error) {
	var e *Error
	if !errors.As(err, &e) {
		e = &Error{Status: http.StatusInternalServerError, Code: CodeInternal}
	}
	var body ErrorBody
	body.Error.Code = e.Code
	body.Error.Message = e.Message
	WriteJSON(w, e.Status, body)
}

// WriteJSON writes v with the given status and no-store caching.
func WriteJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

var (
	targetName  = regexp.MustCompile(`^[a-z0-9]{1,16}$`)
	machineID   = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`)
	clientKeyID = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)
	tokenChars  = regexp.MustCompile(`^[A-Za-z0-9._~+/=-]+$`)
)

// ValidTarget matches the phone's target rule [a-z0-9]{1,16}.
func ValidTarget(s string) bool { return targetName.MatchString(s) }

// ValidMachineID matches the phone's machineId rule.
func ValidMachineID(s string) bool { return machineID.MatchString(s) }

// ValidClientKeyID matches the phone's clientKey.id rule.
func ValidClientKeyID(s string) bool { return clientKeyID.MatchString(s) }

// ValidToken matches the phone's accepted token alphabet (and length cap).
func ValidToken(s string) bool { return len(s) <= 8192 && tokenChars.MatchString(s) }

// RegisterClientKeyRequest is POST /connect/v1/client-keys.
type RegisterClientKeyRequest struct {
	Platform     string          `json:"platform"`
	DeviceLabel  string          `json:"deviceLabel"`
	PublicKeyJWK json.RawMessage `json:"publicKeyJwk"`
}

// ClientKey is a registered phone device key as the control plane reports it.
type ClientKey struct {
	ID          string `json:"id"`
	DPoPJKT     string `json:"dpopJkt"`
	Platform    string `json:"platform"`
	DeviceLabel string `json:"deviceLabel"`
	CreatedAt   int64  `json:"createdAt"`
	RevokedAt   int64  `json:"revokedAt,omitempty"`
}

// RegisterClientKeyResponse answers the registration (also when it already existed).
type RegisterClientKeyResponse struct {
	ClientKey ClientKey `json:"clientKey"`
}

// BootstrapRequest is POST /connect/v1/machines/{id}/session-bootstrap.
type BootstrapRequest struct {
	ClientKeyID string `json:"clientKeyId"`
	Target      string `json:"target"`
}

// BootstrapResponse carries the relay origin and a one-time code.
type BootstrapResponse struct {
	TunnelOrigin  string `json:"tunnelOrigin"`
	BootstrapCode string `json:"bootstrapCode"`
	Target        string `json:"target"`
	MachineID     string `json:"machineId"`
	ExpiresIn     int    `json:"expiresIn"`
}

// ExchangeRequest is POST {tunnelOrigin}/_taku/session/exchange.
type ExchangeRequest struct {
	BootstrapCode string `json:"bootstrapCode"`
}

// SessionResponse answers exchange and refresh.
type SessionResponse struct {
	MachineSessionToken string `json:"machineSessionToken"`
	TokenType           string `json:"tokenType"`
	ExpiresIn           int    `json:"expiresIn"`
	MachineID           string `json:"machineId"`
	Target              string `json:"target"`
}

// RegisterMachineRequest is POST /connect/v1/machines (desktop daemon).
type RegisterMachineRequest struct {
	Name      string `json:"name"`
	PublicKey string `json:"publicKey"` // Ed25519, base64url
}

// Machine is a registered desktop as the control plane reports it.
type Machine struct {
	ID         string   `json:"id"`
	Name       string   `json:"name"`
	PublicKey  string   `json:"publicKey"`
	Targets    []string `json:"targets"`
	Online     bool     `json:"online"`
	CreatedAt  int64    `json:"createdAt"`
	LastSeenAt int64    `json:"lastSeenAt,omitempty"`
	RevokedAt  int64    `json:"revokedAt,omitempty"`
}

// ServerKey is the control plane's public session-token key, pinned by the daemon.
type ServerKey struct {
	KID       string `json:"kid"`
	PublicKey string `json:"publicKey"` // Ed25519, base64url
}

// RegisterMachineResponse answers machine registration.
type RegisterMachineResponse struct {
	Machine      Machine   `json:"machine"`
	ServerKey    ServerKey `json:"serverKey"`
	TunnelOrigin string    `json:"tunnelOrigin"`
}

// BearerToken extracts "Bearer <token>" from Authorization.
func BearerToken(r *http.Request) (string, bool) {
	return schemeToken(r.Header.Get("Authorization"), "Bearer")
}

// DPoPToken extracts "DPoP <token>" from Authorization.
func DPoPToken(h http.Header) (string, bool) {
	return schemeToken(h.Get("Authorization"), "DPoP")
}

func schemeToken(value, scheme string) (string, bool) {
	prefix := scheme + " "
	if len(value) <= len(prefix) || !strings.EqualFold(value[:len(prefix)], prefix) {
		return "", false
	}
	token := strings.TrimSpace(value[len(prefix):])
	if token == "" || !ValidToken(token) {
		return "", false
	}
	return token, true
}

// NormalizeOrigin returns https://host[:port] with a lowercase host and no
// default port, the same form the phone derives from tunnelOrigin.
func NormalizeOrigin(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return "", fmt.Errorf("origin must be https://host[:port] without path, query or credentials: %q", raw)
	}
	host := strings.ToLower(u.Hostname())
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	if port := u.Port(); port != "" && port != "443" {
		host += ":" + port
	}
	return "https://" + host, nil
}
