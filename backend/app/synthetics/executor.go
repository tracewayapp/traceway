package synthetics

import (
	"context"
	"database/sql"
	"fmt"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// browserExecWakeCh nudges the embedded browser executor loop separately from
// the http/tcp loop, so a 2-minute browser run never delays fast probes.
var browserExecWakeCh = make(chan struct{}, 1)

var (
	// claimMu orders a claim against Stop, so a batch that is claiming while
	// the process stops cannot leave a claim behind after Stop released them.
	claimMu  sync.RWMutex
	stopping atomic.Bool
)

// Stop hands the runs this instance claimed back to the queue before the
// process exits. A claim left behind is only reclaimed after staleClaimAge,
// when the run has already expired (expiry is at most maxRunExpiry), so every
// probe in flight during a deploy was recorded as missed. The next instance
// executes a released run; a probe that still finishes here has lost its
// claim and ProcessOutcome discards it. Every later batch claims nothing.
// Runs claimed by remote runners are theirs to finish and are left alone.
func Stop(ctx context.Context) {
	stopping.Store(true)
	released := make(chan struct{})
	go func() {
		defer traceway.Recover()
		defer close(released)
		claimMu.Lock()
		defer claimMu.Unlock()
		if _, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (struct{}, error) {
			return struct{}{}, transactional.CheckRunRepository.ReleaseClaimedBy(tx, instanceName)
		}); err != nil {
			traceway.CaptureException(fmt.Errorf("failed to release claimed synthetic runs on shutdown: %w", err))
		}
	}()
	// The transaction ignores ctx, so a hung database must not hold the
	// process past its shutdown budget.
	select {
	case <-released:
	case <-ctx.Done():
	}
}

func startExecutor(ctx context.Context) {
	go executorLoop(ctx, wakeCh, func(now time.Time) {
		executeBatch(ctx, now, [3]string{models.CheckTypeHttp, models.CheckTypeTcp, models.CheckTypeTcp}, httpConcurrency())
	})
	if BrowserMode() == BrowserModeEmbedded {
		go executorLoop(ctx, browserExecWakeCh, func(now time.Time) {
			executeBatch(ctx, now, [3]string{models.CheckTypeBrowser, models.CheckTypeBrowser, models.CheckTypeBrowser}, browserConcurrency())
		})
	}
}

func executorLoop(ctx context.Context, wake <-chan struct{}, tick func(now time.Time)) {
	defer traceway.Recover()

	ticker := time.NewTicker(pollInterval())
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		case <-wake:
		}
		tick(time.Now().UTC())
	}
}

// ExecuteOnce claims and executes every currently claimable run class this
// instance handles. Exported so tests can drive the executor deterministically.
func ExecuteOnce(ctx context.Context, now time.Time) {
	executeBatch(ctx, now, [3]string{models.CheckTypeHttp, models.CheckTypeTcp, models.CheckTypeTcp}, httpConcurrency())
	if BrowserMode() == BrowserModeEmbedded {
		executeBatch(ctx, now, [3]string{models.CheckTypeBrowser, models.CheckTypeBrowser, models.CheckTypeBrowser}, browserConcurrency())
	}
}

func executeBatch(ctx context.Context, now time.Time, types [3]string, concurrency int) {
	type claimedRun struct {
		run   *models.CheckRun
		check *models.SyntheticCheck
	}
	claimMu.RLock()
	if stopping.Load() {
		claimMu.RUnlock()
		return
	}
	claimedCount := 0
	claimed, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) ([]claimedRun, error) {
		due, err := transactional.CheckRunRepository.FindClaimable(tx, types[0], types[1], types[2], now, claimBatchSize)
		if err != nil {
			return nil, err
		}
		claimedCount = len(due)
		claimed := make([]claimedRun, 0, len(due))
		for _, run := range due {
			won, err := transactional.CheckRunRepository.Claim(tx, run.Id, instanceName, now)
			if err != nil {
				return nil, err
			}
			if !won {
				continue
			}
			check, err := transactional.SyntheticCheckRepository.FindById(tx, run.CheckId)
			if err != nil {
				return nil, err
			}
			if check == nil {
				// Deleted since the run was queued; the cascade removed the
				// row already (or will), nothing to execute.
				continue
			}
			run.ClaimedBy = instanceName
			claimed = append(claimed, claimedRun{run: run, check: check})
		}
		return claimed, nil
	})
	claimMu.RUnlock()
	if err != nil {
		traceway.CaptureException(fmt.Errorf("synthetics executor claim failed: %w", err))
		return
	}

	var wg sync.WaitGroup
	sem := make(chan struct{}, concurrency)
	for _, item := range claimed {
		wg.Add(1)
		sem <- struct{}{}
		go func(item claimedRun) {
			defer traceway.Recover()
			defer wg.Done()
			defer func() { <-sem }()
			outcome := executeProbe(ctx, item.check)
			if _, err := ProcessOutcome(ctx, item.run, instanceName, outcome); err != nil {
				traceway.CaptureExceptionContext(ctx, err)
			}
		}(item)
	}
	wg.Wait()

	if claimedCount == claimBatchSize {
		// A full batch means more runs may already be claimable.
		Wake()
	}
}

// executeProbe runs one check with its timeout and normalizes the outcome.
func executeProbe(ctx context.Context, check *models.SyntheticCheck) Outcome {
	probeCtx, cancel := context.WithTimeout(ctx, EffectiveTimeout(check))
	defer cancel()

	started := time.Now().UTC()
	var outcome Outcome
	switch check.CheckType {
	case models.CheckTypeHttp:
		outcome = probeHttp(probeCtx, check)
	case models.CheckTypeTcp:
		outcome = probeTcp(probeCtx, check)
	case models.CheckTypeBrowser:
		outcome = probeBrowser(probeCtx, check)
	default:
		outcome = Outcome{Status: models.CheckResultDown, ErrorMsg: "unknown check type " + check.CheckType, TlsDaysRemaining: -1}
	}
	outcome.ExecutedAt = started
	if outcome.ExecutedBy == "" {
		outcome.ExecutedBy = "embedded"
	}
	return outcome
}
