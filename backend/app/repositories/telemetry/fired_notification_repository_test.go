package telemetry

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"
)

func TestFiredNotificationRepository_Insert(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	now := truncateMs(time.Now().UTC())

	n := makeFiredNotification(projectId, "High Error Rate", "sent", now)

	err := FiredNotificationRepository.Insert(ctx, n)
	if err != nil {
		t.Fatalf("Insert failed: %v", err)
	}
}

func TestFiredNotificationRepository_InsertMultiple(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	now := truncateMs(time.Now().UTC())

	for i := 0; i < 5; i++ {
		n := makeFiredNotification(projectId, "Alert Rule", "sent", now.Add(time.Duration(i)*time.Minute))
		if err := FiredNotificationRepository.Insert(ctx, n); err != nil {
			t.Fatalf("Insert %d failed: %v", i, err)
		}
	}
}

func TestFiredNotificationSearchMatchesWildcardsLiterally(t *testing.T) {
	setupTestDB(t)
	projectId := uuid.New()
	now := truncateMs(time.Now().UTC())
	match := makeFiredNotification(projectId, "CPU_usage", "sent", now)
	match.ChannelName = `ops\alerts`
	match.Subject = "Écart de 5% ce matin"
	other := makeFiredNotification(projectId, "CPUxusage", "sent", now)
	other.ChannelName = "ops%"
	other.Subject = "Écart de 50 ce matin"
	for _, n := range []FiredNotification{match, other} {
		if err := FiredNotificationRepository.Insert(t.Context(), n); err != nil {
			t.Fatal(err)
		}
	}

	for _, search := range []string{"cpu_", `OPS\`, "5%", "ÉCART DE 5%"} {
		items, total, err := FiredNotificationRepository.FindByProject(t.Context(), projectId, 1, 10, search, nil, nil)
		if err != nil {
			t.Fatalf("search %q: %v", search, err)
		}
		if total != 1 || len(items) != 1 || items[0].RuleName != match.RuleName {
			var got []string
			for _, item := range items {
				got = append(got, item.RuleName)
			}
			t.Errorf("search %q: total %d, got %q, want only %q", search, total, got, match.RuleName)
		}
	}
}
