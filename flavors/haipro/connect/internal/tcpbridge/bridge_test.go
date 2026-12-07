package tcpbridge

import (
	"bytes"
	"context"
	"crypto/rand"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
)

// tcpPair returns both ends of a loopback TCP connection.
func tcpPair(t *testing.T) (*net.TCPConn, *net.TCPConn) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	accepted := make(chan net.Conn, 1)
	go func() { c, _ := ln.Accept(); accepted <- c }()
	c, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	s := <-accepted
	t.Cleanup(func() { c.Close(); s.Close() })
	return c.(*net.TCPConn), s.(*net.TCPConn)
}

func TestJoinCopiesBothWaysWithHalfClose(t *testing.T) {
	clientA, joinA := tcpPair(t)
	joinB, serverB := tcpPair(t)
	done := make(chan error, 1)
	var stats Stats
	go func() {
		var err error
		stats, err = Join(joinA, joinB, Options{Idle: time.Minute})
		done <- err
	}()
	up := make([]byte, 3<<20)
	down := []byte("server answers after reading everything")
	_, _ = rand.Read(up)
	go func() {
		_, _ = clientA.Write(up)
		_ = clientA.CloseWrite()
	}()
	got, err := io.ReadAll(serverB) // ends only because the half-close crossed the bridge
	if err != nil || !bytes.Equal(got, up) {
		t.Fatalf("upstream: %d bytes %v", len(got), err)
	}
	_, _ = serverB.Write(down)
	_ = serverB.CloseWrite()
	back, err := io.ReadAll(clientA)
	if err != nil || !bytes.Equal(back, down) {
		t.Fatalf("downstream: %q %v", back, err)
	}
	if err := <-done; err != nil {
		t.Fatalf("clean join reported %v", err)
	}
	if stats.AToB != int64(len(up)) || stats.BToA != int64(len(down)) {
		t.Fatalf("stats %+v", stats)
	}
}

func TestJoinIdleTimeoutClosesBoth(t *testing.T) {
	clientA, joinA := tcpPair(t)
	joinB, serverB := tcpPair(t)
	start := time.Now()
	_, err := Join(joinA, joinB, Options{Idle: 100 * time.Millisecond})
	if err != ErrIdle || time.Since(start) > 3*time.Second {
		t.Fatalf("want ErrIdle soon, got %v after %s", err, time.Since(start))
	}
	_ = clientA.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := clientA.Read(make([]byte, 1)); err == nil {
		t.Fatal("client side still open")
	}
	_ = serverB.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := serverB.Read(make([]byte, 1)); err == nil {
		t.Fatal("server side still open")
	}
}

func TestJoinAbortsWhenOneSideFails(t *testing.T) {
	_, joinA := tcpPair(t)
	joinB, serverB := tcpPair(t)
	go func() {
		time.Sleep(50 * time.Millisecond)
		_ = serverB.SetLinger(0)
		_ = serverB.Close() // RST: the bridge's write to B fails or its read errors
	}()
	done := make(chan error, 1)
	go func() { _, err := Join(joinA, joinB, Options{}); done <- err }()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("join did not end after a side failed")
	}
}

func TestWSConnFramingAndHalfClose(t *testing.T) {
	serverDone := make(chan []byte, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		ws := NewWSConn(c)
		got, _ := io.ReadAll(ws) // ends at the client's eof control message
		_, _ = ws.Write([]byte("reply:"))
		_, _ = ws.Write(got[:10])
		_ = ws.CloseWrite()
		_ = ws.Close()
		serverDone <- got
	}))
	defer srv.Close()
	c, _, err := websocket.Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http"), nil)
	if err != nil {
		t.Fatal(err)
	}
	ws := NewWSConn(c)
	payload := make([]byte, 200<<10) // spans several messages
	_, _ = rand.Read(payload)
	for off := 0; off < len(payload); off += ChunkSize {
		end := min(off+ChunkSize, len(payload))
		if _, err := ws.Write(payload[off:end]); err != nil {
			t.Fatal(err)
		}
	}
	if err := ws.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	reply, err := io.ReadAll(ws)
	if err != nil || !bytes.Equal(reply, append([]byte("reply:"), payload[:10]...)) {
		t.Fatalf("reply %q %v", reply, err)
	}
	start := time.Now()
	_ = ws.Close()
	if got := <-serverDone; !bytes.Equal(got, payload) {
		t.Fatalf("server got %d bytes", len(got))
	}
	if time.Since(start) > 2*time.Second {
		t.Fatalf("close handshake took %s", time.Since(start))
	}
	select {
	case <-ws.Closed():
	case <-time.After(5 * time.Second):
		t.Fatal("Closed never fired")
	}
}

func TestWSConnRejectsUnknownControl(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		_ = c.Write(context.Background(), websocket.MessageText, []byte(`{"type":"exec"}`))
		time.Sleep(200 * time.Millisecond)
		_ = c.CloseNow()
	}))
	defer srv.Close()
	c, _, err := websocket.Dial(context.Background(), "ws"+strings.TrimPrefix(srv.URL, "http"), nil)
	if err != nil {
		t.Fatal(err)
	}
	ws := NewWSConn(c)
	defer ws.Close()
	if _, err := ws.Read(make([]byte, 16)); err == nil || err == io.EOF {
		t.Fatalf("unknown control accepted: %v", err)
	}
}
