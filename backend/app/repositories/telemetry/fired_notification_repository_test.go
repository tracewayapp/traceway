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
	other.Subject = "écart de 50% ce matin"
	unrelated := match
	unrelated.ProjectId = uuid.New()
	for _, n := range []FiredNotification{match, other, unrelated} {
		if err := FiredNotificationRepository.Insert(t.Context(), n); err != nil {
			t.Fatal(err)
		}
	}

	for _, tc := range []struct{ search, want string }{
		{"cpu_", match.RuleName},
		{`OPS\`, match.RuleName},
		{"5%", match.RuleName},
		{"ÉCART DE 5%", match.RuleName},
		{"ÉCART DE 50%", other.RuleName},
	} {
		items, total, err := FiredNotificationRepository.FindByProject(t.Context(), projectId, 1, 10, tc.search, nil, nil)
		if err != nil {
			t.Fatalf("search %q: %v", tc.search, err)
		}
		if total != 1 || len(items) != 1 || items[0].RuleName != tc.want {
			var got []string
			for _, item := range items {
				got = append(got, item.RuleName)
			}
			t.Errorf("search %q: total %d, got %q, want only %q", tc.search, total, got, tc.want)
		}
	}
}
