// Package store persists the control plane's registry (accounts, phone client
// keys, machines and revocations) as one owner-only JSON file written
// atomically. There is no external database: a single self-hosted server
// owns the file.
package store

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"sort"
	"sync"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
)

// Version is the state file schema version.
const Version = 1

// Account owns client keys and machines. Only a SHA-256 of its bearer token is stored.
type Account struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	TokenHash string `json:"tokenHash"`
	CreatedAt int64  `json:"createdAt"`
	RevokedAt int64  `json:"revokedAt,omitempty"`
}

// ClientKey is a phone's registered P-256 device key.
type ClientKey struct {
	ID          string     `json:"id"`
	AccountID   string     `json:"accountId"`
	JKT         string     `json:"jkt"`
	JWK         crypto.JWK `json:"jwk"`
	Platform    string     `json:"platform"`
	DeviceLabel string     `json:"deviceLabel"`
	CreatedAt   int64      `json:"createdAt"`
	RevokedAt   int64      `json:"revokedAt,omitempty"`
}

// Machine is a registered desktop and its Ed25519 identity.
type Machine struct {
	ID         string   `json:"id"`
	AccountID  string   `json:"accountId"`
	Name       string   `json:"name"`
	PublicKey  string   `json:"publicKey"`
	Targets    []string `json:"targets"`
	CreatedAt  int64    `json:"createdAt"`
	LastSeenAt int64    `json:"lastSeenAt,omitempty"`
	RevokedAt  int64    `json:"revokedAt,omitempty"`
}

type state struct {
	Version    int                   `json:"version"`
	Accounts   map[string]*Account   `json:"accounts"`
	ClientKeys map[string]*ClientKey `json:"clientKeys"`
	Machines   map[string]*Machine   `json:"machines"`
	// RevokedSessions maps a session token jti to its expiry (Unix seconds).
	RevokedSessions map[string]int64 `json:"revokedSessions"`
}

// Store is the registry. All methods are safe for concurrent use; every
// mutation is persisted before it returns.
type Store struct {
	mu   sync.Mutex
	path string
	s    state
	now  func() time.Time
	// seen is the state file as last read or written, to notice other writers.
	seen fileStamp
}

// ErrNotFound reports a missing record.
var ErrNotFound = errors.New("NOT_FOUND")

// Open loads path (refusing group/other access) or starts an empty registry.
func Open(path string) (*Store, error) {
	st := &Store{path: path, now: time.Now}
	if err := st.load(); err != nil {
		return nil, err
	}
	return st, nil
}

// load replaces the in-memory state with the file's content (or an empty registry).
func (st *Store) load() error {
	next := state{Version: Version}
	stamp, err := stampOf(st.path)
	data, rerr := os.ReadFile(st.path)
	switch {
	case errors.Is(rerr, os.ErrNotExist):
	case rerr != nil:
		return rerr
	default:
		if err := crypto.CheckPrivate(st.path); err != nil {
			return err
		}
		if err := json.Unmarshal(data, &next); err != nil {
			return fmt.Errorf("STATE_FILE_INVALID: %w", err)
		}
		if next.Version != Version {
			return fmt.Errorf("STATE_FILE_VERSION: %d", next.Version)
		}
	}
	if next.Accounts == nil {
		next.Accounts = map[string]*Account{}
	}
	if next.ClientKeys == nil {
		next.ClientKeys = map[string]*ClientKey{}
	}
	if next.Machines == nil {
		next.Machines = map[string]*Machine{}
	}
	if next.RevokedSessions == nil {
		next.RevokedSessions = map[string]int64{}
	}
	st.s = next
	if err == nil {
		st.seen = stamp
	} else {
		st.seen = fileStamp{}
	}
	return nil
}

// refreshLocked reloads the file when another process (the admin CLI) changed it.
func (st *Store) refreshLocked() {
	stamp, err := stampOf(st.path)
	if err != nil || stamp == st.seen {
		return
	}
	_ = st.load() // A broken file keeps the last good state in memory.
}

