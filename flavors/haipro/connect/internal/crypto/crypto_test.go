package crypto

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

func TestHTUMatchesPhoneNormalization(t *testing.T) {
	cases := map[string]string{
		"HTTPS://Mac.Example.COM:443/v1/Events?after=2#x": "https://mac.example.com/v1/Events",
		"https://connect.example.com":                     "https://connect.example.com/",
		"https://connect.example.com:8443/a%20b":          "https://connect.example.com:8443/a%20b",
		"http://127.0.0.1:80/x":                           "http://127.0.0.1/x",
		"https://[::1]:9443/p":                            "https://[::1]:9443/p",
	}
	for in, want := range cases {
		got, err := HTU(in)
		if err != nil || got != want {
			t.Errorf("HTU(%q) = %q, %v; want %q", in, got, err, want)
		}
	}
	if _, err := HTU("/relative"); err == nil {
		t.Error("relative URL must fail")
	}
	if RawPath("/v1/events?after=1") != "/v1/events" || RawPath("") != "/" {
		t.Error("RawPath")
	}
}

func TestThumbprintFormula(t *testing.T) {
	// Same canonical form as ConnectRelayTransport.thumbprint (RFC 7638, members sorted).
	j := JWK{Kty: "EC", Crv: "P-256", X: "AAAA", Y: "BBBB"}
	if j.Thumbprint() != sha256B64(`{"crv":"P-256","kty":"EC","x":"AAAA","y":"BBBB"}`) {
		t.Fatal("thumbprint canonical form")
	}
	if ATH("token") != sha256B64("token") {
		t.Fatal("ath")
	}
}

