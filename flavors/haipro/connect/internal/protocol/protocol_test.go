package protocol

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestFrames(t *testing.T) {
	var buf bytes.Buffer
	in := StreamRequest{Method: "POST", Target: "haipro", RequestURI: "/v1/x?y=1", Header: http.Header{"X-Haipro-Node": {"mac"}}, BodyLength: 3}
	if err := WriteFrame(&buf, in); err != nil {
		t.Fatal(err)
	}
	var out StreamRequest
	if err := ReadFrame(&buf, &out); err != nil || out.RequestURI != in.RequestURI || out.Header.Get("X-HaiPro-Node") != "mac" {
		t.Fatalf("round trip: %+v %v", out, err)
	}
	var size [4]byte
	binary.BigEndian.PutUint32(size[:], MaxFrameHeader+1)
	if err := ReadFrame(bytes.NewReader(size[:]), &out); err == nil {
		t.Fatal("oversized frame accepted")
	}
	if err := WriteFrame(&buf, map[string]string{"x": strings.Repeat("a", MaxFrameHeader)}); err == nil {
		t.Fatal("oversized write accepted")
	}
}

func TestStripHopHeaders(t *testing.T) {
	h := http.Header{"Connection": {"keep-alive, X-Secret"}, "X-Secret": {"1"}, "Keep-Alive": {"1"}, "Upgrade": {"ws"}, "X-Keep": {"1"}}
	StripHopHeaders(h)
	if len(h) != 1 || h.Get("X-Keep") != "1" {
		t.Fatalf("left %v", h)
	}
}

func TestValidators(t *testing.T) {
	if !ValidTarget("default") || !ValidTarget("haipro") || ValidTarget("Haipro") || ValidTarget("a-b") || ValidTarget("") || ValidTarget(strings.Repeat("a", 17)) {
		t.Error("target rule")
	}
	if !ValidMachineID("m_abc-1") || ValidMachineID("_m") || ValidMachineID(strings.Repeat("a", 65)) {
		t.Error("machine rule")
	}
	if !ValidToken("a.b-c_d~e+f/g=") || ValidToken("a b") || ValidToken(strings.Repeat("a", 8193)) {
		t.Error("token rule")
	}
	r := httptest.NewRequest("GET", "/", nil)
	r.Header.Set("Authorization", "dpop tok.en")
	if tok, ok := DPoPToken(r.Header); !ok || tok != "tok.en" {
		t.Error("DPoP scheme is case-insensitive")
	}
	if _, ok := BearerToken(r); ok {
		t.Error("DPoP is not Bearer")
	}
	r.Header.Set("Authorization", "Bearer ")
	if _, ok := BearerToken(r); ok {
		t.Error("empty bearer")
	}
}

func TestNormalizeOrigin(t *testing.T) {
	withUserInfo := (&url.URL{Scheme: "https", User: url.UserPassword("u", "p"), Host: "connect.example.com"}).String()
	good := map[string]string{
		"https://Connect.Example.com":      "https://connect.example.com",
		"https://connect.example.com:443/": "https://connect.example.com",
		"https://127.0.0.1:8443":           "https://127.0.0.1:8443",
	}
	for in, want := range good {
		if got, err := NormalizeOrigin(in); err != nil || got != want {
			t.Errorf("%q -> %q %v", in, got, err)
		}
	}
	for _, bad := range []string{"http://connect.example.com", withUserInfo, "https://connect.example.com/x", "https://connect.example.com?q", ""} {
		if _, err := NormalizeOrigin(bad); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestErrorEnvelopeMatchesPhoneParser(t *testing.T) {
	// ConnectRelayTransport.errorCode reads {"error":{"code"}} and requires [A-Z][A-Z0-9_]{0,47}.
	w := httptest.NewRecorder()
	WriteError(w, Errorf(http.StatusServiceUnavailable, CodeMachineOffline, "x"))
	var body map[string]map[string]string
	if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil || body["error"]["code"] != "MACHINE_OFFLINE" || w.Code != 503 {
		t.Fatalf("%d %s", w.Code, w.Body)
	}
	w = httptest.NewRecorder()
	WriteError(w, bytes.ErrTooLarge)
	if w.Code != 500 || strings.Contains(w.Body.String(), "too large") {
		t.Fatalf("internal errors must not leak: %s", w.Body)
	}
}

func TestStreamKindIsAdditive(t *testing.T) {
	// An HTTP request frame is byte-for-byte what older daemons expect: no "kind".
	data, _ := json.Marshal(StreamRequest{Method: "GET", Target: "haipro", RequestURI: "/x"})
	if strings.Contains(string(data), "kind") {
		t.Fatalf("http frame carries kind: %s", data)
	}
	data, _ = json.Marshal(StreamRequest{Kind: StreamKindTCP, Method: "GET", Target: "ssh", RequestURI: TCPPath("m_1", "ssh")})
	if !strings.Contains(string(data), `"kind":"tcp"`) || !strings.HasPrefix(TCPPath("m_1", "ssh"), ReservedRelayPrefix) {
		t.Fatalf("tcp frame: %s", data)
	}
}

func TestParseTCPPath(t *testing.T) {
	if m, tg, ok := ParseTCPPath("/_taku/tcp/m_1/ssh"); !ok || m != "m_1" || tg != "ssh" {
		t.Fatalf("%q %q %v", m, tg, ok)
	}
	for _, bad := range []string{"/_taku/tcp/m_1", "/_taku/tcp/m_1/ssh/x", "/_taku/tcp//ssh", "/_taku/tcp/m_1/SSH", "/_taku/tcp/../ssh", "/tcp/m_1/ssh", "/_taku/tcp/m_1/"} {
		if _, _, ok := ParseTCPPath(bad); ok {
			t.Errorf("%q accepted", bad)
		}
	}
}