// beginWriteLocked takes the cross-process file lock and reloads foreign
// changes before a mutation; the returned func releases the lock.
func (st *Store) beginWriteLocked() func() {
	unlock := lockFile(st.path + ".lock")
	st.refreshLocked()
	return unlock
}

type fileStamp struct {
	mod  int64
	size int64
}

func stampOf(path string) (fileStamp, error) {
	info, err := os.Stat(path)
	if err != nil {
		return fileStamp{}, err
	}
	return fileStamp{mod: info.ModTime().UnixNano(), size: info.Size()}, nil
}

// SetClock replaces the clock (tests).
func (st *Store) SetClock(now func() time.Time) { st.now = now }

func (st *Store) saveLocked() error {
	data, err := json.MarshalIndent(st.s, "", "  ")
	if err != nil {
		return err
	}
	if err := crypto.WriteFileAtomic(st.path, append(data, '\n')); err != nil {
		return err
	}
	if stamp, err := stampOf(st.path); err == nil {
		st.seen = stamp
	}
	return nil
}

// RandomID returns prefix + 12 random bytes in hex.
func RandomID(prefix string) string {
	b := make([]byte, 12)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return prefix + hex.EncodeToString(b)
}

// HashToken is the stored form of an account bearer token.
func HashToken(token string) string {
	sum := sha256.Sum256([]byte("haipro-connect-account\n" + token))
	return hex.EncodeToString(sum[:])
}

// CreateAccount adds an account and returns it with its bearer token, which is shown once.
func (st *Store) CreateAccount(name string) (*Account, string, error) {
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return nil, "", err
	}
	token := "hpc_" + crypto.B64.EncodeToString(raw)
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	acct := &Account{ID: RandomID("acct_"), Name: name, TokenHash: HashToken(token), CreatedAt: st.now().Unix()}
	st.s.Accounts[acct.ID] = acct
	if err := st.saveLocked(); err != nil {
		delete(st.s.Accounts, acct.ID)
		return nil, "", err
	}
	copy := *acct
	return &copy, token, nil
}

// AccountByToken authenticates a bearer token (constant-time hash compare).
func (st *Store) AccountByToken(token string) (*Account, bool) {
	want := HashToken(token)
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	var found *Account
	for _, a := range st.s.Accounts {
		if subtle.ConstantTimeCompare([]byte(a.TokenHash), []byte(want)) == 1 && a.RevokedAt == 0 {
			found = a
		}
	}
	if found == nil {
		return nil, false
	}
	copy := *found
	return &copy, true
}

// Accounts lists accounts (token hashes omitted).
func (st *Store) Accounts() []Account {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	out := make([]Account, 0, len(st.s.Accounts))
	for _, a := range st.s.Accounts {
		c := *a
		c.TokenHash = ""
		out = append(out, c)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt < out[j].CreatedAt || (out[i].CreatedAt == out[j].CreatedAt && out[i].ID < out[j].ID)
	})
	return out
}

// RevokeAccount disables an account's token.
func (st *Store) RevokeAccount(id string) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	a, ok := st.s.Accounts[id]
	if !ok {
		return ErrNotFound
	}
	if a.RevokedAt == 0 {
		a.RevokedAt = st.now().Unix()
	}
	return st.saveLocked()
}

// UpsertClientKey registers a phone key for an account, idempotent on its
// thumbprint. A revoked key stays revoked: re-registering it is refused.
func (st *Store) UpsertClientKey(accountID string, jwk crypto.JWK, platform, label string) (*ClientKey, error) {
	jkt := jwk.Thumbprint()
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	for _, k := range st.s.ClientKeys {
		if k.AccountID == accountID && k.JKT == jkt {
			if k.RevokedAt != 0 {
				return nil, errors.New("CLIENT_KEY_REVOKED")
			}
			k.DeviceLabel, k.Platform = label, platform
			if err := st.saveLocked(); err != nil {
				return nil, err
			}
			c := *k
			return &c, nil
		}
	}
	k := &ClientKey{ID: RandomID("ck_"), AccountID: accountID, JKT: jkt, JWK: jwk, Platform: platform, DeviceLabel: label, CreatedAt: st.now().Unix()}
	st.s.ClientKeys[k.ID] = k
	if err := st.saveLocked(); err != nil {
		delete(st.s.ClientKeys, k.ID)
		return nil, err
	}
	c := *k
	return &c, nil
}

