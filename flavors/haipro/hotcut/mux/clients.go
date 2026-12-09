package mux

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/coder/websocket"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/wire"
)

// client is one external connection the mux owns for its whole life.
type client struct {
	id     uint64
	meta   []byte
	out    chan outMsg
	gone   chan struct{}
	once   sync.Once
	onSlow func() // set before the client is published in m.conns; never written after
}

type outMsg struct {
	payload []byte
	end     bool
}

func (c *client) deliver(payload []byte, end bool) {
	select {
	case <-c.gone:
		return
	default:
	}
	select {
	case c.out <- outMsg{payload: payload, end: end}:
	default:
		// The client does not read: drop it rather than stall every other connection.
		if c.onSlow != nil {
			c.onSlow()
		}
	}
}

func (c *client) close() { c.once.Do(func() { close(c.gone) }) }

// open registers a client. onSlow is fixed before the client becomes visible
// to the worker reader (c.deliver), so the two never race on it.
func (m *Mux) open(kind, path string, onSlow func()) (*client, error) {
	meta, _ := json.Marshal(wire.ConnMeta{Kind: kind, Path: path})
	c := &client{id: m.nextConn.Add(1), meta: meta, out: make(chan outMsg, m.cfg.ClientBuffer), gone: make(chan struct{}), onSlow: onSlow}
	m.connMu.Lock()
	m.conns[c.id] = c
	m.connMu.Unlock()
	if err := m.dispatch(wire.Frame{Type: wire.TOpen, Conn: c.id, Payload: meta}); err != nil {
		m.forget(c)
		return nil, err
	}
	return c, nil
}

func (m *Mux) forget(c *client) {
	m.connMu.Lock()
	_, live := m.conns[c.id]
	delete(m.conns, c.id)
	m.connMu.Unlock()
	c.close()
	if live {
		_ = m.dispatch(wire.Frame{Type: wire.TClose, Conn: c.id})
	}
}

// Handler serves the external side: WebSocket upgrades, SSE (Accept:
// text/event-stream) and plain request/response HTTP.
func (m *Mux) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.EqualFold(r.Header.Get("Upgrade"), "websocket"):
			m.serveWS(w, r)
		case strings.Contains(r.Header.Get("Accept"), "text/event-stream"):
			m.serveSSE(w, r)
		default:
			m.serveHTTP(w, r)
		}
	})
}

func (m *Mux) serveWS(w http.ResponseWriter, r *http.Request) {
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		return
	}
	conn.SetReadLimit(1 << 20)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	c, err := m.open("ws", r.URL.Path, cancel)
	if err != nil {
		_ = conn.Close(websocket.StatusTryAgainLater, "MUX_QUEUE_FULL")
		return
	}
	go func() {
		defer cancel()
		for {
			select {
			case msg := <-c.out:
				typ := websocket.MessageText
				if !utf8.Valid(msg.payload) {
					typ = websocket.MessageBinary
				}
				wctx, wcancel := context.WithTimeout(ctx, 10*time.Second)
				err := conn.Write(wctx, typ, msg.payload)
				wcancel()
				if err != nil {
					return
				}
				if msg.end {
					_ = conn.Close(websocket.StatusNormalClosure, "")
					return
				}
			case <-c.gone:
				return
			case <-ctx.Done():
				return
			}
		}
	}()
	var seq uint64
	for {
		_, data, err := conn.Read(ctx)
		if err != nil {
			break
		}
		seq++
		if err := m.dispatch(wire.Frame{Type: wire.TData, Conn: c.id, Seq: seq, Payload: data}); err != nil {
			_ = conn.Close(websocket.StatusTryAgainLater, "MUX_QUEUE_FULL")
			break
		}
	}
	m.forget(c)
	_ = conn.CloseNow()
}

func (m *Mux) serveSSE(w http.ResponseWriter, r *http.Request) {
	flusher, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "streaming unsupported", http.StatusInternalServerError)
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	c, err := m.open("sse", r.URL.Path, cancel)
	if err != nil {
		http.Error(w, "MUX_QUEUE_FULL", http.StatusServiceUnavailable)
		return
	}
	defer m.forget(c)
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusOK)
	flusher.Flush()
	for {
		select {
		case msg := <-c.out:
			var b strings.Builder
			for _, line := range strings.Split(string(msg.payload), "\n") {
				b.WriteString("data: ")
				b.WriteString(line)
				b.WriteByte('\n')
			}
			b.WriteByte('\n')
			if _, err := io.WriteString(w, b.String()); err != nil {
				return
			}
			flusher.Flush()
			if msg.end {
				return
			}
		case <-ctx.Done():
			return
		}
	}
}

func (m *Mux) serveHTTP(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	c, err := m.open("http", r.URL.Path, nil)
	if err != nil {
		http.Error(w, "MUX_QUEUE_FULL", http.StatusServiceUnavailable)
		return
	}
	defer m.forget(c)
	if err := m.dispatch(wire.Frame{Type: wire.TData, Conn: c.id, Seq: 1, Payload: body}); err != nil {
		http.Error(w, "MUX_QUEUE_FULL", http.StatusServiceUnavailable)
		return
	}
	timer := time.NewTimer(30 * time.Second)
	defer timer.Stop()
	select {
	case msg := <-c.out:
		w.Header().Set("Content-Type", "application/octet-stream")
		_, _ = w.Write(msg.payload)
	case <-timer.C:
		http.Error(w, "MUX_WORKER_TIMEOUT", http.StatusGatewayTimeout)
	case <-r.Context().Done():
	}
}
