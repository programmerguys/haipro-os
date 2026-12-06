package store

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
)

func jwk(t *testing.T) crypto.JWK {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return crypto.PublicJWK(&k.PublicKey)
}

func TestPersistenceAndModes(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	path := filepath.Join(dir, "state.json")
	st, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	acct, token, err := st.CreateAccount("owner")
	if err != nil || !strings.HasPrefix(token, "hpc_") {
		t.Fatal(err)
	}
	data, _ := os.ReadFile(path)
	if strings.Contains(string(data), token) {
		t.Fatal("the bearer token must never be stored")
	}
	info, _ := os.Stat(path)
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("mode %v", info.Mode())
	}
	if got, ok := st.AccountByToken(token); !ok || got.ID != acct.ID {
		t.Fatal("token lookup")
	}
	if _, ok := st.AccountByToken(token + "x"); ok {
		t.Fatal("wrong token accepted")
	}
	k := jwk(t)
	ck, err := st.UpsertClientKey(acct.ID, k, "taku-os", "Pixel")
	if err != nil || ck.JKT != k.Thumbprint() {
		t.Fatal(err)
	}
	again, _ := st.UpsertClientKey(acct.ID, k, "taku-os", "Pixel 9")
	if again.ID != ck.ID || again.DeviceLabel != "Pixel 9" {
		t.Fatal("client keys are idempotent on their thumbprint")
	}
	id, _ := crypto.GenerateIdentity()
	m, err := st.UpsertMachine(acct.ID, "mac", id.PublicKeyString())
	if err != nil {
		t.Fatal(err)
	}
	if err := st.MachineConnected(m.ID, []string{"haipro"}); err != nil {
		t.Fatal(err)
	}
	reopened, err := Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if got, ok := reopened.Machine(m.ID); !ok || got.Targets[0] != "haipro" || got.LastSeenAt == 0 {
		t.Fatal("machine not persisted")
	}
	if _, ok := reopened.AccountByToken(token); !ok {
		t.Fatal("account not persisted")
	}
	// Another account cannot claim the same machine key.
	other, _, _ := st.CreateAccount("other")
	if _, err := st.UpsertMachine(other.ID, "mac", id.PublicKeyString()); err == nil {
		t.Fatal("machine key reused across accounts")
	}
	// Revocations stick.
	if err := st.RevokeClientKey(other.ID, ck.ID); err != ErrNotFound {
		t.Fatal("cross-account revoke must fail")
	}
	if err := st.RevokeClientKey(acct.ID, ck.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := st.UpsertClientKey(acct.ID, k, "taku-os", "x"); err == nil {
		t.Fatal("a revoked key cannot be re-registered")
	}
	if err := st.RevokeMachine("", m.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := st.UpsertMachine(acct.ID, "mac", id.PublicKeyString()); err == nil {
		t.Fatal("a revoked machine cannot be re-registered")
	}
	if err := st.RevokeSession("ms_1", 1<<40); err != nil || !st.SessionRevoked("ms_1") || st.SessionRevoked("ms_2") {
		t.Fatal("session revocation")
	}
	if err := st.RevokeAccount(acct.ID); err != nil {
		t.Fatal(err)
	}
	if _, ok := st.AccountByToken(token); ok {
		t.Fatal("revoked account still authenticates")
	}
}

func TestSeesChangesFromAnotherProcess(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	server, _ := Open(path)
	if _, _, err := server.CreateAccount("first"); err != nil {
		t.Fatal(err)
	}
	cli, _ := Open(path) // e.g. `haipro-connect-server account create` while serving
	_, token, err := cli.CreateAccount("second")
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := server.AccountByToken(token); !ok {
		t.Fatal("server must pick up accounts written by the admin CLI")
	}
	// And the server's next write keeps the CLI's record (reload before mutate).
	if _, _, err := server.CreateAccount("third"); err != nil {
		t.Fatal(err)
	}
	final, _ := Open(path)
	if len(final.Accounts()) != 3 {
		t.Fatalf("lost update: %d accounts", len(final.Accounts()))
	}
}

func TestRefusesLooseStateFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	st, _ := Open(path)
	_, _, _ = st.CreateAccount("x")
	_ = os.Chmod(path, 0o644)
	if _, err := Open(path); err == nil {
		t.Fatal("world-readable state accepted")
	}
	_ = os.Chmod(path, 0o600)
	_ = os.WriteFile(path, []byte("{bad"), 0o600)
	if _, err := Open(path); err == nil {
		t.Fatal("corrupt state accepted")
	}
}
