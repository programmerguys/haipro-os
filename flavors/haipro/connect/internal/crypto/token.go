package crypto

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/json"
	"net/http"
	"strings"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// DefaultSessionTTL is the machine session lifetime the phone expects (900 s).
const DefaultSessionTTL = 15 * time.Minute

// SessionClaims are the claims of a machine session token: an EdDSA JWT the
// control plane signs and both the relay and the desktop gate verify. It is
// sender-constrained to the phone's device key through cnf.jkt.
type SessionClaims struct {
	Issuer    string `json:"iss"`
	Subject   string `json:"sub"` // machine ID
	Audience  string `json:"aud"` // tunnel origin
	Target    string `json:"tgt"`
	ClientKey string `json:"cid"`
	Account   string `json:"acc"`
	IssuedAt  int64  `json:"iat"`
	ExpiresAt int64  `json:"exp"`
	ID        string `json:"jti"`
	Confirm   struct {
		JKT string `json:"jkt"`
	} `json:"cnf"`
}

type tokenHeader struct {
	Alg string `json:"alg"`
	Typ string `json:"typ"`
	KID string `json:"kid"`
}

// sha256B64 is base64url(SHA-256(s)).
func sha256B64(s string) string {
	sum := sha256.Sum256([]byte(s))
	return B64.EncodeToString(sum[:])
}

// IssueSession signs claims with the server identity.
func IssueSession(id *Identity, claims SessionClaims) (string, error) {
	header, _ := json.Marshal(tokenHeader{Alg: "EdDSA", Typ: "at+jwt", KID: id.KID})
	body, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	input := B64.EncodeToString(header) + "." + B64.EncodeToString(body)
	return input + "." + B64.EncodeToString(ed25519.Sign(id.Private, []byte(input))), nil
}

// VerifySession checks the signature, typ/alg/kid, expiry (with leeway for
// clock drift on iat only) and audience; it returns the claims.
func VerifySession(pub ed25519.PublicKey, token, audience string, now time.Time) (*SessionClaims, error) {
	bad := protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "session token invalid")
	parts := strings.Split(token, ".")
	if len(parts) != 3 || len(token) > 8192 {
		return nil, bad
	}
	rawHeader, err1 := B64.DecodeString(parts[0])
	rawClaims, err2 := B64.DecodeString(parts[1])
	sig, err3 := B64.DecodeString(parts[2])
	if err1 != nil || err2 != nil || err3 != nil {
		return nil, bad
	}
	var header tokenHeader
	if json.Unmarshal(rawHeader, &header) != nil || header.Alg != "EdDSA" || header.Typ != "at+jwt" || header.KID != KeyID(pub) {
		return nil, bad
	}
	if !ed25519.Verify(pub, []byte(parts[0]+"."+parts[1]), sig) {
		return nil, bad
	}
	var claims SessionClaims
	if json.Unmarshal(rawClaims, &claims) != nil || claims.Confirm.JKT == "" || claims.Subject == "" || claims.ID == "" {
		return nil, bad
	}
	if now.Unix() >= claims.ExpiresAt {
		return nil, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "session expired")
	}
	if claims.IssuedAt > now.Add(DefaultSkew).Unix() {
		return nil, bad
	}
	if audience != "" && claims.Audience != audience {
		return nil, protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "session audience")
	}
	return &claims, nil
}
