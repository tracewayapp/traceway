//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func TestFiredNotificationSearchMatchesWildcardsLiterally(t *testing.T) {
	dbtest.SetupSQLite(t)
	ctx := context.Background()
	repo := &firedNotificationRepository{}
	projectId := uuid.New()
	for _, name := range []string{"cpu_usage", "cpuXusage", "errors above 5%", "errors above 50", `path C:\tmp`} {
		if err := repo.Insert(ctx, shared.FiredNotification{ProjectId: projectId, RuleName: name, FiredAt: time.Now().UTC()}); err != nil {
			t.Fatal(err)
		}
	}

	for search, want := range map[string]string{"cpu_": "cpu_usage", "5%": "errors above 5%", `c:\`: `path C:\tmp`} {
		items, total, err := repo.FindByProject(ctx, projectId, 1, 10, search, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		if total != 1 || len(items) != 1 || items[0].RuleName != want {
			var got []string
			for _, item := range items {
				got = append(got, item.RuleName)
			}
			t.Errorf("search %q: total %d, got %q, want only %q", search, total, got, want)
		}
	}
}
