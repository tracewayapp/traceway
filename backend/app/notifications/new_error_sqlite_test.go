//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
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

func TestQueuedSinceFindsTheAlertOfAnotherInstance(t *testing.T) {
	fixture := setupDispatchDB(t)
	now := time.Now().UTC()
	msg := Message{Subject: "s", Body: "b", DedupToken: "hash"}
	queued, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]bool, error) {
		id, err := transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{
			ProjectId: fixture.Rule.ProjectId, ChannelId: fixture.Rule.ChannelId, Name: "New errors", RuleType: "new_error",
			Config: []byte("{}"), Enabled: true, CreatedAt: now.Add(-time.Hour), UpdatedAt: now.Add(-time.Hour),
		})
		if err != nil {
			return nil, err
		}
		rule := *fixture.Rule
		rule.Id = id
		if _, err := enqueueRuleMessage(tx, &rule, fixture.Channel, msg); err != nil {
			return nil, err
		}
		other := msg
		other.DedupToken = "another"
		var found []bool
		for _, ask := range []struct {
			msg   Message
			after time.Time
		}{{msg, now.Add(-time.Minute)}, {other, now.Add(-time.Minute)}, {msg, now.Add(time.Minute)}} {
			queued, err := transactional.OutboxRepository.QueuedSince(tx, alertKey(&rule, ask.msg), id, ask.after)
			if err != nil {
				return nil, err
			}
			found = append(found, queued)
		}
		return found, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if !queued[0] || queued[1] || queued[2] {
		t.Fatalf("queued = %v, want only the first", queued)
	}
}
