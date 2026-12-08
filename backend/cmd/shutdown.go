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
	drain := func(ctx context.Context) { _ = services.ClientMetrics().Flush(ctx) }
	runShutdownWorkers(ctx, drain, traceway.ForceFlush, traceway.Shutdown, slo.Stop, synthetics.Stop)
}

// A slow handoff gets the whole caller budget. Export a snapshot halfway
// through, then shut the providers down after the handoffs or on cancellation.
func runShutdownWorkers(ctx context.Context, drain, flush func(context.Context), shutdown func(context.Context) error, workers ...func(context.Context)) {
	defer func() {
		flushCtx := ctx
		if ctx.Err() != nil {
			deadline := time.Now().Add(time.Second)
			if original, bounded := ctx.Deadline(); bounded && original.Before(deadline) {
				deadline = original
			}
			var cancel context.CancelFunc
			flushCtx, cancel = context.WithDeadline(context.WithoutCancel(ctx), deadline)
			defer cancel()
		}
		_ = shutdown(flushCtx)
	}()
	done := make(chan struct{}, len(workers)+2)
	start := func(work func(context.Context)) {
		go func() {
			defer func() { done <- struct{}{} }()
			defer traceway.Recover()
			work(ctx)
		}()
	}
	start(drain)
	for _, work := range workers {
		start(work)
	}
	var midpoint <-chan time.Time
	if deadline, ok := ctx.Deadline(); ok {
		timer := time.NewTimer(time.Until(deadline) / 2)
		defer timer.Stop()
		midpoint = timer.C
	}
	pending := len(workers) + 1
	finalDrain := true
	for pending > 0 {
		select {
		case <-done:
			pending--
			if pending == 0 && finalDrain && ctx.Err() == nil {
				// Ingest can still buffer cells during the handoffs.
				finalDrain = false
				pending++
				start(drain)
			}
		case <-midpoint:
			midpoint = nil
			pending++
			start(flush)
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
