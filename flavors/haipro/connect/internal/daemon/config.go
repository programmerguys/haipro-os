package daemon

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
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
	EpochFile    = "tunnel-epoch"  // the last tunnel epoch sent (monotonic across restarts and clock steps)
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

// DNSEnv optionally names the DNS servers (comma-separated IP or IP:port) the
// daemon and proxy use instead of the system configuration. A static
// (CGO_ENABLED=0) binary on stock Android has no /etc/resolv.conf and would
// otherwise ask 127.0.0.1:53; the HaiPro OS image ships a resolver bridge there.
const DNSEnv = "HAIPRO_CONNECT_DNS"

// ParseDNSServers validates a DNSEnv value into IP:port addresses.
func ParseDNSServers(spec string) ([]string, error) {
	var out []string
	for _, part := range strings.Split(spec, ",") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		host, port, err := net.SplitHostPort(part)
		if err != nil {
			host, port = strings.Trim(part, "[]"), "53"
		}
		n, perr := strconv.Atoi(port)
		if net.ParseIP(host) == nil || perr != nil || n < 1 || n > 65535 {
			return nil, fmt.Errorf("%s: %q is not an IP or IP:port", DNSEnv, part)
		}
		out = append(out, net.JoinHostPort(host, port))
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("%s is empty", DNSEnv)
	}
	return out, nil
}

// resolver returns nil (system resolver) unless DNSEnv is set.
func resolver() (*net.Resolver, error) {
	spec := os.Getenv(DNSEnv)
	if spec == "" {
		return nil, nil
	}
	servers, err := ParseDNSServers(spec)
	if err != nil {
		return nil, err
	}
	var next atomic.Uint32
	d := &net.Dialer{Timeout: 5 * time.Second}
	return &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		return d.DialContext(ctx, network, servers[int(next.Add(1)-1)%len(servers)])
	}}, nil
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
	res, err := resolver()
	if err != nil {
		return nil, err
	}
	dialer := &net.Dialer{Timeout: 30 * time.Second, KeepAlive: 30 * time.Second, Resolver: res}
	return &http.Client{Timeout: timeout, Transport: &http.Transport{TLSClientConfig: tlsCfg, Proxy: http.ProxyFromEnvironment,
		DialContext: dialer.DialContext, ForceAttemptHTTP2: false, TLSHandshakeTimeout: 15 * time.Second}}, nil
}
