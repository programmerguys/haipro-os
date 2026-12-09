package relay

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"sync"
	"time"

	"github.com/hashicorp/yamux"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// DialTCP opens a raw TCP stream to a machine's target. req must be a
// StreamKindTCP request carrying the client's Authorization and DPoP headers
// (the gate verifies them again). On success the returned stream is raw bytes
// in both directions and release must be called once it is done; a refusal
// by the gate comes back as its protocol error.
func (h *Hub) DialTCP(ctx context.Context, machineID string, req protocol.StreamRequest) (*yamux.Stream, func(), error) {
	// Counted under the lock that picks the tunnel (see Forward).
	h.mu.Lock()
	t := h.tunnels[machineID]
	if t != nil {
		t.begin()
	}
	h.mu.Unlock()
	if t == nil {
		return nil, nil, ErrOffline
	}
	var once sync.Once
	release := func() { once.Do(func() { t.end() }) }
	if t.session.IsClosed() {
		release()
		return nil, nil, ErrOffline
	}
	if !t.targets[req.Target] {
		release()
		return nil, nil, protocol.Errorf(http.StatusNotFound, protocol.CodeTargetNotFound, "machine does not serve target %q", req.Target)
	}
	max := h.MaxTCPPerMachine
	if max <= 0 {
		max = 32
	}
	if t.tcpOpen.Add(1) > int64(max) {
		t.tcpOpen.Add(-1)
		release()
		return nil, nil, protocol.Errorf(http.StatusTooManyRequests, protocol.CodeRateLimited, "too many open TCP streams to this machine")
	}
	endInflight := release
	var openOnce sync.Once
	release = func() { openOnce.Do(func() { t.tcpOpen.Add(-1); endInflight() }) }
	stream, err := t.session.OpenStream()
	if err != nil {
		release()
		return nil, nil, ErrOffline
	}
	fail := func(err error) (*yamux.Stream, func(), error) {
		_ = stream.Close()
		_ = stream.SetDeadline(time.Now())
		release()
		return nil, nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = stream.SetDeadline(time.Now()) })
	defer stop()
	req.Kind, req.BodyLength = protocol.StreamKindTCP, 0
	_ = stream.SetDeadline(time.Now().Add(h.ResponseTimeout))
	if err := protocol.WriteFrame(stream, req); err != nil {
		return fail(ErrOffline)
	}
	var resp protocol.StreamResponse
	if err := protocol.ReadFrame(stream, &resp); err != nil {
		if ctx.Err() != nil {
			return fail(ctx.Err())
		}
		return fail(protocol.Errorf(http.StatusGatewayTimeout, protocol.CodeMachineOffline, "no answer from the machine"))
	}
	if resp.Status != http.StatusOK {
		var body protocol.ErrorBody
		data, _ := io.ReadAll(io.LimitReader(stream, 4<<10))
		_ = json.Unmarshal(data, &body)
		status, code := resp.Status, body.Error.Code
		if status < 400 || status > 599 {
			status = http.StatusBadGateway
		}
		if code == "" {
			code = protocol.CodeBadRequest // An older gate refuses the TCP request as a reserved HTTP path.
		}
		return fail(&protocol.Error{Status: status, Code: code, Message: body.Error.Message})
	}
	if !stop() {
		return fail(ctx.Err())
	}
	_ = stream.SetDeadline(time.Time{})
	return stream, release, nil
}
