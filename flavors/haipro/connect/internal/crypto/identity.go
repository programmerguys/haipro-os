package crypto

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// Identity is an Ed25519 key pair persisted as owner-only JSON. It is the
// desktop machine identity and the server's session-token signing key.
type Identity struct {
	Private ed25519.PrivateKey
	Public  ed25519.PublicKey
	// KID is the first 16 characters of the public key's SHA-256 thumbprint.
	KID string
}

type identityFile struct {
	Version   int    `json:"version"`
	Algorithm string `json:"algorithm"`
	Seed      string `json:"seed"`
	PublicKey string `json:"publicKey"`
	CreatedAt int64  `json:"createdAt"`
}

// ErrPermissions reports a secret file or directory that group or others can access.
var ErrPermissions = errors.New("SECRET_FILE_PERMISSIONS")

// GenerateIdentity creates a fresh Ed25519 identity.
func GenerateIdentity() (*Identity, error) {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	return newIdentity(priv, pub), nil
}

func newIdentity(priv ed25519.PrivateKey, pub ed25519.PublicKey) *Identity {
	return &Identity{Private: priv, Public: pub, KID: KeyID(pub)}
}

// KeyID is a short stable identifier for an Ed25519 public key.
func KeyID(pub ed25519.PublicKey) string {
	return JWKThumbprintOKP(pub)[:16]
}

// JWKThumbprintOKP is the RFC 7638 thumbprint of an Ed25519 OKP JWK.
func JWKThumbprintOKP(pub ed25519.PublicKey) string {
	canonical := `{"crv":"Ed25519","kty":"OKP","x":"` + B64.EncodeToString(pub) + `"}`
	return sha256B64(canonical)
}

// PublicKeyString encodes the public key as base64url.
func (i *Identity) PublicKeyString() string { return B64.EncodeToString(i.Public) }

// ParseEd25519 decodes a base64url Ed25519 public key.
func ParseEd25519(s string) (ed25519.PublicKey, error) {
	raw, err := B64.DecodeString(s)
	if err != nil || len(raw) != ed25519.PublicKeySize {
		return nil, errors.New("ED25519_PUBLIC_KEY_INVALID")
	}
	return ed25519.PublicKey(raw), nil
}

// CheckPrivate refuses a path that group or others can read or write.
func CheckPrivate(path string) error {
	info, err := os.Stat(path)
	if err != nil {
		return err
	}
	if info.Mode().Perm()&0o077 != 0 {
		return fmt.Errorf("%w: %s is %#o, want 0600", ErrPermissions, path, info.Mode().Perm())
	}
	return nil
}

// LoadIdentity reads an owner-only identity file.
func LoadIdentity(path string) (*Identity, error) {
	if err := CheckPrivate(path); err != nil {
		return nil, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f identityFile
	if err := json.Unmarshal(data, &f); err != nil || f.Algorithm != "Ed25519" {
		return nil, errors.New("IDENTITY_FILE_INVALID")
	}
	seed, err := B64.DecodeString(f.Seed)
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, errors.New("IDENTITY_FILE_INVALID")
	}
	priv := ed25519.NewKeyFromSeed(seed)
	pub := priv.Public().(ed25519.PublicKey)
	if f.PublicKey != "" && f.PublicKey != B64.EncodeToString(pub) {
		return nil, errors.New("IDENTITY_FILE_INVALID")
	}
	return newIdentity(priv, pub), nil
}

// Save writes the identity atomically with mode 0600 in a 0700 directory.
// It refuses to overwrite an existing file.
func (i *Identity) Save(path string) error {
	if _, err := os.Stat(path); err == nil {
		return fmt.Errorf("IDENTITY_EXISTS: %s", path)
	}
	data, err := json.MarshalIndent(identityFile{
		Version: 1, Algorithm: "Ed25519", Seed: B64.EncodeToString(i.Private.Seed()),
		PublicKey: i.PublicKeyString(), CreatedAt: time.Now().Unix(),
	}, "", "  ")
	if err != nil {
		return err
	}
	return WriteFileAtomic(path, append(data, '\n'))
}

// LoadOrCreateIdentity loads path, creating a new identity there when absent.
func LoadOrCreateIdentity(path string) (*Identity, error) {
	if _, err := os.Stat(path); errors.Is(err, os.ErrNotExist) {
		id, err := GenerateIdentity()
		if err != nil {
			return nil, err
		}
		if err := id.Save(path); err != nil {
			return nil, err
		}
		return id, nil
	}
	return LoadIdentity(path)
}

// WriteFileAtomic writes data to path through a 0600 temp file in the same
// 0700 directory, fsyncs it and renames it into place.
func WriteFileAtomic(path string, data []byte) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, "."+filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	ok := false
	defer func() {
		if !ok {
			_ = os.Remove(name)
		}
	}()
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(name, path); err != nil {
		return err
	}
	ok = true
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		d.Close()
	}
	return nil
}
