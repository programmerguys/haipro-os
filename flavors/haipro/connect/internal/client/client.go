// Package client is a Go HaiPro Connect client: it speaks the same control
// plane and relay contract as the phone (client-key registration, one-time
// session bootstrap, DPoP exchange) and opens raw TCP connections to a
// machine's tcp:// targets. `haipro-connect proxy` is built on it.
package client

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/tcpbridge"
)

// Platform is the client-key platform label this client registers.
const Platform = "haipro-connect"

// UserAgent identifies the client to the relay.
const UserAgent = "haipro-connect-proxy/1"

// Client holds the credentials of one account and one client key.
type Client struct {
	// Server is the control-plane origin, https://host[:port].
	Server string
	// AccountToken is the owner's bearer token (never logged).
	AccountToken string
	// Key is this client's P-256 DPoP key (never logged).
	Key *ecdsa.PrivateKey
	// HTTP must have no Timeout (contexts bound every call) and speak HTTP/1.1.
	HTTP        *http.Client
	DeviceLabel string
	Now         func() time.Time

	mu       sync.Mutex
	keyID    string
	sessions map[string]session
}

type session struct {
	tunnel  string
	token   string
	expires time.Time
}

// RemoteError is a coded refusal from the control plane or relay.
type RemoteError struct {
	Status  int
	Code    string
	Message string
}

func (e *RemoteError) Error() string {
	if e.Message == "" {
		return fmt.Sprintf("%d %s", e.Status, e.Code)
	}
	return fmt.Sprintf("%d %s: %s", e.Status, e.Code, e.Message)
}

// CodeOf returns the code of a RemoteError, or "".
func CodeOf(err error) string {
	var e *RemoteError
	if errors.As(err, &e) {
		return e.Code
	}
	return ""
}

func (c *Client) now() time.Time {
	if c.Now != nil {
		return c.Now()
	}
	return time.Now()
}

func remoteError(status int, data []byte) error {
	var body protocol.ErrorBody
	_ = json.Unmarshal(data, &body)
	code := body.Error.Code
	if code == "" {
		code = http.StatusText(status)
	}
	return &RemoteError{Status: status, Code: code, Message: body.Error.Message}
}

func (c *Client) do(ctx context.Context, method, url string, header http.Header, in, out any) error {
	var body io.Reader
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return err
		}
		body = bytes.NewReader(data)
	}
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, url, body)
	if err != nil {
		return err
	}
	for k, v := range header {
		req.Header[k] = v
	}
	if in != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("User-Agent", UserAgent)
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("%s unreachable: %w", url, err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return remoteError(resp.StatusCode, data)
	}
	if out != nil && json.Unmarshal(data, out) != nil {
		return fmt.Errorf("answer from %s is not valid JSON", url)
	}
	return nil
}

func (c *Client) control(ctx context.Context, method, path string, in, out any) error {
	return c.do(ctx, method, c.Server+path, http.Header{"Authorization": {"Bearer " + c.AccountToken}}, in, out)
}

// EnsureKey registers the client key (idempotent on the server) and remembers its ID.
func (c *Client) EnsureKey(ctx context.Context) (string, error) {
	c.mu.Lock()
	id := c.keyID
	c.mu.Unlock()
	if id != "" {
		return id, nil
	}
	label := c.DeviceLabel
	if label == "" {
		label = "haipro-connect proxy"
	}
	jwk := crypto.PublicJWK(&c.Key.PublicKey)
	var out protocol.RegisterClientKeyResponse
	if err := c.control(ctx, http.MethodPost, protocol.PathClientKeys, protocol.RegisterClientKeyRequest{Platform: Platform, DeviceLabel: label,
		PublicKeyJWK: mustJSON(jwk)}, &out); err != nil {
		return "", fmt.Errorf("register client key: %w", err)
	}
	if out.ClientKey.DPoPJKT != jwk.Thumbprint() || !protocol.ValidClientKeyID(out.ClientKey.ID) {
		return "", errors.New("register client key: answer does not match this key")
	}
	c.mu.Lock()
	c.keyID = out.ClientKey.ID
	c.mu.Unlock()
	return out.ClientKey.ID, nil
}