// ClientKey returns one key.
func (st *Store) ClientKey(id string) (*ClientKey, bool) {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	k, ok := st.s.ClientKeys[id]
	if !ok {
		return nil, false
	}
	c := *k
	return &c, true
}

// ClientKeys lists an account's keys ("" lists all).
func (st *Store) ClientKeys(accountID string) []ClientKey {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	var out []ClientKey
	for _, k := range st.s.ClientKeys {
		if accountID == "" || k.AccountID == accountID {
			out = append(out, *k)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	return out
}

// RevokeClientKey revokes a phone key; every session bound to it stops working.
func (st *Store) RevokeClientKey(accountID, id string) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	k, ok := st.s.ClientKeys[id]
	if !ok || (accountID != "" && k.AccountID != accountID) {
		return ErrNotFound
	}
	if k.RevokedAt == 0 {
		k.RevokedAt = st.now().Unix()
	}
	return st.saveLocked()
}

// UpsertMachine registers a desktop, idempotent on its public key.
func (st *Store) UpsertMachine(accountID, name, publicKey string) (*Machine, error) {
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	for _, m := range st.s.Machines {
		if m.PublicKey == publicKey {
			if m.AccountID != accountID {
				return nil, errors.New("MACHINE_KEY_IN_USE")
			}
			if m.RevokedAt != 0 {
				return nil, errors.New("MACHINE_REVOKED")
			}
			m.Name = name
			if err := st.saveLocked(); err != nil {
				return nil, err
			}
			c := *m
			return &c, nil
		}
	}
	m := &Machine{ID: RandomID("m_"), AccountID: accountID, Name: name, PublicKey: publicKey, Targets: []string{}, CreatedAt: st.now().Unix()}
	st.s.Machines[m.ID] = m
	if err := st.saveLocked(); err != nil {
		delete(st.s.Machines, m.ID)
		return nil, err
	}
	c := *m
	return &c, nil
}

// Machine returns one machine.
func (st *Store) Machine(id string) (*Machine, bool) {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	m, ok := st.s.Machines[id]
	if !ok {
		return nil, false
	}
	c := *m
	c.Targets = append([]string(nil), m.Targets...)
	return &c, true
}

// Machines lists an account's machines ("" lists all).
func (st *Store) Machines(accountID string) []Machine {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	var out []Machine
	for _, m := range st.s.Machines {
		if accountID == "" || m.AccountID == accountID {
			c := *m
			c.Targets = append([]string(nil), m.Targets...)
			out = append(out, c)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	return out
}

// MachineConnected records the targets a machine advertised and when.
func (st *Store) MachineConnected(id string, targets []string) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	m, ok := st.s.Machines[id]
	if !ok {
		return ErrNotFound
	}
	m.Targets = append([]string(nil), targets...)
	m.LastSeenAt = st.now().Unix()
	return st.saveLocked()
}

// RevokeMachine revokes a desktop; its tunnel and sessions stop working.
func (st *Store) RevokeMachine(accountID, id string) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	m, ok := st.s.Machines[id]
	if !ok || (accountID != "" && m.AccountID != accountID) {
		return ErrNotFound
	}
	if m.RevokedAt == 0 {
		m.RevokedAt = st.now().Unix()
	}
	return st.saveLocked()
}

// RevokeSession records a session token jti as revoked until its expiry and
// prunes entries that have expired anyway.
func (st *Store) RevokeSession(jti string, expiresAt int64) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	defer st.beginWriteLocked()()
	now := st.now().Unix()
	for k, exp := range st.s.RevokedSessions {
		if exp <= now {
			delete(st.s.RevokedSessions, k)
		}
	}
	st.s.RevokedSessions[jti] = expiresAt
	return st.saveLocked()
}

// SessionRevoked reports whether a session jti was revoked.
func (st *Store) SessionRevoked(jti string) bool {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.refreshLocked()
	_, ok := st.s.RevokedSessions[jti]
	return ok
}