func newKey(t *testing.T) *ecdsa.PrivateKey {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func TestJWKValidation(t *testing.T) {
	k := newKey(t)
	j := PublicJWK(&k.PublicKey)
	if pub, err := j.PublicKey(); err != nil || !pub.Equal(&k.PublicKey) {
		t.Fatalf("round trip: %v", err)
	}
	bad := []JWK{
		{Kty: "RSA", Crv: "P-256", X: j.X, Y: j.Y},
		{Kty: "EC", Crv: "P-384", X: j.X, Y: j.Y},
		{Kty: "EC", Crv: "P-256", X: j.X, Y: j.Y, D: "secret"},
		{Kty: "EC", Crv: "P-256", X: j.X + "=", Y: j.Y},
		{Kty: "EC", Crv: "P-256", X: B64.EncodeToString(make([]byte, 31)), Y: j.Y},
		{Kty: "EC", Crv: "P-256", X: j.X, Y: j.X}, // off the curve
	}
	for i, b := range bad {
		if _, err := b.PublicKey(); err == nil {
			t.Errorf("bad JWK %d accepted", i)
		}
	}
}

func verifier(now time.Time) *Verifier {
	return &Verifier{Skew: DefaultSkew, Replay: NewReplayCache(100), Now: func() time.Time { return now }}
}

func TestProofVerification(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	k := newKey(t)
	url := "https://relay.example.com/v1/tasks/dispatch?x=1"
	htu, _ := HTU(url)
	token := "header.claims.sig"
	proof, err := SignProof(k, "post", url, token, now)
	if err != nil {
		t.Fatal(err)
	}
	v := verifier(now)
	want := Expect{Method: "POST", HTU: htu, AccessToken: token, JKT: PublicJWK(&k.PublicKey).Thumbprint()}
	p, err := v.Verify(proof, want)
	if err != nil || p.Claims.HTM != "POST" || p.Claims.ATH != ATH(token) {
		t.Fatalf("valid proof: %v", err)
	}
	if _, err := v.Verify(proof, want); protocol.CodeOf(err) != protocol.CodeReplay {
		t.Fatalf("replay: %v", err)
	}
	check := func(name string, proof string, want Expect, code string) {
		t.Helper()
		if _, err := verifier(now).Verify(proof, want); protocol.CodeOf(err) != code {
			t.Errorf("%s: got %v, want %s", name, err, code)
		}
	}
	fresh := func(method, u, tok string, at time.Time) string {
		p, _ := SignProof(k, method, u, tok, at)
		return p
	}
	check("htm", fresh("GET", url, token, now), want, protocol.CodeUnauthorized)
	check("htu", fresh("POST", "https://relay.example.com/other", token, now), want, protocol.CodeUnauthorized)
	check("ath", fresh("POST", url, "other", now), want, protocol.CodeUnauthorized)
	check("ath missing", fresh("POST", url, "", now), want, protocol.CodeUnauthorized)
	noTok := want
	noTok.AccessToken = ""
	check("ath present without token", fresh("POST", url, token, now), noTok, protocol.CodeUnauthorized)
	check("old iat", fresh("POST", url, token, now.Add(-61*time.Second)), want, protocol.CodeClockSkew)
	check("future iat", fresh("POST", url, token, now.Add(61*time.Second)), want, protocol.CodeClockSkew)
	other := want
	other.JKT = "someone-else"
	check("jkt", fresh("POST", url, token, now), other, protocol.CodeUnauthorized)
	parts := strings.Split(fresh("POST", url, token, now), ".")
	sig, _ := B64.DecodeString(parts[2])
	sig[5] ^= 1
	check("signature", parts[0]+"."+parts[1]+"."+B64.EncodeToString(sig), want, protocol.CodeUnauthorized)
	// Swap claims under a valid header: signature no longer matches.
	claims, _ := json.Marshal(ProofClaims{HTM: "POST", HTU: htu, IAT: now.Unix(), JTI: "abcdefghijkl", ATH: ATH(token)})
	check("claims swap", parts[0]+"."+B64.EncodeToString(claims)+"."+parts[2], want, protocol.CodeUnauthorized)
	// Header with alg none / wrong typ.
	hdr, _ := json.Marshal(map[string]any{"typ": "jwt", "alg": "ES256", "jwk": PublicJWK(&k.PublicKey)})
	check("typ", B64.EncodeToString(hdr)+"."+parts[1]+"."+parts[2], want, protocol.CodeUnauthorized)
	check("empty", "", want, protocol.CodeUnauthorized)
	check("garbage", "a.b", want, protocol.CodeUnauthorized)
	check("huge", strings.Repeat("a", MaxProofBytes+1), want, protocol.CodeUnauthorized)
}

func TestReplayCacheFailsClosed(t *testing.T) {
	now := time.Unix(100, 0)
	c := NewReplayCache(2)
	c.now = func() time.Time { return now }
	if !c.Add("a", now.Add(time.Second)) || !c.Add("b", now.Add(time.Second)) {
		t.Fatal("adds")
	}
	if c.Add("c", now.Add(time.Second)) {
		t.Fatal("full cache must refuse rather than forget live entries")
	}
	now = now.Add(2 * time.Second)
	if !c.Add("c", now.Add(time.Second)) || !c.Add("a", now.Add(time.Second)) {
		t.Fatal("expired entries are evicted and may be reused")
	}
}

func TestIdentityFiles(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "d")
	path := filepath.Join(dir, "identity.json")
	id, err := LoadOrCreateIdentity(path)
	if err != nil {
		t.Fatal(err)
	}
	info, _ := os.Stat(path)
	dinfo, _ := os.Stat(dir)
	if info.Mode().Perm() != 0o600 || dinfo.Mode().Perm() != 0o700 {
		t.Fatalf("modes %v %v", info.Mode(), dinfo.Mode())
	}
	again, err := LoadIdentity(path)
	if err != nil || !again.Public.Equal(id.Public) || again.KID != id.KID || len(id.KID) != 16 {
		t.Fatalf("reload: %v", err)
	}
	if err := id.Save(path); err == nil {
		t.Fatal("Save must not overwrite an identity")
	}
	if err := os.Chmod(path, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadIdentity(path); err == nil {
		t.Fatal("a group/other-readable identity must be refused")
	}
	if _, err := ParseEd25519(id.PublicKeyString()); err != nil {
		t.Fatal(err)
	}
	if _, err := ParseEd25519("short"); err == nil {
		t.Fatal("short key accepted")
	}
	entries, _ := os.ReadDir(dir)
	for _, e := range entries {
		if strings.Contains(e.Name(), ".tmp-") {
			t.Fatalf("temp file left behind: %s", e.Name())
		}
	}
}

func TestSessionTokens(t *testing.T) {
	id, _ := GenerateIdentity()
	now := time.Unix(1_800_000_000, 0)
	claims := SessionClaims{Issuer: "https://connect.example.com", Subject: "m_1", Audience: "https://connect.example.com", Target: "haipro",
		ClientKey: "ck_1", Account: "acct_1", IssuedAt: now.Unix(), ExpiresAt: now.Add(DefaultSessionTTL).Unix(), ID: "ms_1"}
	claims.Confirm.JKT = "jkt"
	token, err := IssueSession(id, claims)
	if err != nil || !protocol.ValidToken(token) {
		t.Fatalf("issue: %v", err)
	}
	got, err := VerifySession(id.Public, token, "https://connect.example.com", now)
	if err != nil || got.Subject != "m_1" || got.Confirm.JKT != "jkt" || got.Target != "haipro" {
		t.Fatalf("verify: %v", err)
	}
	if _, err := VerifySession(id.Public, token, "", now.Add(DefaultSessionTTL)); err == nil {
		t.Fatal("expired token accepted")
	}
	if _, err := VerifySession(id.Public, token, "https://other.example.com", now); err == nil {
		t.Fatal("wrong audience accepted")
	}
	other, _ := GenerateIdentity()
	if _, err := VerifySession(other.Public, token, "", now); err == nil {
		t.Fatal("wrong key accepted")
	}
	parts := strings.Split(token, ".")
	forged, _ := json.Marshal(map[string]any{"sub": "m_2", "exp": now.Add(time.Hour).Unix(), "jti": "x", "cnf": map[string]string{"jkt": "jkt"}})
	if _, err := VerifySession(id.Public, parts[0]+"."+B64.EncodeToString(forged)+"."+parts[2], "", now); err == nil {
		t.Fatal("forged claims accepted")
	}
}

func TestClientKeyFiles(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "client-key.json")
	key, created, err := LoadOrCreateClientKey(path)
	if err != nil || !created {
		t.Fatalf("create: %v %v", created, err)
	}
	if err := CheckPrivate(path); err != nil {
		t.Fatal(err)
	}
	again, created, err := LoadOrCreateClientKey(path)
	if err != nil || created || again.D.Cmp(key.D) != 0 || PublicJWK(&again.PublicKey) != PublicJWK(&key.PublicKey) {
		t.Fatalf("reload: %v %v", created, err)
	}
	if err := SaveClientKey(path, key); err == nil {
		t.Fatal("client key overwritten")
	}
	// A private scalar that does not match the stored public key is refused.
	other, _ := GenerateClientKey()
	var f map[string]any
	data, _ := os.ReadFile(path)
	_ = json.Unmarshal(data, &f)
	d := make([]byte, 32)
	other.D.FillBytes(d)
	f["d"] = B64.EncodeToString(d)
	data, _ = json.Marshal(f)
	_ = WriteFileAtomic(path, data)
	if _, err := LoadClientKey(path); err == nil {
		t.Fatal("mismatched client key accepted")
	}
	_ = os.Chmod(path, 0o644)
	if _, err := LoadClientKey(path); err == nil {
		t.Fatal("loose client key file accepted")
	}
}
