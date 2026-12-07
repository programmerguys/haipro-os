package gate

import (
	"context"
	"net"
	"net/http"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/crypto"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/tcpbridge"
)

// VerifyTCP re-checks the session token and DPoP proof of a raw TCP stream
// request: the proof must sign GET {audience}/_taku/tcp/{this machine}/{target}
// with the session's key, so a relay can neither open a stream by itself nor
// move one to another machine or target.
func (g *Gate) VerifyTCP(req *protocol.StreamRequest) error {
	token, ok := protocol.DPoPToken(req.Header)
	if !ok {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "no session token at the gate")
	}
	claims, err := crypto.VerifySession(g.ServerKey, token, "", g.now())
	if err != nil {
		return err
	}
	if claims.Subject != g.MachineID {
		return protocol.Errorf(http.StatusUnauthorized, protocol.CodeUnauthorized, "session is for another machine")
	}
	if claims.Target != req.Target {
		return protocol.Errorf(http.StatusForbidden, protocol.CodeForbiddenTarget, "session is for another target")
	}
	if req.Method != http.MethodGet || req.BodyLength != 0 || req.RequestURI != protocol.TCPPath(g.MachineID, req.Target) {
		return protocol.Errorf(http.StatusBadRequest, protocol.CodeBadRequest, "TCP stream request invalid")
	}
	if _, err := g.verifier.Verify(req.Header.Get("DPoP"), crypto.Expect{Method: http.MethodGet, HTU: claims.Audience + req.RequestURI,
		AccessToken: token, JKT: claims.Confirm.JKT}); err != nil {
		return err
	}
	return nil
}

// ServeTCP handles one raw TCP stream: verify, check the target is a tcp://
// route, dial it on loopback, answer 200 and join the stream to the socket
// until both sides half-closed, a side failed or the idle limit hit. Refusals
// are answered as a StreamResponse with a JSON error body. The stream is
// closed when ServeTCP returns.
func (g *Gate) ServeTCP(ctx context.Context, req *protocol.StreamRequest, stream tcpbridge.HalfCloser) (tcpbridge.Stats, error) {
	respond := func(resp protocol.StreamResponse) error { return protocol.WriteFrame(stream, resp) }
	refuse := func(err error) (tcpbridge.Stats, error) {
		werr := writeError(respond, stream, err)
		_ = stream.Close()
		return tcpbridge.Stats{}, werr
	}
	if err := g.VerifyTCP(req); err != nil {
		return refuse(err)
	}
	g.mu.RLock()
	route, ok := g.targets[req.Target]
	g.mu.RUnlock()
	if !ok || route.Kind != KindTCP {
		return refuse(protocol.Errorf(http.StatusForbidden, protocol.CodeForbiddenTarget, "target %q is not a TCP target in the gate allowlist", req.Target))
	}
	max := g.MaxTCPStreams
	if max <= 0 {
		max = 64
	}
	if g.tcpOpen.Add(1) > int64(max) {
		g.tcpOpen.Add(-1)
		return refuse(protocol.Errorf(http.StatusTooManyRequests, protocol.CodeRateLimited, "too many open TCP streams"))
	}
	defer g.tcpOpen.Add(-1)
	dialCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	conn, err := g.dialLoopback(dialCtx, "tcp", route.Addr)
	cancel()
	if err != nil {
		if ctx.Err() != nil {
			_ = stream.Close()
			return tcpbridge.Stats{}, ctx.Err()
		}
		return refuse(protocol.Errorf(http.StatusBadGateway, protocol.CodeTargetUnreachable, "local target %q is not answering", req.Target))
	}
	local, ok := conn.(*net.TCPConn)
	if !ok {
		conn.Close()
		return refuse(protocol.Errorf(http.StatusBadGateway, protocol.CodeInternal, "loopback dial is not TCP"))
	}
	if err := respond(protocol.StreamResponse{Status: http.StatusOK, Header: http.Header{}}); err != nil {
		local.Close()
		_ = stream.Close()
		return tcpbridge.Stats{}, err
	}
	stop := context.AfterFunc(ctx, func() { local.Close(); _ = stream.Close() })
	defer stop()
	return tcpbridge.Join(local, stream, tcpbridge.Options{Idle: g.TCPIdleTimeout})
}

// OpenTCPStreams reports the raw TCP streams in flight (tests, status).
func (g *Gate) OpenTCPStreams() int { return int(g.tcpOpen.Load()) }
