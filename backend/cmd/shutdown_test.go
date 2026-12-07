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
		start := time.Now()
		blocked := make(chan struct{})
		released := make(chan struct{})
		saved := make(chan struct{})
		runShutdownWorkers(ctx, func(context.Context) error {
			select {
			case <-released:
			default:
				t.Error("blocked worker prevented claim release")
			}
			if elapsed := time.Since(start); elapsed != 2*time.Second {
				t.Errorf("final flush started after %s, want 2s", elapsed)
			}
			return nil
		}, func(workerCtx context.Context) {
			close(blocked)
			time.Sleep(3 * time.Second)
			if workerCtx.Err() == nil {
				close(saved)
			}
		}, func(context.Context) {
			<-blocked
			close(released)
		})
		select {
		case <-saved:
		default:
			t.Fatal("shutdown cut off a worker that could finish within the deadline")
		}
	})
}
