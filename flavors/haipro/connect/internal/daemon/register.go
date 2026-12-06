package daemon

import (
	"bytes"
	"crypto/ed25519"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

func ed25519Sign(id *crypto.Identity, msg []byte) []byte { return ed25519.Sign(id.Private, msg) }

// ReadTokenFile reads an owner-only account token file.
func ReadTokenFile(path string) (string, error) {
	if err := crypto.CheckPrivate(path); err != nil {
		return "", err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	token := strings.TrimSpace(string(data))
	if !protocol.ValidToken(token) {
		return "", fmt.Errorf("account token in %s is empty or malformed", path)
	}
	return token, nil
}

// Register enrolls this machine's identity with the control plane using the
// owner's account token and returns the config to save. The server's session
// key is pinned from this (TLS-protected) answer.
func Register(serverURL, accountToken, name, caFile string, id *crypto.Identity) (*Config, error) {
	origin, err := protocol.NormalizeOrigin(serverURL)
	if err != nil {
		return nil, err
	}
	client, err := HTTPClient(caFile, 30*time.Second)
	if err != nil {
		return nil, err
	}
	body, _ := json.Marshal(protocol.RegisterMachineRequest{Name: name, PublicKey: id.PublicKeyString()})
	req, err := http.NewRequest(http.MethodPost, origin+protocol.PathMachines, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+accountToken)
	resp, err := client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("control plane unreachable: %w", err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		var e protocol.ErrorBody
		_ = json.Unmarshal(data, &e)
		return nil, fmt.Errorf("registration refused: %d %s %s", resp.StatusCode, e.Error.Code, e.Error.Message)
	}
	var out protocol.RegisterMachineResponse
	if err := json.Unmarshal(data, &out); err != nil || !protocol.ValidMachineID(out.Machine.ID) {
		return nil, fmt.Errorf("registration answer invalid")
	}
	pub, err := crypto.ParseEd25519(out.ServerKey.PublicKey)
	if err != nil || crypto.KeyID(pub) != out.ServerKey.KID {
		return nil, fmt.Errorf("registration answer has an invalid server key")
	}
	return &Config{Server: origin, MachineID: out.Machine.ID, MachineName: out.Machine.Name, ServerKey: out.ServerKey,
		TunnelOrigin: out.TunnelOrigin, CAFile: caFile, RegisteredAt: time.Now().Unix()}, nil
}
