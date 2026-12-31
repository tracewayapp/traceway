package cmd

import (
	"context"
	"testing"
	"testing/synctest"
	"time"
)

func TestSignalShutdownTimeout(t *testing.T) {
	for input, seconds := range map[string]int{"": 25, "0": 25, "-3": 25, "3601": 25, "15s": 25, "60": 60, "1": 1, "3600": 3600} {
		t.Setenv("SHUTDOWN_TIMEOUT_SECONDS", input)
		if got := shutdownTimeout(); got != time.Duration(seconds)*time.Second {
			t.Errorf("timeout for %q = %s, expected %ds", input, got, seconds)
		}
	}
}

func TestShutdownWorkersFlushLast(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		defer cancel()
		blocked := make(chan struct{})
		released := make(chan struct{})
		reported := make(chan struct{})
		snapshot := make(chan struct{})
		drains := 0
		drain := func(context.Context) { drains++ }
		runShutdownWorkers(ctx, drain, func(context.Context) { close(snapshot) }, func(ctx context.Context) error {
			select {
			case <-released:
			default:
				t.Fatal("blocked worker prevented handoff")
			}
			select {
			case <-reported:
			default:
				t.Fatal("final export started before the handoff reported its result")
			}
			if drains != 2 {
				t.Fatalf("client metric drains = %d, want 2", drains)
			}
			if ctx.Err() != nil {
				t.Fatal("no time left for final export")
			}
			return nil
		}, func(ctx context.Context) {
			close(blocked)
			<-snapshot
			time.Sleep(2 * time.Second)
			if ctx.Err() == nil {
				close(reported)
			}
		}, func(context.Context) {
			<-blocked
			close(released)
		})
	})
}

func TestShutdownFlushesOnCancellation(t *testing.T) {
	for _, bounded := range []bool{false, true} {
		ctx, cancel := context.WithCancel(t.Context())
		if bounded {
			cancel()
			ctx, cancel = context.WithTimeout(t.Context(), 500*time.Millisecond)
		}
		defer cancel()
		original, _ := ctx.Deadline()
		quit := make(chan struct{})
		defer close(quit)
		called := false
		runShutdownWorkers(ctx, func(context.Context) {}, func(context.Context) {}, func(ctx context.Context) error {
			called = true
			if _, bounded := ctx.Deadline(); ctx.Err() != nil || !bounded {
				t.Fatal("final export needs a live, bounded context")
			}
			if final, _ := ctx.Deadline(); bounded && final.After(original) {
				t.Fatalf("final deadline %v exceeds original %v", final, original)
			}
			return nil
		}, func(context.Context) {
			cancel()
			<-quit
		})
		if !called {
			t.Fatal("cancellation skipped final export")
		}
	}
}
