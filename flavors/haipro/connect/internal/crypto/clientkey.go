package crypto

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"os"
	"time"
)

// A client key is the P-256 DPoP key a Go client (haipro-connect proxy)
// registers with the control plane, the same kind of key the phone keeps in
// its keystore. Its file holds the private scalar, so it is owner-only.

type clientKeyFile struct {
	Version   int    `json:"version"`
	Kty       string `json:"kty"`
	Crv       string `json:"crv"`
	X         string `json:"x"`
	Y         string `json:"y"`
	D         string `json:"d"`
	CreatedAt int64  `json:"createdAt"`
}

// ErrClientKeyInvalid reports an unreadable or inconsistent client key file.
var ErrClientKeyInvalid = errors.New("CLIENT_KEY_FILE_INVALID")

// GenerateClientKey creates a new P-256 key.
func GenerateClientKey() (*ecdsa.PrivateKey, error) {
	return ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
}

// SaveClientKey writes a new client key file (0600); it never overwrites one.
func SaveClientKey(path string, key *ecdsa.PrivateKey) error {
	if _, err := os.Stat(path); err == nil {
		return fmt.Errorf("CLIENT_KEY_EXISTS: %s", path)
	}
	jwk := PublicJWK(&key.PublicKey)
	d := make([]byte, 32)
	key.D.FillBytes(d)
	data, err := json.MarshalIndent(clientKeyFile{Version: 1, Kty: jwk.Kty, Crv: jwk.Crv, X: jwk.X, Y: jwk.Y, D: B64.EncodeToString(d),
		CreatedAt: time.Now().Unix()}, "", "  ")
	if err != nil {
		return err
	}
	return WriteFileAtomic(path, append(data, '\n'))
}

// LoadClientKey reads an owner-only client key file and checks that the
// private scalar matches the stored public key.
func LoadClientKey(path string) (*ecdsa.PrivateKey, error) {
	if err := CheckPrivate(path); err != nil {
		return nil, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f clientKeyFile
	if json.Unmarshal(data, &f) != nil || f.Version != 1 {
		return nil, ErrClientKeyInvalid
	}
	pub, err := JWK{Kty: f.Kty, Crv: f.Crv, X: f.X, Y: f.Y}.PublicKey()
	if err != nil {
		return nil, ErrClientKeyInvalid
	}
	d, err := B64.DecodeString(f.D)
	if err != nil || len(d) != 32 {
		return nil, ErrClientKeyInvalid
	}
	priv, err := ecdh.P256().NewPrivateKey(d)
	if err != nil {
		return nil, ErrClientKeyInvalid
	}
	x, y := make([]byte, 32), make([]byte, 32)
	pub.X.FillBytes(x)
	pub.Y.FillBytes(y)
	if !bytes.Equal(priv.PublicKey().Bytes(), append(append([]byte{4}, x...), y...)) {
		return nil, ErrClientKeyInvalid
	}
	return &ecdsa.PrivateKey{PublicKey: *pub, D: new(big.Int).SetBytes(d)}, nil
}

// LoadOrCreateClientKey loads the key at path, creating it on first use.
func LoadOrCreateClientKey(path string) (key *ecdsa.PrivateKey, created bool, err error) {
	if _, statErr := os.Stat(path); errors.Is(statErr, os.ErrNotExist) {
		key, err = GenerateClientKey()
		if err != nil {
			return nil, false, err
		}
		if err = SaveClientKey(path, key); err != nil {
			return nil, false, err
		}
		return key, true, nil
	}
	key, err = LoadClientKey(path)
	return key, false, err
}
