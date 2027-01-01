package e2e

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"strings"
	"testing"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/client"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

func TestClientDoHTTPEndToEnd(t *testing.T) {
	f := newFixture(t)
	f.startDaemon("haipro")

	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	hc := f.ts.Client()
	hc.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	c := &client.Client{
		Server:       f.origin,
		AccountToken: f.token,
		Key:          key,
		HTTP:         hc,
		DeviceLabel:  "test-http-cli",
	}
	ctx := context.Background()
	machineID, err := c.ResolveMachine(ctx, "test-mac")
	if err != nil {
		t.Fatalf("ResolveMachine: %v", err)
	}

	// GET with query string: htu strips query while backend sees full URI.
	resp, err := c.DoHTTP(ctx, machineID, "haipro", http.MethodGet, "/glasses/status?verbose=1", nil, http.Header{
		"X-Visor-Token": {"secret-visor-token"},
	})
	if err != nil {
		t.Fatalf("DoHTTP GET: %v", err)
	}
	if resp.Status != http.StatusOK {
		t.Fatalf("DoHTTP GET status=%d body=%s", resp.Status, resp.Body)
	}
	seen := f.lastReq.Load()
	if seen.Header.Get("X-Visor-Token") != "secret-visor-token" {
		t.Fatalf("X-Visor-Token was not forwarded: %+v", seen.Header)
	}
	for _, stripped := range []string{"Authorization", "Dpop", "Cookie"} {
		if seen.Header.Get(stripped) != "" {
			t.Fatalf("gate forwarded %s", stripped)
		}
	}
	var payload map[string]any
	if err := json.Unmarshal(resp.Body, &payload); err != nil {
		t.Fatalf("decode response: %v", err)
	}
	if payload["uri"] != "/glasses/status?verbose=1" {
		t.Fatalf("unexpected uri: %+v", payload)
	}

	// POST with JSON body.
	body := []byte(`{"text":"hello glasses"}`)
	resp, err = c.DoHTTP(ctx, machineID, "haipro", http.MethodPost, "/glasses/speak", body, http.Header{
		"Content-Type":  {"application/json"},
		"X-Visor-Token": {"secret-visor-token"},
	})
	if err != nil {
		t.Fatalf("DoHTTP POST: %v", err)
	}
	if resp.Status != http.StatusOK || !strings.Contains(string(resp.Body), `"body":"{\"text\":\"hello glasses\"}"`) {
		t.Fatalf("DoHTTP POST status=%d body=%s", resp.Status, resp.Body)
	}

	// Bad target name fails locally before touching network.
	if _, err := c.DoHTTP(ctx, machineID, "INVALID!", http.MethodGet, "/", nil, nil); err == nil {
		t.Fatal("expected invalid target error")
	}
	// Ensure valid machine ID check matches protocol helper.
	if !protocol.ValidMachineID(machineID) {
		t.Fatalf("unexpected machineID %q", machineID)
	}
}
