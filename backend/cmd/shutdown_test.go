package cmd

import (
	"context"
	"testing"
	"testing/synctest"
	"time"
)

func TestShutdownWorkersAllowHandoffWhileAnotherWorkerBlocks(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		unblock := make(chan struct{})
		defer close(unblock)
		blocked := make(chan struct{})
		released := make(chan struct{})
		runShutdownWorkers(ctx, func(context.Context) {
			close(blocked)
			<-unblock
		}, func(workerCtx context.Context) {
			<-blocked
			if workerCtx.Err() == nil {
				close(released)
			}
		})
		select {
		case <-released:
		default:
			t.Fatal("blocked worker prevented claim release")
		}
		if ctx.Err() != nil {
			t.Fatal("shutdown workers exhausted the telemetry flush budget")
		}
	})
}
