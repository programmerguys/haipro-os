package supervisor

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

// Slot files: <slots>/<a|b>/manifest.json, manifest.sig (base64 Ed25519 over
// the exact manifest bytes) and the payload the manifest names.
const (
	ManifestSchema = "haipro.slot/1"
	TrustSchema    = "haipro.slot-trust/1"
	ManifestFile   = "manifest.json"
	SignatureFile  = "manifest.sig"
)

// Slots are the two A/B slot names.
var Slots = []string{"a", "b"}

// Manifest describes one slot build.
type Manifest struct {
	Schema        string   `json:"schema"`
	BuildID       string   `json:"buildId"`
	RollbackIndex uint64   `json:"rollbackIndex"`
	KeyID         string   `json:"keyId"`
	Payload       Payload  `json:"payload"`
	Args          []string `json:"args,omitempty"`
}

// Payload is the executable the worker runs from.
type Payload struct {
	Path   string `json:"path"`
	SHA256 string `json:"sha256"`
}

// Trust is the read-only key list (shipped in /system_ext or /product).
type Trust struct {
	Schema string     `json:"schema"`
	Keys   []TrustKey `json:"keys"`
}

// TrustKey is one Ed25519 public key.
type TrustKey struct {
	KeyID     string `json:"keyId"`
	PublicKey string `json:"publicKey"` // base64
}

var (
	buildIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
	payloadPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
)

// KeyID is the stable id of a public key.
func KeyID(pub ed25519.PublicKey) string {
	sum := sha256.Sum256(pub)
	return "ed25519:" + hex.EncodeToString(sum[:8])
}

// LoadTrust reads a trust file.
func LoadTrust(path string) (map[string]ed25519.PublicKey, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("SUPERVISOR_TRUST_UNAVAILABLE: %w", err)
	}
	var t Trust
	if err := json.Unmarshal(raw, &t); err != nil || t.Schema != TrustSchema {
		return nil, errors.New("SUPERVISOR_TRUST_INVALID")
	}
	keys := map[string]ed25519.PublicKey{}
	for _, k := range t.Keys {
		pub, err := base64.StdEncoding.DecodeString(k.PublicKey)
		if err != nil || len(pub) != ed25519.PublicKeySize || KeyID(pub) != k.KeyID {
			return nil, errors.New("SUPERVISOR_TRUST_INVALID")
		}
		keys[k.KeyID] = pub
	}
	if len(keys) == 0 {
		return nil, errors.New("SUPERVISOR_TRUST_EMPTY")
	}
	return keys, nil
}

// Policy is what a manifest must satisfy besides its signature.
type Policy struct {
	Floor      uint64
	Quarantine map[string]bool
}

// Verify checks a slot directory: signature by a trusted key, payload digest,
// rollback floor and quarantine. It returns the manifest and the payload path.
func Verify(dir string, keys map[string]ed25519.PublicKey, policy Policy) (Manifest, string, error) {
	var m Manifest
	raw, err := os.ReadFile(filepath.Join(dir, ManifestFile))
	if err != nil {
		return m, "", errors.New("SUPERVISOR_MANIFEST_MISSING")
	}
	sigText, err := os.ReadFile(filepath.Join(dir, SignatureFile))
	if err != nil {
		return m, "", errors.New("SUPERVISOR_SIGNATURE_MISSING")
	}
	if err := json.Unmarshal(raw, &m); err != nil || m.Schema != ManifestSchema {
		return Manifest{}, "", errors.New("SUPERVISOR_MANIFEST_INVALID")
	}
	pub, ok := keys[m.KeyID]
	sig, decErr := base64.StdEncoding.DecodeString(strings.TrimSpace(string(sigText)))
	if !ok || decErr != nil || !ed25519.Verify(pub, raw, sig) {
		return Manifest{}, "", errors.New("SUPERVISOR_SIGNATURE_INVALID")
	}
	if !buildIDPattern.MatchString(m.BuildID) || !payloadPattern.MatchString(m.Payload.Path) || len(m.Args) > 32 {
		return m, "", errors.New("SUPERVISOR_MANIFEST_INVALID")
	}
	if policy.Quarantine[m.BuildID] {
		return m, "", errors.New("SUPERVISOR_BUILD_QUARANTINED")
	}
	if m.RollbackIndex < policy.Floor {
		return m, "", errors.New("SUPERVISOR_ROLLBACK_INDEX")
	}
	path := filepath.Join(dir, m.Payload.Path)
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() {
		return m, "", errors.New("SUPERVISOR_PAYLOAD_MISSING")
	}
	digest, err := fileSHA256(path)
	if err != nil || digest != strings.ToLower(m.Payload.SHA256) {
		return m, "", errors.New("SUPERVISOR_PAYLOAD_SHA256")
	}
	return m, path, nil
}

func fileSHA256(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// Sign writes manifest.json and manifest.sig for the payload already in dir.
func Sign(dir string, priv ed25519.PrivateKey, buildID string, rollbackIndex uint64, payload string, args []string) (Manifest, error) {
	digest, err := fileSHA256(filepath.Join(dir, payload))
	if err != nil {
		return Manifest{}, err
	}
	m := Manifest{Schema: ManifestSchema, BuildID: buildID, RollbackIndex: rollbackIndex,
		KeyID: KeyID(priv.Public().(ed25519.PublicKey)), Payload: Payload{Path: payload, SHA256: digest}, Args: args}
	raw, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return Manifest{}, err
	}
	if err := writeAtomic(filepath.Join(dir, ManifestFile), raw); err != nil {
		return Manifest{}, err
	}
	sig := base64.StdEncoding.EncodeToString(ed25519.Sign(priv, raw))
	return m, writeAtomic(filepath.Join(dir, SignatureFile), []byte(sig+"\n"))
}

// TrustFor renders a trust file for public keys.
func TrustFor(pubs ...ed25519.PublicKey) []byte {
	t := Trust{Schema: TrustSchema}
	for _, p := range pubs {
		t.Keys = append(t.Keys, TrustKey{KeyID: KeyID(p), PublicKey: base64.StdEncoding.EncodeToString(p)})
	}
	raw, _ := json.MarshalIndent(t, "", "  ")
	return append(raw, '\n')
}

// writeAtomic writes via a temporary file, fsync, rename and directory fsync.
func writeAtomic(path string, data []byte) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, "."+filepath.Base(path)+".*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	defer os.Remove(name)
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(name, path); err != nil {
		return err
	}
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
	return nil
}
