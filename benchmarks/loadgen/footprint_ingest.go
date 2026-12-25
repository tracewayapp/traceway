package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"net/http"
	"strconv"
	"sync"
	"sync/atomic"
	"time"
)

const (
	footprintBatchRows = 4096
	// How long one batch may keep being answered with 503 before the run fails.
	footprintRetryFor = time.Minute
)

type footprintLoad struct {
	sender  signalSender
	rows    int
	clients int
	// resend sends a batch again after a 503. Only safe when the backend stores a
	// batch in one transaction, so that a refused batch has left nothing behind.
	resend bool
}

// Spans go through one client and are never sent again: the backend stores a
// batch as spans and as endpoints in two transactions, so after a 503 one of them
// may have landed. Several clients at once run SQLite into lock timeouts.
var footprintLoads = []footprintLoad{
	{sender: spansSender{}, rows: 300_000, clients: 1},
	{sender: logsSender{}, rows: 200_000, clients: 4, resend: true},
	{sender: metricsSender{}, rows: 200_000, clients: 4, resend: true},
}

// sendRows sends rows rows of a load, dated at the given time. The ramp scenarios
// drop a batch the backend turns away, which is what they measure; here every run
// has to store the same data, so a batch that cannot be stored is an error.
func sendRows(ctx context.Context, client *http.Client, cfg config, load footprintLoad, rows int, at time.Time) error {
	batches := (rows + footprintBatchRows - 1) / footprintBatchRows
	return inParallel(ctx, load.clients, batches, func(ctx context.Context, batch int) error {
		size := min(footprintBatchRows, rows-batch*footprintBatchRows)
		// Seeded by batch, so the data does not depend on which client sends it.
		rng := rand.New(rand.NewSource(int64(batch)))
		if err := sendBatch(ctx, client, cfg, load, rng, size, at); err != nil {
			return fmt.Errorf("%s batch %d of %d: %w", load.sender.Name(), batch+1, batches, err)
		}
		return nil
	})
}

// inParallel calls work for 0..n-1 from the given number of clients and returns
// the first error, which stops the rest.
func inParallel(ctx context.Context, clients, n int, work func(ctx context.Context, i int) error) error {
	ctx, cancel := context.WithCancelCause(ctx)
	defer cancel(nil)
	var next atomic.Int64
	var wg sync.WaitGroup
	for range clients {
		wg.Go(func() {
			for ctx.Err() == nil {
				i := int(next.Add(1)) - 1
				if i >= n {
					return
				}
				if err := work(ctx, i); err != nil {
					cancel(err)
				}
			}
		})
	}
	wg.Wait()
	return context.Cause(ctx)
}

func sendBatch(ctx context.Context, client *http.Client, cfg config, load footprintLoad, rng *rand.Rand, size int, at time.Time) error {
	body, err := load.sender.BuildBody(rng, size, at)
	if err != nil {
		return err
	}
	gz, err := gzipCompress(body)
	if err != nil {
		return err
	}
	deadline := time.Now().Add(footprintRetryFor)
	for {
		wait, err := postBatch(ctx, client, cfg, load.sender, gz)
		if err != nil || wait == 0 {
			return err
		}
		if !load.resend {
			return errors.New("answered with 503, and sending it again could store part of it twice")
		}
		if time.Now().Add(wait).After(deadline) {
			return fmt.Errorf("still answered with 503 after %s", footprintRetryFor)
		}
		select {
		case <-time.After(wait):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

// postBatch returns how long to wait before sending the batch again, 0 when it
// was stored.
func postBatch(ctx context.Context, client *http.Client, cfg config, sender signalSender, gz []byte) (time.Duration, error) {
	req, err := newOTLPRequest(ctx, cfg, sender, gz)
	if err != nil {
		return 0, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	respBody, err := io.ReadAll(resp.Body)
	if err != nil {
		return 0, err
	}
	switch {
	case resp.StatusCode == http.StatusServiceUnavailable:
		return retryAfter(resp.Header.Get("Retry-After")), nil
	case resp.StatusCode != http.StatusOK:
		return 0, fmt.Errorf("status %d: %.200s", resp.StatusCode, respBody)
	}
	if rejected := sender.ParseRejected(respBody); rejected > 0 {
		return 0, fmt.Errorf("%d rows rejected", rejected)
	}
	return 0, nil
}

func retryAfter(header string) time.Duration {
	if seconds, err := strconv.Atoi(header); err == nil && seconds > 0 {
		return time.Duration(seconds) * time.Second
	}
	return time.Second
}
