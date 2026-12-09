// broker-mux terminates external WebSocket / SSE / HTTP connections and hands
// their frames to the active slot worker through shared rings. It is meant to
// stay up for the life of the device; workers come and go behind it.
//
//	broker-mux -listen 127.0.0.1:8790 -control /data/haipro/run/broker-mux.sock
package main

import (
	"context"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/mux"
)

func main() {
	listen := flag.String("listen", "127.0.0.1:8790", "external listen address (one plain listener; no SO_REUSEPORT)")
	control := flag.String("control", "/data/haipro/run/broker-mux.sock", "worker/admin control socket (0600)")
	ringBytes := flag.Int("ring-bytes", 4<<20, "data capacity of each shared ring (power of two)")
	flag.Parse()
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	m := mux.New(mux.Config{RingBytes: *ringBytes})
	if err := os.MkdirAll(filepath.Dir(*control), 0o700); err != nil {
		log.Fatal(err)
	}
	_ = os.Remove(*control)
	old := syscall.Umask(0o077)
	cl, err := net.ListenUnix("unix", &net.UnixAddr{Name: *control, Net: "unix"})
	syscall.Umask(old)
	if err != nil {
		log.Fatal(err)
	}
	go func() {
		if err := m.ServeControl(ctx, cl); err != nil {
			log.Fatal(err)
		}
	}()
	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		log.Fatal(err)
	}
	srv := &http.Server{Handler: m.Handler(), ReadHeaderTimeout: 10 * time.Second}
	go func() { <-ctx.Done(); _ = srv.Close() }()
	log.Printf("broker-mux: external %s, control %s", ln.Addr(), *control)
	if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
		log.Fatal(err)
	}
}
