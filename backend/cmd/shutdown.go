package cmd

import (
	"context"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/slo"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// Shutdown is the work a stopping process must not skip. The server has no
// graceful shutdown of its own: it hands its SLO shards to the instances that
// remain and its claimed synthetic runs back to the queue, writes the client
// metric cells that live only in memory, and flushes self-monitoring last so
// the telemetry of the rest is exported too.
func Shutdown(ctx context.Context) {
	runShutdownWorkers(ctx, slo.Stop, synthetics.Stop, func(ctx context.Context) {
		_ = services.ClientMetrics().Flush(ctx)
	})
	_ = traceway.Shutdown(ctx)
}

// Start independent handoffs together. With a caller deadline, leave half the
// remaining time for self-monitoring, even if a worker is stuck on a mutex.
func runShutdownWorkers(ctx context.Context, workers ...func(context.Context)) {
	if deadline, ok := ctx.Deadline(); ok {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, time.Until(deadline)/2)
		defer cancel()
	}
	done := make(chan struct{}, len(workers))
	for _, worker := range workers {
		go func() {
			defer traceway.Recover()
			defer func() { done <- struct{}{} }()
			worker(ctx)
		}()
	}
	for range workers {
		select {
		case <-done:
		case <-ctx.Done():
			return
		}
	}
}

// ShutdownOnSignal waits for SIGTERM or an interrupt, runs Shutdown with a
// five second budget, then raises the signal again so the process ends exactly
// as it would have without it. Run does not install it, since an embedding app
// owns its own signals: a binary opts in with `go ShutdownOnSignal()`.
func ShutdownOnSignal() {
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGTERM, os.Interrupt)
	sig := <-signals

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	Shutdown(ctx)
	cancel()

	signal.Reset(sig)
	if self, err := os.FindProcess(os.Getpid()); err == nil && self.Signal(sig) == nil {
		time.Sleep(time.Second)
	}
	os.Exit(1)
}
