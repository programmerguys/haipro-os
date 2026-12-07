// Package tcpbridge joins two byte streams that support half-close, the core
// of HaiPro Connect's raw TCP forwarding. The same Join runs at every hop:
// gate (loopback TCP <-> yamux stream), relay (yamux stream <-> client
// WebSocket) and client (WebSocket <-> stdin/stdout or a local TCP socket).
//
// End of input on one side becomes a half-close (CloseWrite) on the other, so
// protocols that shut down one direction first (ssh, rsync, "nc -N") keep
// working. Any copy error aborts both sides. An idle limit and a bounded abort
// grace keep a stuck peer from pinning goroutines and file descriptors.
package tcpbridge

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/hashicorp/yamux"

	"github.com/programmerguys/haipro-os/flavors/haipro/connect/internal/protocol"
)

// ChunkSize is the copy buffer size and so the largest WebSocket message a
// bridge writes; MaxMessage is the largest it accepts.
const (
	ChunkSize  = 32 << 10
	MaxMessage = 64 << 10
)

// HalfCloser is a byte stream whose write direction can be closed on its own.
type HalfCloser interface {
	io.Reader
	io.Writer
	// CloseWrite signals end of input to the peer; reads go on.
	CloseWrite() error
	// Close releases the stream and unblocks pending reads and writes.
	Close() error
}

// ErrIdle reports a bridge closed for inactivity.
var ErrIdle = errors.New("TCP_IDLE_TIMEOUT")

// Options tune Join.
type Options struct {
	// Idle closes the bridge when no byte moved in either direction for this
	// long (0 disables).
	Idle time.Duration
	// AbortGrace bounds the wait for the copy goroutines after an abort
	// (default 5 s); a reader that ignores Close (a terminal's stdin) is left behind.
	AbortGrace time.Duration
}

// Stats counts the bytes moved.
type Stats struct {
	AToB, BToA int64
}

type countingReader struct {
	r     io.Reader
	n     *atomic.Int64
	touch func()
}

func (c countingReader) Read(p []byte) (int, error) {
	n, err := c.r.Read(p)
	if n > 0 {
		c.n.Add(int64(n))
		c.touch()
	}
	return n, err
}

type touchWriter struct {
	w     io.Writer
	touch func()
}

func (t touchWriter) Write(p []byte) (int, error) {
	n, err := t.w.Write(p)
	if n > 0 {
		t.touch()
	}
	return n, err
}

// Join copies a->b and b->a until both directions reached end of input (each
// then half-closed on the other side), a copy failed, or the idle limit hit.
// Both sides are closed before it returns. The error is the first failure
// (nil after a clean double half-close).
func Join(a, b HalfCloser, opts Options) (Stats, error) {
	var last atomic.Int64
	touch := func() { last.Store(time.Now().UnixNano()) }
	touch()
	var stats struct{ ab, ba atomic.Int64 }
	errc := make(chan error, 2)
	pump := func(dst, src HalfCloser, n *atomic.Int64) {
		buf := make([]byte, ChunkSize)
		// Wrapping hides ReaderFrom/WriterTo so every write is at most ChunkSize.
		_, err := io.CopyBuffer(touchWriter{dst, touch}, countingReader{src, n, touch}, buf)
		if err == nil {
			err = dst.CloseWrite()
		}
		errc <- err
	}
	go pump(b, a, &stats.ab)
	go pump(a, b, &stats.ba)

	var tick <-chan time.Time
	if opts.Idle > 0 {
		every := opts.Idle / 4
		if every < 10*time.Millisecond {
			every = 10 * time.Millisecond
		}
		t := time.NewTicker(every)
		defer t.Stop()
		tick = t.C
	}
	closeBoth := func() {
		var wg sync.WaitGroup
		for _, c := range []HalfCloser{a, b} {
			wg.Add(1)
			go func(c HalfCloser) { defer wg.Done(); _ = c.Close() }(c)
		}
		wg.Wait()
	}
	var first error
	aborted := false
	var grace <-chan time.Time
	for done := 0; done < 2; {
		select {
		case err := <-errc:
			done++
			if err != nil && first == nil {
				first = err
			}
			if err != nil && !aborted {
				aborted = true
				closeBoth()
				grace = after(opts.AbortGrace)
			}
		case <-tick:
			if time.Since(time.Unix(0, last.Load())) > opts.Idle && !aborted {
				first, aborted = ErrIdle, true
				closeBoth()
				grace = after(opts.AbortGrace)
			}
		case <-grace:
			done = 2
		}
	}
	if !aborted {
		closeBoth()
	}
	return Stats{AToB: stats.ab.Load(), BToA: stats.ba.Load()}, first
}