func mustJSON(v any) json.RawMessage {
	data, _ := json.Marshal(v)
	return data
}

// ResolveMachine maps a machine ID or a unique machine name (case-insensitive)
// of this account to its ID. Revoked machines never match.
func (c *Client) ResolveMachine(ctx context.Context, nameOrID string) (string, error) {
	var out struct {
		Machines []protocol.Machine `json:"machines"`
	}
	if err := c.control(ctx, http.MethodGet, protocol.PathMachines, nil, &out); err != nil {
		return "", fmt.Errorf("list machines: %w", err)
	}
	var byName []protocol.Machine
	for _, m := range out.Machines {
		if m.RevokedAt != 0 {
			continue
		}
		if m.ID == nameOrID {
			return m.ID, nil
		}
		if strings.EqualFold(m.Name, nameOrID) {
			byName = append(byName, m)
		}
	}
	switch len(byName) {
	case 1:
		return byName[0].ID, nil
	case 0:
		return "", fmt.Errorf("no active machine named or with ID %q on this account", nameOrID)
	}
	ids := make([]string, 0, len(byName))
	for _, m := range byName {
		ids = append(ids, m.ID)
	}
	return "", fmt.Errorf("machine name %q is ambiguous (%s); pass the machine ID", nameOrID, strings.Join(ids, ", "))
}

// session returns a cached session for machine and target, or bootstraps one.
func (c *Client) session(ctx context.Context, machineID, target string) (session, error) {
	key := machineID + "|" + target
	c.mu.Lock()
	s, ok := c.sessions[key]
	c.mu.Unlock()
	if ok && c.now().Before(s.expires) {
		return s, nil
	}
	keyID, err := c.EnsureKey(ctx)
	if err != nil {
		return session{}, err
	}
	var boot protocol.BootstrapResponse
	if err := c.control(ctx, http.MethodPost, protocol.PathMachines+"/"+machineID+protocol.SuffixBootstrap,
		protocol.BootstrapRequest{ClientKeyID: keyID, Target: target}, &boot); err != nil {
		return session{}, fmt.Errorf("session bootstrap: %w", err)
	}
	tunnel, err := protocol.NormalizeOrigin(boot.TunnelOrigin)
	if err != nil || boot.MachineID != machineID || boot.Target != target {
		return session{}, errors.New("session bootstrap: answer invalid")
	}
	url := tunnel + protocol.PathSessionExchange
	proof, err := crypto.SignProof(c.Key, http.MethodPost, url, "", c.now())
	if err != nil {
		return session{}, err
	}
	var out protocol.SessionResponse
	if err := c.do(ctx, http.MethodPost, url, http.Header{"Dpop": {proof}}, protocol.ExchangeRequest{BootstrapCode: boot.BootstrapCode}, &out); err != nil {
		return session{}, fmt.Errorf("session exchange: %w", err)
	}
	if !protocol.ValidToken(out.MachineSessionToken) || out.MachineID != machineID || out.Target != target {
		return session{}, errors.New("session exchange: answer invalid")
	}
	life := time.Duration(out.ExpiresIn) * time.Second
	margin := life / 4
	if margin > time.Minute {
		margin = time.Minute
	}
	s = session{tunnel: tunnel, token: out.MachineSessionToken, expires: c.now().Add(life - margin)}
	c.mu.Lock()
	if c.sessions == nil {
		c.sessions = map[string]session{}
	}
	c.sessions[key] = s
	c.mu.Unlock()
	return s, nil
}

func (c *Client) dropSession(machineID, target string) {
	c.mu.Lock()
	delete(c.sessions, machineID+"|"+target)
	c.mu.Unlock()
}

