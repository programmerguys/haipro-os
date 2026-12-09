// hotcut-echo-worker is the reference slot worker (see internal/echo). Fault
// injection for drills: HOTCUT_FAULT=exit-before-ready|refuse-activate|no-probe|exit-after-activate|slow-quiesce.
package main

import (
	"context"
	"log"
	"os"
	"time"

	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/internal/echo"
	"github.com/programmerguys/haipro-os/flavors/haipro/hotcut/worker"
)

func main() {
	opts := worker.FromEnv(worker.Options{})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	w, err := echo.Start(ctx, opts.ControlPath, opts.Slot, echo.ParseFaults(os.Getenv("HOTCUT_FAULT")), opts.Notify)
	cancel()
	if err != nil {
		log.Fatal(err)
	}
	_ = w.Serve()
}
