package synthetics

import (
	"context"
	"database/sql"
	"fmt"
	"sync/atomic"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

var executedTotal uint64

// Outcome is one executed probe's result, produced by the in-process runners
// or posted by a remote runner.
type Outcome struct {
	Status           string // models.CheckResultUp or models.CheckResultDown
	LatencyMs        float64
	StatusCode       int
	ErrorMsg         string
	ScreenshotKey    string
	OutputKey        string
	TlsDaysRemaining int
	ExecutedBy       string
	ExecutedAt       time.Time
}

// transitionWriterAttempts bounds how often a transition's alerts are tried
// before the transition commits without them.
const transitionWriterAttempts = 2

// ProcessOutcome commits the monitor, incident, alert scheduling and claim
// deletion together, and reports whether this call finalized the run. Probe
// history is written to the telemetry store after that commit. The monitor
// never waits on its alerts: if they cannot be scheduled, they are rolled
// back to a savepoint and reported, and the transition commits without them.
// An error therefore means the state itself could not be stored, and the run
// stays claimed for a retry.
func ProcessOutcome(ctx context.Context, run *models.CheckRun, claimedBy string, outcome Outcome) (bool, error) {
	type finalization struct {
		finalized   bool
		afterCommit func()
		alertErr    error
	}
	result, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (finalization, error) {
		var res finalization
		won, err := transactional.CheckRunRepository.DeleteClaimedBy(tx, run.Id, claimedBy)
		if err != nil {
			return res, err
		}
		if !won {
			// A stale-claim reclaim handed this run to someone else, or the
			// check (and its runs, via cascade) was deleted mid-flight.
			return res, nil
		}
		check, err := transactional.SyntheticCheckRepository.FindByIdForUpdate(tx, run.CheckId)
		if err != nil {
			return res, err
		}
		if check == nil {
			return res, nil
		}

		fromStatus := check.CurrentStatus
		toStatus := fromStatus
		consecutiveFailures := 0
		if outcome.Status == models.CheckResultUp {
			toStatus = models.CheckStatusUp
		} else {
			consecutiveFailures = check.ConsecutiveFailures + 1
			threshold := check.FailureThreshold
			if threshold < 1 {
				threshold = 1
			}
			if consecutiveFailures >= threshold {
				toStatus = models.CheckStatusDown
			}
		}

		var stateChangedAt *time.Time
		if toStatus != fromStatus {
			stateChangedAt = &outcome.ExecutedAt
		}
		if err := transactional.SyntheticCheckRepository.ApplyRunState(tx, check.Id, toStatus, consecutiveFailures, outcome.ExecutedAt, stateChangedAt); err != nil {
			return res, err
		}
		// Mirror the persisted state onto the struct handed to the transition
		// writer; the "N consecutive failures" in the alert must be the post-run count.
		check.CurrentStatus = toStatus
		check.ConsecutiveFailures = consecutiveFailures
		check.LastRunAt = &outcome.ExecutedAt
		if stateChangedAt != nil {
			check.LastStateChangeAt = stateChangedAt
		}

		if toStatus == models.CheckStatusDown && fromStatus != models.CheckStatusDown {
			open, err := transactional.CheckIncidentRepository.FindOpenByCheck(tx, check.Id)
			if err != nil {
				return res, err
			}
			if open == nil {
				incident := &models.CheckIncident{
					CheckId:      &check.Id,
					ProjectId:    &check.ProjectId,
					StartedAt:    outcome.ExecutedAt,
					ErrorMessage: outcome.ErrorMsg,
				}
				incidentId, err := transactional.CheckIncidentRepository.Open(tx, incident)
				if err != nil {
					return res, err
				}
				update := &models.IncidentUpdate{
					IncidentId: incidentId,
					Status:     models.IncidentUpdateInvestigating,
					CreatedAt:  outcome.ExecutedAt,
				}
				if _, err := transactional.IncidentUpdateRepository.Create(tx, update); err != nil {
					return res, err
				}
			}
		}
		if toStatus == models.CheckStatusUp && fromStatus == models.CheckStatusDown {
			open, err := transactional.CheckIncidentRepository.FindOpenByCheck(tx, check.Id)
			if err != nil {
				return res, err
			}
			if open != nil {
				if err := transactional.CheckIncidentRepository.Resolve(tx, open.Id, outcome.ExecutedAt); err != nil {
					return res, err
				}
				update := &models.IncidentUpdate{
					IncidentId: open.Id,
					Status:     models.IncidentUpdateResolved,
					CreatedAt:  outcome.ExecutedAt,
				}
				if _, err := transactional.IncidentUpdateRepository.Create(tx, update); err != nil {
					return res, err
				}
			}
		}

		res.finalized = true
		writer := transitionWriter
		if writer != nil && fromStatus != toStatus && (toStatus == models.CheckStatusDown || fromStatus == models.CheckStatusDown) {
			tr := StateTransition{Check: *check, From: fromStatus, To: toStatus, ErrorMsg: outcome.ErrorMsg, At: outcome.ExecutedAt}
			res.alertErr, err = db.SavepointRetry(tx, "monitor_alerts", transitionWriterAttempts, func() error {
				afterCommit, err := writer(tx, tr)
				res.afterCommit = afterCommit
				return err
			})
			if err != nil {
				return res, err
			}
			if res.alertErr != nil {
				res.afterCommit = nil
			}
		}
		return res, nil
	})
	if err != nil {
		return false, fmt.Errorf("failed to finalize check run %d: %w", run.Id, err)
	}
	if !result.finalized {
		return false, nil
	}

	if result.alertErr != nil {
		traceway.CaptureExceptionContext(ctx, fmt.Errorf("monitor %d changed state without its alerts (run=%d): %w", run.CheckId, run.Id, result.alertErr))
	}
	if result.afterCommit != nil {
		result.afterCommit()
	}
	atomic.AddUint64(&executedTotal, 1)

	insertErr := telemetry.CheckResultRepository.Insert(ctx, telemetry.CheckResult{
		ProjectId:        run.ProjectId,
		CheckId:          run.CheckId,
		RunId:            run.Id,
		CheckType:        run.CheckType,
		RecordedAt:       run.ScheduledFor,
		ExecutedAt:       outcome.ExecutedAt,
		Status:           outcome.Status,
		LatencyMs:        outcome.LatencyMs,
		StatusCode:       outcome.StatusCode,
		ErrorMsg:         outcome.ErrorMsg,
		ExecutedBy:       outcome.ExecutedBy,
		ScreenshotKey:    outcome.ScreenshotKey,
		OutputKey:        outcome.OutputKey,
		TlsDaysRemaining: outcome.TlsDaysRemaining,
	})
	if insertErr != nil {
		traceway.CaptureException(fmt.Errorf("failed to record check result (check=%d run=%d): %w", run.CheckId, run.Id, insertErr))
	}
	return true, nil
}
