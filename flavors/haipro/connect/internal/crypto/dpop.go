package crypto

import (
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"math/big"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// DefaultSkew is how far a proof's iat may be from the verifier's clock.
const DefaultSkew = 60 * time.Second

// MaxProofBytes bounds a DPoP header value before any parsing.
const MaxProofBytes = 4096

// HTU normalizes a URL the way the phone computes the "htu" claim (RFC 9449):
// lowercase scheme and host, the port only when not the scheme's default, the
// raw (escaped) path or "/", and no query or fragment.
func HTU(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme == "" || u.Host == "" {
		return "", protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "invalid URL")
	}
	scheme := strings.ToLower(u.Scheme)
	host := strings.ToLower(u.Hostname())
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	port := u.Port()
	if (scheme == "https" && port == "443") || (scheme == "http" && port == "80") {
		port = ""
	}
	path := u.EscapedPath()
	if path == "" {
		path = "/"
	}
	out := scheme + "://" + host
	if port != "" {
		out += ":" + port
	}
	return out + path, nil
}

// RawPath returns the escaped path of a request URI exactly as sent (no
// query), the form the phone signs in htu.
func RawPath(requestURI string) string {
	if i := strings.IndexByte(requestURI, '?'); i >= 0 {
		requestURI = requestURI[:i]
	}
	if requestURI == "" {
		return "/"
	}
	return requestURI
}

// ATH is base64url(SHA-256(ASCII(token))).
func ATH(token string) string {
	sum := sha256.Sum256([]byte(token))
	return B64.EncodeToString(sum[:])
}

type proofHeader struct {
	Typ string `json:"typ"`
	Alg string `json:"alg"`
	JWK *JWK   `json:"jwk"`
}

// ProofClaims are the DPoP claims the phone sends.
type ProofClaims struct {
	HTM string `json:"htm"`
	HTU string `json:"htu"`
	IAT int64  `json:"iat"`
	JTI string `json:"jti"`
	ATH string `json:"ath,omitempty"`
}

// Expect is what a proof must be bound to.
type Expect struct {
	Method      string // uppercase HTTP method
	HTU         string // normalized target URI (see HTU)
	AccessToken string // "" for the exchange (no ath allowed), else ath must match
	JKT         string // optional: required key thumbprint (cnf.jkt of the token)
}

// Proof is a verified DPoP proof.
type Proof struct {
	JWK    JWK
	JKT    string
	Claims ProofClaims
}

// Verifier checks DPoP proofs and rejects replays.
type Verifier struct {
	Skew   time.Duration
	Replay *ReplayCache
	Now    func() time.Time
}

// NewVerifier returns a verifier with the default skew and its own replay cache.
func NewVerifier() *Verifier {
	return &Verifier{Skew: DefaultSkew, Replay: NewReplayCache(100_000), Now: time.Now}
}

func unauthorized(msg string) error {
	return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "%s", msg)
}

// Verify checks a compact DPoP proof: typ/alg, public P-256 JWK, ES256 (P1363)
// signature, htm, htu, iat window, ath binding, optional jkt pinning and jti
// replay (recorded only after every other check passed).
func (v *Verifier) Verify(proof string, want Expect) (*Proof, error) {
	if proof == "" || len(proof) > MaxProofBytes {
		return nil, unauthorized("DPoP proof missing")
	}
	parts := strings.Split(proof, ".")
	if len(parts) != 3 {
		return nil, unauthorized("DPoP proof malformed")
	}
	rawHeader, err1 := B64.DecodeString(parts[0])
	rawClaims, err2 := B64.DecodeString(parts[1])
	sig, err3 := B64.DecodeString(parts[2])
	if err1 != nil || err2 != nil || err3 != nil {
		return nil, unauthorized("DPoP proof encoding")
	}
	var header proofHeader
	if json.Unmarshal(rawHeader, &header) != nil || header.Typ != "dpop+jwt" || header.Alg != "ES256" || header.JWK == nil {
		return nil, unauthorized("DPoP header")
	}
	key, err := header.JWK.PublicKey()
	if err != nil {
		return nil, unauthorized("DPoP jwk")
	}
	if len(sig) != 64 {
		return nil, unauthorized("DPoP signature size")
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if !ecdsa.Verify(key, digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		return nil, unauthorized("DPoP signature")
	}
	var claims ProofClaims
	if json.Unmarshal(rawClaims, &claims) != nil {
		return nil, unauthorized("DPoP claims")
	}
	if claims.HTM != want.Method {
		return nil, unauthorized("DPoP htm")
	}
	if claims.HTU != want.HTU {
		return nil, unauthorized("DPoP htu")
	}
	now := v.now()
	skew := v.Skew
	if skew <= 0 {
		skew = DefaultSkew
	}
	iat := time.Unix(claims.IAT, 0)
	if iat.Before(now.Add(-skew)) || iat.After(now.Add(skew)) {
		return nil, protocol.Errorf(http.StatusUnauthorized, protocol.CodeClockSkew, "DPoP iat outside %s", skew)
	}
	if want.AccessToken == "" {
		if claims.ATH != "" {
			return nil, unauthorized("DPoP ath without a token")
		}
	} else if claims.ATH != ATH(want.AccessToken) {
		return nil, unauthorized("DPoP ath")
	}
	jkt := header.JWK.Thumbprint()
	if want.JKT != "" && jkt != want.JKT {
		return nil, unauthorized("DPoP key does not match the session")
	}
	if len(claims.JTI) < 8 || len(claims.JTI) > 128 {
		return nil, unauthorized("DPoP jti")
	}
	if v.Replay != nil && !v.Replay.Add(jkt+"|"+claims.JTI, now.Add(2*skew)) {
		return nil, protocol.Errorf(http.StatusUnauthorized, protocol.CodeReplay, "DPoP jti already used")
	}
	return &Proof{JWK: *header.JWK, JKT: jkt, Claims: claims}, nil
}

func (v *Verifier) now() time.Time {
	if v.Now != nil {
		return v.Now()
	}
	return time.Now()
}

// SignProof builds a DPoP proof exactly like the phone (used by tests and Go clients).
func SignProof(key *ecdsa.PrivateKey, method, rawURL, accessToken string, now time.Time) (string, error) {
	htu, err := HTU(rawURL)
	if err != nil {
		return "", err
	}
	jwk := PublicJWK(&key.PublicKey)
	header, _ := json.Marshal(proofHeader{Typ: "dpop+jwt", Alg: "ES256", JWK: &jwk})
	nonce := make([]byte, 16)
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	claims := ProofClaims{HTM: strings.ToUpper(method), HTU: htu, IAT: now.Unix(), JTI: B64.EncodeToString(nonce)}
	if accessToken != "" {
		claims.ATH = ATH(accessToken)
	}
	body, _ := json.Marshal(claims)
	input := B64.EncodeToString(header) + "." + B64.EncodeToString(body)
	digest := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, key, digest[:])
	if err != nil {
		return "", err
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	return input + "." + B64.EncodeToString(sig), nil
}