// DialTCP opens a raw TCP connection to a machine's tcp:// target through
// the relay. A rejected cached session is replaced once.
func (c *Client) DialTCP(ctx context.Context, machineID, target string) (*tcpbridge.WSConn, error) {
	if !protocol.ValidMachineID(machineID) || !protocol.ValidTarget(target) {
		return nil, errors.New("machine ID or target name invalid")
	}
	for attempt := 0; ; attempt++ {
		s, err := c.session(ctx, machineID, target)
		if err != nil {
			return nil, err
		}
		url := s.tunnel + protocol.TCPPath(machineID, target)
		proof, err := crypto.SignProof(c.Key, http.MethodGet, url, s.token, c.now())
		if err != nil {
			return nil, err
		}
		dialCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
		conn, resp, err := websocket.Dial(dialCtx, url, &websocket.DialOptions{HTTPClient: c.HTTP, CompressionMode: websocket.CompressionDisabled,
			HTTPHeader: http.Header{"Authorization": {"DPoP " + s.token}, "Dpop": {proof}, "User-Agent": {UserAgent}}})
		cancel()
		if err == nil {
			return tcpbridge.NewWSConn(conn), nil
		}
		if resp == nil {
			return nil, fmt.Errorf("relay unreachable: %w", err)
		}
		var data []byte
		if resp.Body != nil {
			data, _ = io.ReadAll(resp.Body)
		}
		rerr := remoteError(resp.StatusCode, data)
		if CodeOf(rerr) == protocol.CodeUnauthorized && attempt == 0 {
			c.dropSession(machineID, target)
			continue
		}
		return nil, rerr
	}
}

// HTTPResponse is the status, headers and body returned by DoHTTP.
type HTTPResponse struct {
	Status int
	Header http.Header
	Body   []byte
}

// DoHTTP sends a relayed HTTP request to a machine's http:// target through the
// relay using DPoP session proof. A rejected cached session is replaced once.
func (c *Client) DoHTTP(ctx context.Context, machineID, target, method, rawPath string, body []byte, extraHeaders http.Header) (*HTTPResponse, error) {
	if !protocol.ValidMachineID(machineID) || !protocol.ValidTarget(target) {
		return nil, errors.New("machine ID or target name invalid")
	}
	if method == "" {
		method = http.MethodGet
	}
	if rawPath == "" {
		rawPath = "/"
	}
	if !strings.HasPrefix(rawPath, "/") {
		rawPath = "/" + rawPath
	}
	for attempt := 0; ; attempt++ {
		s, err := c.session(ctx, machineID, target)
		if err != nil {
			return nil, err
		}
		url := s.tunnel + rawPath
		htu := url
		if q := strings.IndexByte(htu, '?'); q >= 0 {
			htu = htu[:q]
		}
		proof, err := crypto.SignProof(c.Key, method, htu, s.token, c.now())
		if err != nil {
			return nil, err
		}
		reqCtx, cancel := context.WithTimeout(ctx, 60*time.Second)
		var rdr io.Reader
		if len(body) > 0 {
			rdr = bytes.NewReader(body)
		}
		req, err := http.NewRequestWithContext(reqCtx, method, url, rdr)
		if err != nil {
			cancel()
			return nil, err
		}
		for k, vs := range extraHeaders {
			for _, v := range vs {
				req.Header.Add(k, v)
			}
		}
		req.Header.Set("Authorization", "DPoP "+s.token)
		req.Header.Set("DPoP", proof)
		req.Header.Set("User-Agent", UserAgent)
		resp, err := c.HTTP.Do(req)
		if err != nil {
			cancel()
			return nil, fmt.Errorf("relay unreachable: %w", err)
		}
		data, readErr := io.ReadAll(io.LimitReader(resp.Body, 16<<20))
		resp.Body.Close()
		cancel()
		if readErr != nil {
			return nil, readErr
		}
		if resp.StatusCode == http.StatusUnauthorized && attempt == 0 {
			rerr := remoteError(resp.StatusCode, data)
			if CodeOf(rerr) == protocol.CodeUnauthorized {
				c.dropSession(machineID, target)
				continue
			}
		}
		return &HTTPResponse{Status: resp.StatusCode, Header: resp.Header.Clone(), Body: data}, nil
	}
}
