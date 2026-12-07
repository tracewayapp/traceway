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
// metric cells that live only in memory, and flushes self-monitoring.
func Shutdown(ctx context.Context) {
	runShutdownWorkers(ctx, traceway.Shutdown, slo.Stop, synthetics.Stop, func(ctx context.Context) {
		_ = services.ClientMetrics().Flush(ctx)
	})
}

// Flush after the handoffs when possible. Halfway to the caller's deadline,
// start the flush alongside any remaining work so each can still finish.
func runShutdownWorkers(ctx context.Context, flush func(context.Context) error, workers ...func(context.Context)) {
	done := make(chan struct{}, len(workers)+1)
	start := func(work func(context.Context)) {
		go func() {
			defer func() { done <- struct{}{} }()
			defer traceway.Recover()
			work(ctx)
		}()
	}
	for _, worker := range workers {
		start(worker)
	}
	var flushAt <-chan time.Time
	if deadline, ok := ctx.Deadline(); ok {
		timer := time.NewTimer(time.Until(deadline) / 2)
		defer timer.Stop()
		flushAt = timer.C
	}
	pending := len(workers)
handoffs:
	for pending > 0 {
		select {
		case <-done:
			pending--
		case <-flushAt:
			break handoffs
		case <-ctx.Done():
			return
		}
	}

	start(func(ctx context.Context) { _ = flush(ctx) })
	for range pending + 1 {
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