func after(d time.Duration) <-chan time.Time {
	if d <= 0 {
		d = 5 * time.Second
	}
	return time.After(d)
}

// ---------------------------------------------------------------- yamux stream

// Stream adapts a yamux stream: yamux's Close is already a half-close (FIN,
// reads go on), and Close here also expires deadlines to unblock local I/O.
type Stream struct{ S *yamux.Stream }

// ErrTunnelDown reports a stream cut because its yamux session (the machine's
// tunnel) ended, which yamux itself reports as a plain EOF.
var ErrTunnelDown = errors.New("TUNNEL_DOWN")

func (s Stream) Read(p []byte) (int, error) {
	n, err := s.S.Read(p)
	if errors.Is(err, yamux.ErrStreamClosed) {
		err = io.EOF
	}
	if errors.Is(err, io.EOF) && s.S.Session().IsClosed() {
		err = ErrTunnelDown
	}
	return n, err
}

func (s Stream) Write(p []byte) (int, error) { return s.S.Write(p) }
func (s Stream) CloseWrite() error           { return s.S.Close() }

func (s Stream) Close() error {
	err := s.S.Close()
	_ = s.S.SetDeadline(time.Now())
	return err
}

// ---------------------------------------------------------------- WebSocket

// WSConn carries a byte stream over a WebSocket: binary messages are data,
// the text message {"type":"eof"} is a half-close. It is safe for one reader
// and one writer at a time plus a concurrent Close.
type WSConn struct {
	conn   *websocket.Conn
	ctx    context.Context
	cancel context.CancelFunc

	reader   io.Reader
	readEOF  atomic.Bool
	wroteEOF atomic.Bool
	once     sync.Once
	closed   chan struct{}
}

// NewWSConn wraps an accepted or dialed WebSocket.
func NewWSConn(conn *websocket.Conn) *WSConn {
	conn.SetReadLimit(MaxMessage)
	ctx, cancel := context.WithCancel(context.Background())
	return &WSConn{conn: conn, ctx: ctx, cancel: cancel, closed: make(chan struct{})}
}

// Closed is closed once the WebSocket is gone (closed locally or a read saw it end).
func (c *WSConn) Closed() <-chan struct{} { return c.closed }

func (c *WSConn) markClosed() { c.once.Do(func() { close(c.closed) }) }

// Read returns the bytes of binary messages and io.EOF after the peer's
// half-close or a normal close.
func (c *WSConn) Read(p []byte) (int, error) {
	for {
		if c.readEOF.Load() {
			return 0, io.EOF
		}
		if c.reader != nil {
			n, err := c.reader.Read(p)
			if errors.Is(err, io.EOF) {
				c.reader = nil
				if n > 0 {
					return n, nil
				}
				continue
			}
			return n, err
		}
		typ, r, err := c.conn.Reader(c.ctx)
		if err != nil {
			c.markClosed()
			if websocket.CloseStatus(err) == websocket.StatusNormalClosure {
				c.readEOF.Store(true)
				return 0, io.EOF
			}
			return 0, err
		}
		if typ == websocket.MessageBinary {
			c.reader = r
			continue
		}
		data, err := io.ReadAll(io.LimitReader(r, 1<<10))
		var ctl protocol.TCPControl
		if err != nil || json.Unmarshal(data, &ctl) != nil || ctl.Type != protocol.TCPControlEOF {
			return 0, errors.New("TCP_CONTROL_INVALID")
		}
		c.readEOF.Store(true)
		return 0, io.EOF
	}
}

// Write sends p as one binary message.
func (c *WSConn) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	if err := c.conn.Write(c.ctx, websocket.MessageBinary, p); err != nil {
		return 0, err
	}
	return len(p), nil
}

// CloseWrite sends the half-close control message.
func (c *WSConn) CloseWrite() error {
	if c.wroteEOF.Swap(true) {
		return nil
	}
	data, _ := json.Marshal(protocol.TCPControl{Type: protocol.TCPControlEOF})
	return c.conn.Write(c.ctx, websocket.MessageText, data)
}

// Close ends the WebSocket: a normal close after a clean double half-close,
// otherwise an immediate one that unblocks pending reads and writes.
func (c *WSConn) Close() error {
	defer c.markClosed()
	if c.readEOF.Load() && c.wroteEOF.Load() {
		err := c.conn.Close(websocket.StatusNormalClosure, "")
		c.cancel()
		return err
	}
	c.cancel()
	return c.conn.CloseNow()
}

// CloseWithError ends the WebSocket with a policy-violation status and a code.
func (c *WSConn) CloseWithError(code string) error {
	defer c.markClosed()
	err := c.conn.Close(websocket.StatusPolicyViolation, code)
	c.cancel()
	return err
}
