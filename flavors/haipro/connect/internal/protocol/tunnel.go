package protocol

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"sort"
	"strings"
)

// Tunnel handshake. The daemon dials the control plane's PathTunnel as a
// WebSocket; the server sends Challenge, the daemon answers Hello signed with
// its Ed25519 machine key, the server answers Welcome (or Reject) and both
// sides switch the same WebSocket to a yamux session in which the relay opens
// one stream per relayed request.

// TunnelVersion is bumped on any incompatible framing change.
const TunnelVersion = 1

// Challenge is the server's first message.
type Challenge struct {
	Type    string `json:"type"` // "challenge"
	Version int    `json:"version"`
	Nonce   string `json:"nonce"`
}

// Hello is the daemon's signed answer.
type Hello struct {
	Type      string   `json:"type"` // "hello"
	Version   int      `json:"version"`
	MachineID string   `json:"machineId"`
	Nonce     string   `json:"nonce"`
	Targets   []string `json:"targets"`
	Signature string   `json:"signature"` // Ed25519 over HelloSigningInput, base64url
	Agent     string   `json:"agent,omitempty"`
}

// Welcome accepts the tunnel; Reject (Type "reject") refuses it with a code.
type Welcome struct {
	Type         string `json:"type"` // "welcome" or "reject"
	MachineID    string `json:"machineId,omitempty"`
	TunnelOrigin string `json:"tunnelOrigin,omitempty"`
	Code         string `json:"code,omitempty"`
}

// HelloSigningInput binds the signature to the nonce, the machine, the server
// origin the daemon meant to reach (so a handshake cannot be replayed to
// another server) and the advertised targets.
func HelloSigningInput(machineID, nonce, serverOrigin string, targets []string) []byte {
	sorted := append([]string(nil), targets...)
	sort.Strings(sorted)
	return []byte("haipro-connect-tunnel-v1\n" + machineID + "\n" + nonce + "\n" + serverOrigin + "\n" + strings.Join(sorted, ","))
}

// Stream kinds. A StreamRequest without "kind" is an HTTP request, the only
// kind older daemons and relays know, so the field is additive.
const (
	StreamKindHTTP = ""
	StreamKindTCP  = "tcp"
)

// PathTCPPrefix heads the relay's raw TCP endpoint: a WebSocket upgrade of
// GET {tunnelOrigin}/_taku/tcp/{machineId}/{target}. It sits under the
// reserved relay prefix, so an older gate refuses it as an HTTP path.
const PathTCPPrefix = ReservedRelayPrefix + "tcp/"

// TCPPath is the relay path for a raw TCP connection to a machine's target.
func TCPPath(machineID, target string) string { return PathTCPPrefix + machineID + "/" + target }

// ParseTCPPath splits a TCPPath; ok is false for anything else.
func ParseTCPPath(path string) (machineID, target string, ok bool) {
	rest, found := strings.CutPrefix(path, PathTCPPrefix)
	if !found {
		return "", "", false
	}
	machineID, target, found = strings.Cut(rest, "/")
	if !found || !ValidMachineID(machineID) || !ValidTarget(target) {
		return "", "", false
	}
	return machineID, target, true
}

// TCP stream framing. For Kind "tcp" the relay writes a StreamRequest with
// Method GET, RequestURI = TCPPath(machine, target), BodyLength 0 and only the
// Authorization and DPoP headers of the client's upgrade request, so the gate
// can verify the session end to end. The gate answers a StreamResponse: 200
// means the loopback connection is open and the stream becomes raw bytes in
// both directions (closing a yamux stream is a half-close: FIN, reads go on);
// any other status is followed by a JSON error body and the stream ends. An
// older gate answers a TCP request with 400 (reserved path), never with 200.
//
// On the client WebSocket, binary messages carry bytes and the text message
// TCPControl{Type: "eof"} is a half-close (no more bytes in that direction).
type TCPControl struct {
	Type string `json:"type"` // "eof"
}

// TCPControlEOF is the half-close control message type.
const TCPControlEOF = "eof"

// StreamRequest heads one relayed request on a yamux stream; exactly
// BodyLength body bytes follow it.
type StreamRequest struct {
	// Kind is StreamKindHTTP (omitted) or StreamKindTCP.
	Kind       string      `json:"kind,omitempty"`
	Method     string      `json:"method"`
	Target     string      `json:"target"`
	RequestURI string      `json:"requestUri"` // raw path and query as the phone sent it
	Header     http.Header `json:"header"`
	BodyLength int64       `json:"bodyLength"`
	RemoteAddr string      `json:"remoteAddr,omitempty"`
}

// StreamResponse heads the answer; the body follows until the stream closes.
type StreamResponse struct {
	Status int         `json:"status"`
	Header http.Header `json:"header"`
}

// MaxFrameHeader bounds a stream header frame.
const MaxFrameHeader = 256 << 10

// WriteFrame writes v as a 4-byte big-endian length and JSON.
func WriteFrame(w io.Writer, v any) error {
	data, err := json.Marshal(v)
	if err != nil {
		return err
	}
	if len(data) > MaxFrameHeader {
		return errors.New("FRAME_TOO_LARGE")
	}
	var size [4]byte
	binary.BigEndian.PutUint32(size[:], uint32(len(data)))
	if _, err := w.Write(append(size[:], data...)); err != nil {
		return err
	}
	return nil
}

// ReadFrame reads one WriteFrame frame into v.
func ReadFrame(r io.Reader, v any) error {
	var size [4]byte
	if _, err := io.ReadFull(r, size[:]); err != nil {
		return err
	}
	n := binary.BigEndian.Uint32(size[:])
	if n == 0 || n > MaxFrameHeader {
		return errors.New("FRAME_SIZE_INVALID")
	}
	data := make([]byte, n)
	if _, err := io.ReadFull(r, data); err != nil {
		return err
	}
	return json.Unmarshal(data, v)
}

// hopHeaders are connection-scoped and never forwarded (RFC 9110 section 7.6.1).
var hopHeaders = []string{"Connection", "Keep-Alive", "Proxy-Connection", "Proxy-Authenticate", "Proxy-Authorization",
	"Te", "Trailer", "Transfer-Encoding", "Upgrade"}

// StripHopHeaders removes hop-by-hop headers, including any named in Connection.
func StripHopHeaders(h http.Header) {
	for _, field := range h.Values("Connection") {
		for _, name := range strings.Split(field, ",") {
			if name = strings.TrimSpace(name); name != "" {
				h.Del(name)
			}
		}
	}
	for _, name := range hopHeaders {
		h.Del(name)
	}
}
