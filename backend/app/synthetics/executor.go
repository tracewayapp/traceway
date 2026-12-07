package synthetics

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// browserExecWakeCh nudges the embedded browser executor loop separately from
// the http/tcp loop, so a 2-minute browser run never delays fast probes.
var browserExecWakeCh = make(chan struct{}, 1)

type localExecutor struct {
	owner        string
	claimCtx     context.Context
	cancelClaims context.CancelFunc
	claimMu      sync.RWMutex
	hasClaimed   atomic.Bool
	batches      sync.WaitGroup
}

func newLocalExecutor() *localExecutor {
	ctx, cancel := context.WithCancel(context.Background())
	return &localExecutor{owner: "backend:" + uuid.NewString(), claimCtx: ctx, cancelClaims: cancel}
}

var executor = newLocalExecutor()

func Stop(ctx context.Context) {
	executor.stop(ctx)
}

func (e *localExecutor) stop(ctx context.Context) {
	e.cancelClaims()
	grace := 2 * time.Second
	if deadline, ok := ctx.Deadline(); ok {
		grace = min(grace, time.Until(deadline)/2)
	}
	timer := time.NewTimer(grace)
	defer timer.Stop()
	claimsDone := make(chan struct{})
	drained := make(chan struct{})
	go func() {
		// Once every admitted claim has committed, no new batch can register.
		e.claimMu.Lock()
		e.claimMu.Unlock()
		close(claimsDone)
		e.batches.Wait()
		close(drained)
	}()
	select {
	case <-claimsDone:
	case <-ctx.Done():
		return
	}
	if !e.hasClaimed.Load() {
		return
	}
	select {
	case <-drained:
	case <-timer.C:
	case <-ctx.Done():
		return
	}
	if err := transactional.CheckRunRepository.ReleaseClaimedBy(ctx, e.owner, time.Now().UTC()); err != nil {
		traceway.CaptureException(fmt.Errorf("failed to release claimed synthetic runs on shutdown: %w", err))
	}
}

func startExecutor(ctx context.Context) {
	go executorLoop(ctx, wakeCh, func(now time.Time) {
		executor.executeBatch(ctx, now, [3]string{models.CheckTypeHttp, models.CheckTypeTcp, models.CheckTypeTcp}, httpConcurrency())
	})
	if BrowserMode() == BrowserModeEmbedded {
		go executorLoop(ctx, browserExecWakeCh, func(now time.Time) {
			executor.executeBatch(ctx, now, [3]string{models.CheckTypeBrowser, models.CheckTypeBrowser, models.CheckTypeBrowser}, browserConcurrency())
		})
	}
}

func executorLoop(ctx context.Context, wake <-chan struct{}, tick func(now time.Time)) {
	defer traceway.Recover()

	ticker := time.NewTicker(pollInterval())
	defer ticker.Stop()
	for ctx.Err() == nil {
		tick(time.Now().UTC())
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		case <-wake:
		}
	}
}

// ExecuteOnce claims and executes every currently claimable run class this
// instance handles. Exported so tests can drive the executor deterministically.
func ExecuteOnce(ctx context.Context, now time.Time) {
	executor.executeBatch(ctx, now, [3]string{models.CheckTypeHttp, models.CheckTypeTcp, models.CheckTypeTcp}, httpConcurrency())
	if BrowserMode() == BrowserModeEmbedded {
		executor.executeBatch(ctx, now, [3]string{models.CheckTypeBrowser, models.CheckTypeBrowser, models.CheckTypeBrowser}, browserConcurrency())
	}
}

func (e *localExecutor) executeBatch(ctx context.Context, now time.Time, types [3]string, concurrency int) {
	claimed, full, err := e.claimBatch(ctx, now, types)
	if err != nil {
		traceway.CaptureException(fmt.Errorf("synthetics executor claim failed: %w", err))
		return
	}
	if len(claimed) == 0 {
		return
	}
	defer e.batches.Done()

	var wg sync.WaitGroup
	sem := make(chan struct{}, concurrency)
dispatch:
	for _, item := range claimed {
		select {
		case <-e.claimCtx.Done():
			break dispatch
		case sem <- struct{}{}:
		}
		wg.Add(1)
		go func(item claimedRun) {
			defer wg.Done()
			defer func() { <-sem }()
			defer traceway.Recover()
			select {
			case <-e.claimCtx.Done():
				return
			default:
			}
			if !mayReplay(item.check) {
				won, err := transactional.CheckRunRepository.ClosePickupWindow(e.claimCtx, item.run.Id, e.owner)
				if err != nil && e.claimCtx.Err() == nil {
					traceway.CaptureExceptionContext(ctx, fmt.Errorf("protect synthetic run %d from replay: %w", item.run.Id, err))
				}
				if err != nil || !won {
					return
				}
			}
			outcome := executeProbe(ctx, item.check)
			if _, err := ProcessOutcome(ctx, item.run, e.owner, outcome); err != nil {
				traceway.CaptureExceptionContext(ctx, err)
			}
		}(item)
	}
	wg.Wait()

	if full {
		// A full batch means more runs may already be claimable.
		Wake()
	}
}

type claimedRun struct {
	run   *models.CheckRun
	check *models.SyntheticCheck
}

func (e *localExecutor) claimBatch(ctx context.Context, now time.Time, types [3]string) ([]claimedRun, bool, error) {
	e.claimMu.RLock()
	defer e.claimMu.RUnlock()
	select {
	case <-e.claimCtx.Done():
		return nil, false, nil
	default:
	}
	claimCtx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	stopCancel := context.AfterFunc(e.claimCtx, cancel)
	defer cancel()
	defer stopCancel()
	claimedCount := 0
	claimed, err := db.ExecuteCancellableTransaction(claimCtx, func(tx *sql.Tx) ([]claimedRun, error) {
		statements := db.BindTransaction(claimCtx, tx)
		due, err := transactional.CheckRunRepository.FindClaimable(statements, types[0], types[1], types[2], now, claimBatchSize)
		if err != nil {
			return nil, err
		}
		claimedCount = len(due)
		claimed := make([]claimedRun, 0, len(due))
		for _, run := range due {
			won, err := transactional.CheckRunRepository.Claim(statements, run.Id, e.owner, now)
			if err != nil {
				return nil, err
			}
			if !won {
				continue
			}
			check, err := transactional.SyntheticCheckRepository.FindById(statements, run.CheckId)
			if err != nil {
				return nil, err
			}
			if check == nil {
				// Deleted since the run was queued; the cascade removed the
				// row already (or will), nothing to execute.
				continue
			}
			run.ClaimedBy = e.owner
			claimed = append(claimed, claimedRun{run: run, check: check})
		}
		return claimed, nil
	})
	if err != nil && claimCtx.Err() != nil {
		return nil, false, nil
	}
	if err == nil && len(claimed) > 0 {
		e.hasClaimed.Store(true)
		e.batches.Add(1)
	}
	return claimed, claimedCount == claimBatchSize, err
}

func mayReplay(check *models.SyntheticCheck) bool {
	switch check.CheckType {
	case models.CheckTypeTcp:
		return true
	case models.CheckTypeHttp:
		var cfg models.HttpCheckConfig
		if json.Unmarshal(check.Config, &cfg) == nil {
			switch strings.ToUpper(strings.TrimSpace(cfg.Method)) {
			case "", http.MethodGet, http.MethodHead, http.MethodOptions:
				return true
			}
		}
	}
	return false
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
