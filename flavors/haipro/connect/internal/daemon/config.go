package daemon

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// File names inside the daemon directory (default ~/.haipro-connect, 0700).
const (
	IdentityFile = "identity.json" // Ed25519 machine key, 0600
	ConfigFile   = "config.json"   // server, machine ID, pinned server key
	TargetsFile  = "targets.json"  // loopback target allowlist, 0600
	StatusFile   = "status.json"   // written by serve, read by status
)

// Config is what registration stores: where the server is and who we are there.
type Config struct {
	Server       string             `json:"server"`
	MachineID    string             `json:"machineId"`
	MachineName  string             `json:"machineName,omitempty"`
	ServerKey    protocol.ServerKey `json:"serverKey"`
	TunnelOrigin string             `json:"tunnelOrigin,omitempty"`
	// CAFile optionally pins a CA bundle (self-hosted or development certificates).
	CAFile       string `json:"caFile,omitempty"`
	RegisteredAt int64  `json:"registeredAt"`
}

// DefaultDir is ~/.haipro-connect.
func DefaultDir() string {
	home, err := os.UserHomeDir()
	if err != nil {
		return ".haipro-connect"
	}
	return filepath.Join(home, ".haipro-connect")
}

// LoadConfig reads config.json (owner-only).
func LoadConfig(dir string) (*Config, error) {
	path := filepath.Join(dir, ConfigFile)
	if err := crypto.CheckPrivate(path); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, fmt.Errorf("not registered yet: run `haipro-connect register` (%s missing)", path)
		}
		return nil, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var c Config
	if err := json.Unmarshal(data, &c); err != nil {
		return nil, fmt.Errorf("config invalid: %w", err)
	}
	if c.Server == "" || !protocol.ValidMachineID(c.MachineID) {
		return nil, errors.New("config invalid: server and machineId required")
	}
	if _, err := crypto.ParseEd25519(c.ServerKey.PublicKey); err != nil {
		return nil, errors.New("config invalid: serverKey")
	}
	return &c, nil
}

// SaveConfig writes config.json atomically (0600).
func SaveConfig(dir string, c *Config) error {
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	return crypto.WriteFileAtomic(filepath.Join(dir, ConfigFile), append(data, '\n'))
}

// HTTPClient returns a client that trusts the system roots, or only caFile when set.
func HTTPClient(caFile string, timeout time.Duration) (*http.Client, error) {
	tlsCfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if caFile != "" {
		pem, err := os.ReadFile(caFile)
		if err != nil {
			return nil, err
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(pem) {
			return nil, fmt.Errorf("no certificate in %s", caFile)
		}
		tlsCfg.RootCAs = pool
	}
	return &http.Client{Timeout: timeout, Transport: &http.Transport{TLSClientConfig: tlsCfg, Proxy: http.ProxyFromEnvironment,
		ForceAttemptHTTP2: false}}, nil
}
