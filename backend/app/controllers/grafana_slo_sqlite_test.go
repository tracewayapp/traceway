//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"encoding/json"
	"net/http"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

func TestGrafanaMixedSourcesAsSLIs(t *testing.T) {
	f := setupAgentFixture(t)
	_, _, session := f.member(t, "mixed@example.com", "user")
	scope := "?projectId=" + f.project.Id.String()
	at := time.Now().UTC().Truncate(5 * time.Minute).Add(-time.Minute)
	if err := telemetry.LogRecordRepository.InsertAsync(t.Context(), []models.LogRecord{
		{Id: uuid.New(), ProjectId: f.project.Id, Timestamp: at, ServiceName: "checkout", Body: "failed"},
		{Id: uuid.New(), ProjectId: f.project.Id, Timestamp: at, ServiceName: "unrelated", Body: "failed"},
	}); err != nil {
		t.Fatal(err)
	}
	if err := telemetry.MetricPointRepository.InsertAsync(t.Context(), []models.MetricPoint{
		{ProjectId: f.project.Id, Name: "queue.depth", Value: 1, Tags: map[string]string{}, RecordedAt: at},
	}); err != nil {
		t.Fatal(err)
	}
	doc := json.RawMessage(`{
 "title":"Queue and errors",
 "__inputs":[{"type":"datasource","name":"DS_LOG","pluginId":"loki"}],
 "templating":{"list":[{"type":"query","name":"svc","current":{"value":"checkout"}}]},
 "panels":[{"type":"timeseries","title":"Checkout","datasource":{"type":"mixed"},"targets":[
 {"datasource":{"type":"prometheus"},"expr":"sum(max_over_time(queue_depth[$__interval]))"},
 {"datasource":"${DS_LOG}","expr":"sum(count_over_time({service_name=\"$svc\"}[$__auto]))"}
 ]} ]}`)
	rec := f.do(t, session, http.MethodPost, "/api/dashboards/import/grafana"+scope, map[string]any{"grafana": doc})
	var imported struct {
		Dashboard DashboardListItem
		Warnings  []string
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &imported); err != nil || rec.Code != 201 || len(imported.Warnings) == 0 {
		t.Fatalf("import: %d %s", rec.Code, rec.Body)
	}
	rec = f.do(t, session, http.MethodGet, "/api/dashboards/"+itoa(imported.Dashboard.Id)+scope, nil)
	var dashboard struct {
		Widgets []struct {
			Config struct{ Sources []MetricQueryItem }
		}
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &dashboard); err != nil || rec.Code != 200 || len(dashboard.Widgets) != 1 || len(dashboard.Widgets[0].Config.Sources) != 2 {
		t.Fatalf("dashboard: %d %s", rec.Code, rec.Body)
	}
	for i, src := range dashboard.Widgets[0].Config.Sources {
		if src.Type != []string{"promql", "logql"}[i] {
			t.Fatalf("source %d: %+v", i, src)
		}
		rec = f.do(t, session, http.MethodPost, "/api/slos/preview"+scope, map[string]any{
			"sliKind": "metric", "bucketMinutes": 5, "sliConfig": map[string]any{"type": src.Type, "query": src.Query, "operator": "lt", "threshold": 2},
		})
		var preview struct{ Good, Total int }
		if err := json.Unmarshal(rec.Body.Bytes(), &preview); err != nil || rec.Code != 200 || preview.Good != 1 || preview.Total != 1 {
			t.Errorf("%s preview: %d %s", src.Type, rec.Code, rec.Body)
		}
	}
}
