package cmd

import (
	"context"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/recordings"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/slo"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// ShutdownHooks run after the last admitted upload has reported its usage.
// The recording queue drains independently so slow storage cannot prevent
// a billing extension from persisting its final counts.
var ShutdownHooks []func(context.Context)

func drainIngest(ctx context.Context) {
	middleware.DrainIngest()
	done := make(chan struct{})
	go func() {
		defer close(done)
		recordings.Drain()
	}()
	for _, hook := range ShutdownHooks {
		func() {
			defer traceway.Recover()
			hook(ctx)
		}()
	}
	<-done
}

// Shutdown drains ingest, hands off SLO shards and synthetic runs, flushes
// client metrics and finally shuts down self-monitoring.
func Shutdown(ctx context.Context) {
	drain := func(ctx context.Context) { _ = services.ClientMetrics().Flush(ctx) }
	runShutdownWorkers(ctx, drain, traceway.ForceFlush, traceway.Shutdown, drainIngest, slo.Stop, synthetics.Stop)
	if ctx.Err() != nil {
		config.LogfLocal("ERROR: shutdown did not finish: %v", ctx.Err())
	}
}

// Docker and supervisord kill a process 10 seconds after they asked it to stop
// unless told otherwise, so the snapshot must be out before that.
const latestSnapshot = 5 * time.Second

// A slow handoff gets the whole caller budget. Export a snapshot halfway
// through, or after latestSnapshot, then shut the providers down after the
// handoffs or on cancellation.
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
		timer := time.NewTimer(min(time.Until(deadline)/2, latestSnapshot))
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

func shutdownTimeout() time.Duration {
	seconds, err := strconv.Atoi(os.Getenv("SHUTDOWN_TIMEOUT_SECONDS"))
	if err != nil || seconds < 1 || seconds > 3600 {
		seconds = 25
	}
	return time.Duration(seconds) * time.Second
}

// ShutdownOnSignal waits for SIGTERM or an interrupt, runs Shutdown with a
// bounded budget, then raises the signal again so the process ends exactly
// as it would have without it. Run does not install it, since an embedding app
// owns its own signals: a binary opts in with `go ShutdownOnSignal()`.
func ShutdownOnSignal() {
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGTERM, os.Interrupt)
	sig := <-signals

	ctx, cancel := context.WithTimeout(context.Background(), shutdownTimeout())
	Shutdown(ctx)
	cancel()

	signal.Reset(sig)
	if self, err := os.FindProcess(os.Getpid()); err == nil && self.Signal(sig) == nil {
		time.Sleep(time.Second)
	}
	os.Exit(1)
}
