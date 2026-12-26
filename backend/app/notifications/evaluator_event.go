//go:build telemetry_ch

package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

func evaluateNewError(ctx context.Context, rule *models.NotificationRuleWithChannel, event hooks.ReportEvent) {
	var cfg newErrorConfig
	json.Unmarshal(rule.Config, &cfg)

	// Without a cooldown too, uploads that arrive together report an issue once.
	cooldown := time.Duration(max(rule.CooldownMinutes, 1)) * time.Minute
	for hash, batchOccurrences := range countOccurrences(event.ExceptionHashes) {
		dedupKey := errorDedupKey(rule.Id, hash)
		if dedup.isDuplicate(dedupKey, cooldown) {
			continue
		}

		var count uint64
		err := chdb.Conn.QueryRow(ctx,
			"SELECT count() FROM exceptions_v2 WHERE project_id = ? AND exception_hash = ?",
			event.ProjectId, hash).Scan(&count)
		if err != nil {
			traceway.CaptureException(fmt.Errorf("new_error check failed: %w", err))
			continue
		}

		if count > uint64(batchOccurrences) {
			isNew, err := beganWith(ctx, event, hash)
			if err != nil {
				traceway.CaptureException(fmt.Errorf("new_error first occurrence check failed: %w", err))
				continue
			}
			if !isNew {
				continue
			}
		}

		details := exceptionDetails(ctx, event, hash)

		if shouldIgnore(details.ErrorType, cfg.IgnorePatterns) {
			continue
		}

		projectName := getProjectName(ctx, rule.ProjectId)
		msg := buildNewErrorMessage(details, projectName)
		// Record before dispatch: a persistently failing dispatch retries once
		// per cooldown window, never on every ingest event.
		dedup.record(dedupKey)
		dispatch(ctx, rule, msg)
	}
}

// beganWith reports whether an issue that has more occurrences than the event brought is new all the
// same. Uploads that arrive together are all stored before the first of them is evaluated, so each finds
// the others' occurrences: the one that has the earliest reports the issue. An archived issue starts over.
func beganWith(ctx context.Context, event hooks.ReportEvent, hash string) (bool, error) {
	issue := "FROM exceptions_v2 WHERE project_id = ? AND exception_hash = ?"
	args := []any{event.ProjectId, hash}

	var archived uint64
	if err := chdb.Conn.QueryRow(ctx,
		"SELECT count() FROM archived_exceptions FINAL WHERE project_id = ? AND exception_hash = ?",
		args...).Scan(&archived); err != nil {
		return false, err
	}
	if archived > 0 {
		issue += " AND recorded_at > (SELECT max(archived_at) FROM archived_exceptions FINAL WHERE project_id = ? AND exception_hash = ?)"
		args = append(args, args...)
	}

	from, to, ids := arrivedWith(event, hash)
	var others uint64
	if err := chdb.Conn.QueryRow(ctx,
		"SELECT count() "+issue+" AND (recorded_at < ? OR recorded_at > ?)",
		append(slices.Clone(args), from, to)...).Scan(&others); err != nil {
		return false, err
	}
	if others > 0 {
		return false, nil
	}

	var first uuid.UUID
	err := chdb.Conn.QueryRow(ctx, "SELECT id "+issue+" ORDER BY recorded_at, id LIMIT 1", args...).Scan(&first)
	if errors.Is(err, sql.ErrNoRows) {
		// Everything was recorded before the issue was archived, so it has not recurred since.
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return ids[first], nil
}

func evaluateErrorRegression(ctx context.Context, rule *models.NotificationRuleWithChannel, event hooks.ReportEvent) {
	for hash := range countOccurrences(event.ExceptionHashes) {
		dedupKey := errorDedupKey(rule.Id, hash)
		if dedup.isDuplicate(dedupKey, time.Duration(rule.CooldownMinutes)*time.Minute) {
			continue
		}

		// Check if this hash was previously archived (resolved)
		var count uint64
		err := chdb.Conn.QueryRow(ctx,
			"SELECT count() FROM archived_exceptions FINAL WHERE project_id = ? AND exception_hash = ?",
			event.ProjectId, hash).Scan(&count)
		if err != nil {
			traceway.CaptureException(fmt.Errorf("error_regression check failed: %w", err))
			continue
		}

		if count == 0 {
			continue
		}

		details := exceptionDetails(ctx, event, hash)
		projectName := getProjectName(ctx, rule.ProjectId)
		msg := buildErrorRegressionMessage(details, projectName)
		// Record before dispatch: a persistently failing dispatch retries once
		// per cooldown window, never on every ingest event.
		dedup.record(dedupKey)
		dispatch(ctx, rule, msg)
	}
}

func getExceptionDetails(ctx context.Context, projectId uuid.UUID, hash string) ExceptionDetails {
	exception := models.ExceptionStackTrace{ProjectId: projectId, ExceptionHash: hash}
	var attributesJSON string
	err := chdb.Conn.QueryRow(ctx,
		"SELECT id, trace_id, span_id, stack_trace, attributes, app_version, server_name, recorded_at FROM exceptions_v2 WHERE project_id = ? AND exception_hash = ? ORDER BY recorded_at DESC LIMIT 1",
		projectId, hash).Scan(&exception.Id, &exception.TraceId, &exception.SpanId, &exception.StackTrace, &attributesJSON, &exception.AppVersion, &exception.ServerName, &exception.RecordedAt)
	if err != nil {
		return unknownException(hash, err)
	}
	exception.Attributes = parseStoredAttributes(attributesJSON)
	return describeException(ctx, exception)
}
