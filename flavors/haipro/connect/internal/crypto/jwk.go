// Package crypto holds the HaiPro Connect security primitives: P-256 JWKs and
// RFC 7638 thumbprints, RFC 9449 DPoP proofs (ES256), Ed25519 machine
// identities and EdDSA machine session tokens.
//
// Every wire format here matches the phone client in
// system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java.
package crypto

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"encoding/base64"
	"errors"
	"math/big"
)

// B64 is base64url without padding, the only encoding JOSE uses.
var B64 = base64.RawURLEncoding

// JWK is a public EC P-256 key: {"kty":"EC","crv":"P-256","x","y"}.
type JWK struct {
	Kty string `json:"kty"`
	Crv string `json:"crv"`
	X   string `json:"x"`
	Y   string `json:"y"`
	// D is never accepted: a JWK carrying a private part is refused.
	D string `json:"d,omitempty"`
}

// ErrInvalidJWK reports a JWK that is not a public P-256 key on the curve.
var ErrInvalidJWK = errors.New("JWK_INVALID")

// PublicKey parses the JWK, requiring 32-byte unpadded coordinates on P-256
// and no private member.
func (j JWK) PublicKey() (*ecdsa.PublicKey, error) {
	if j.Kty != "EC" || j.Crv != "P-256" || j.D != "" {
		return nil, ErrInvalidJWK
	}
	x, err := B64.DecodeString(j.X)
	if err != nil || len(x) != 32 {
		return nil, ErrInvalidJWK
	}
	y, err := B64.DecodeString(j.Y)
	if err != nil || len(y) != 32 {
		return nil, ErrInvalidJWK
	}
	key := &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(x), Y: new(big.Int).SetBytes(y)}
	// Reject points off the curve (invalid-curve attacks) via the ECDH conversion check.
	if _, err := key.ECDH(); err != nil {
		return nil, ErrInvalidJWK
	}
	return key, nil
}

// Thumbprint is the RFC 7638 SHA-256 thumbprint (the DPoP "jkt"), computed
// over the required members in lexicographic order, exactly as the phone does.
func (j JWK) Thumbprint() string {
	canonical := `{"crv":"` + j.Crv + `","kty":"` + j.Kty + `","x":"` + j.X + `","y":"` + j.Y + `"}`
	return sha256B64(canonical)
}

// PublicJWK encodes a P-256 public key with fixed 32-byte coordinates.
func PublicJWK(key *ecdsa.PublicKey) JWK {
	x := make([]byte, 32)
	y := make([]byte, 32)
	key.X.FillBytes(x)
	key.Y.FillBytes(y)
	return JWK{Kty: "EC", Crv: "P-256", X: B64.EncodeToString(x), Y: B64.EncodeToString(y)}
}
