//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

func storeUpload(t *testing.T, projectId uuid.UUID, hash string, recordedAt ...time.Time) hooks.ReportEvent {
	t.Helper()
	event := hooks.ReportEvent{ProjectId: projectId}
	for _, at := range recordedAt {
		event.ExceptionHashes = append(event.ExceptionHashes, hash)
		event.Exceptions = append(event.Exceptions, models.ExceptionStackTrace{
			Id: uuid.New(), ProjectId: projectId, ExceptionHash: hash, StackTrace: "TypeError: x\n    at f", RecordedAt: at,
		})
	}
	if err := telemetry.ExceptionStackTraceRepository.InsertAsync(context.Background(), event.Exceptions); err != nil {
		t.Fatalf("store exceptions: %v", err)
	}
	return event
}

func TestNewErrorIsReportedOnceHoweverUploadsArrive(t *testing.T) {
	fixture := setupDispatchDB(t)
	fixture.Rule.CooldownMinutes = 0
	projectId := fixture.Rule.ProjectId
	now := time.Now().UTC()
	alerts := 0
	expect := func(what string, added int, events ...hooks.ReportEvent) {
		t.Helper()
		for _, event := range events {
			evaluateNewError(context.Background(), fixture.Rule, event)
		}
		alerts += added
		if got := len(outboxRows(t)); got != alerts {
			t.Fatalf("%s: %d alerts, want %d", what, got, alerts)
		}
	}

	first := storeUpload(t, projectId, "together", now.Add(-time.Second), now)
	second := storeUpload(t, projectId, "together", now.Add(-500*time.Millisecond))
	third := storeUpload(t, projectId, "together", now.Add(-300*time.Millisecond))
	expect("stored together", 1, third, second, first)
	expect("again", 0, storeUpload(t, projectId, "together", now))

	storeUpload(t, projectId, "old", now.Add(-time.Hour))
	expect("an old issue", 0, storeUpload(t, projectId, "old", now))
	expect("an old issue, from a device that was offline", 0, storeUpload(t, projectId, "old", now.Add(-2*time.Hour)))

	if err := telemetry.ExceptionStackTraceRepository.ArchiveByHashes(context.Background(), projectId, []string{"old"}); err != nil {
		t.Fatalf("archive: %v", err)
	}
	expect("an archived issue with a late pre-archive occurrence", 0, storeUpload(t, projectId, "old", now.Add(-3*time.Hour)))
	later := time.Now().UTC().Add(time.Second)
	first = storeUpload(t, projectId, "old", later)
	second = storeUpload(t, projectId, "old", later.Add(time.Second))
	expect("an archived issue that returns", 1, second, first)
}
