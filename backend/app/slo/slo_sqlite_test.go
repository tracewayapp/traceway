//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package slo

import (
	"context"
	"database/sql"
	"fmt"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func setupSLODB(t *testing.T) uuid.UUID {
	t.Helper()
	dbtest.SetupSQLite(t)
	windowCaches = map[int]*windowCache{}
	project, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
		return transactional.ProjectRepository.Create(tx, "slo-test", "gin")
	})
	if err != nil {
		t.Fatalf("create project: %v", err)
	}
	return project.Id
}

func createTestSLO(t *testing.T, projectId uuid.UUID, kind, config string, target float64, windowDays, bucketMinutes int) *models.SLO {
	t.Helper()
	now := time.Now().UTC()
	entity := &models.SLO{
		ProjectId: projectId, Name: "test", SliKind: kind, SliConfig: models.JSONText(config),
		TargetPercent: target, WindowDays: windowDays, BucketMinutes: bucketMinutes, Enabled: true,
		Status: models.SLOStatusNoData, CreatedAt: now, UpdatedAt: now,
	}
	id, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		return transactional.SLORepository.Create(tx, entity)
	})
	if err != nil {
		t.Fatalf("create slo: %v", err)
	}
	entity.Id = id
	return entity
}

func reloadSLO(t *testing.T, id int) *models.SLO {
	t.Helper()
	entity, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.SLO, error) {
		return transactional.SLORepository.FindById(tx, id)
	})
	if err != nil || entity == nil {
		t.Fatalf("reload slo %d: %v", id, err)
	}
	return entity
}

func endpointAt(projectId uuid.UUID, status int16, at time.Time) models.Endpoint {
	return models.Endpoint{Id: uuid.New(), ProjectId: projectId, Endpoint: "GET /users", Duration: 50 * time.Millisecond, RecordedAt: at, StatusCode: status, ClientIP: "127.0.0.1"}
}

func TestWorkerComputesEndpointAvailability(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	var endpoints []models.Endpoint
	for minute := 1; minute <= 20; minute++ {
		at := now.Add(-time.Duration(minute) * time.Minute)
		for i := 0; i < 9; i++ {
			endpoints = append(endpoints, endpointAt(projectId, 200, at.Add(time.Duration(i)*time.Second)))
		}
		endpoints = append(endpoints, endpointAt(projectId, 500, at.Add(9*time.Second)))
	}
	if err := telemetry.EndpointRepository.InsertAsync(ctx, endpoints); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindEndpoint, `{"endpoint":"","good":"availability"}`, 99, 7, 1)

	RunOnce(ctx, now)

	got := reloadSLO(t, entity.Id)
	if got.Status != models.SLOStatusBreached {
		t.Fatalf("90%% availability against a 99%% target is breached, got %q", got.Status)
	}
	if got.CurrentSli == nil || *got.CurrentSli < 89.9 || *got.CurrentSli > 90.1 {
		t.Fatalf("current sli: %v", got.CurrentSli)
	}
	if got.BudgetRemaining == nil || *got.BudgetRemaining > -800 {
		t.Fatalf("budget is overspent tenfold: %v", got.BudgetRemaining)
	}
	lastClosed := now.Truncate(time.Minute)
	if got.LastBucketAt == nil || !got.LastBucketAt.Equal(lastClosed) {
		t.Fatalf("last bucket = %v, want %v", got.LastBucketAt, lastClosed)
	}
	windowStart := lastClosed.Add(-7 * 24 * time.Hour)
	if got.HistoryFrom == nil || got.HistoryFrom.After(windowStart) {
		t.Fatalf("backfill of an empty week should finish in one tick: history from %v", got.HistoryFrom)
	}
	good, total, err := telemetry.SLOBucketRepository.SumRange(ctx, projectId, entity.Id, windowStart, lastClosed)
	if err != nil || good != 180 || total != 200 {
		t.Fatalf("window sums = %d/%d (%v), want 180/200", good, total, err)
	}

	late := endpointAt(projectId, 200, now.Add(-3*time.Minute).Add(20*time.Second))
	if err := telemetry.EndpointRepository.InsertAsync(ctx, []models.Endpoint{late}); err != nil {
		t.Fatal(err)
	}
	RunOnce(ctx, now.Add(time.Minute))
	RunOnce(ctx, now.Add(2*time.Minute))
	good, total, err = telemetry.SLOBucketRepository.SumRange(ctx, projectId, entity.Id, windowStart, lastClosed.Add(2*time.Minute))
	if err != nil || good != 181 || total != 201 {
		t.Fatalf("window sums after late data = %d/%d (%v), want 181/201", good, total, err)
	}
}

func TestWorkerMetricTimeslices(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(5 * time.Minute).Add(time.Minute)
	lastClosed := now.Truncate(5 * time.Minute)
	points := []models.MetricPoint{
		{ProjectId: projectId, Name: "cpu.used_pcnt", Value: 40, Tags: map[string]string{}, RecordedAt: lastClosed.Add(-5 * time.Minute).Add(10 * time.Second)},
		{ProjectId: projectId, Name: "cpu.used_pcnt", Value: 95, Tags: map[string]string{}, RecordedAt: lastClosed.Add(-10 * time.Minute).Add(10 * time.Second)},
		{ProjectId: projectId, Name: "cpu.used_pcnt", Value: 10, Tags: map[string]string{}, RecordedAt: lastClosed.Add(-15 * time.Minute).Add(10 * time.Second)},
	}
	if err := telemetry.MetricPointRepository.InsertAsync(ctx, points); err != nil {
		t.Fatal(err)
	}
	strict := createTestSLO(t, projectId, models.SLIKindMetric, `{"metricName":"cpu.used_pcnt","tags":{},"aggregation":"avg","operator":"lt","threshold":90,"missingIsBad":true}`, 99, 7, 5)
	lenient := createTestSLO(t, projectId, models.SLIKindMetric, `{"metricName":"cpu.used_pcnt","tags":{},"aggregation":"avg","operator":"lt","threshold":90,"missingIsBad":false}`, 50, 7, 5)
	since := lastClosed.Add(-30 * time.Minute)
	strict.SliSince = &since
	setSLISince(t, strict.Id, since)

	RunOnce(ctx, now)

	windowStart := lastClosed.Add(-7 * 24 * time.Hour)
	good, total, err := telemetry.SLOBucketRepository.SumRange(ctx, projectId, strict.Id, windowStart, lastClosed)
	if err != nil || total != 6 || good != 2 {
		t.Fatalf("empty slices are bad only since the definition took effect: %d/%d (%v), want 2/6", good, total, err)
	}
	good, total, err = telemetry.SLOBucketRepository.SumRange(ctx, projectId, lenient.Id, windowStart, lastClosed)
	if err != nil || total != 3 || good != 2 {
		t.Fatalf("empty slices do not count: %d/%d (%v), want 2/3", good, total, err)
	}
	if got := reloadSLO(t, lenient.Id); got.Status != models.SLOStatusOk {
		t.Fatalf("2 of 3 slices good against a 50%% target is ok, got %q", got.Status)
	}
}

func TestWorkerCountsEventsOfADistribution(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(5 * time.Minute).Add(time.Minute)
	lastClosed := now.Truncate(5 * time.Minute)
	cell := func(ago time.Duration, value float64, n int) shared.MetricHistogramCell {
		h := shared.NewHistogram()
		for i := 0; i < n; i++ {
			h.Observe(value, 1)
		}
		return shared.MetricHistogramCell{ProjectId: projectId, Name: "browser.web_vital.lcp", RecordedAt: lastClosed.Add(-ago), Dims: map[string]string{"service.version": "4.2"}, Hist: h}
	}
	if err := telemetry.MetricHistogramRepository.InsertCells(ctx, []shared.MetricHistogramCell{
		cell(4*time.Minute, 1200, 60), cell(4*time.Minute, 5000, 20), cell(12*time.Minute, 1900, 15), cell(13*time.Minute, 8000, 5),
	}); err != nil {
		t.Fatal(err)
	}
	slo := createTestSLO(t, projectId, models.SLIKindMetric, `{"metricName":"browser.web_vital.lcp","tags":{},"aggregation":"distribution","operator":"lte","threshold":2500}`, 75, 7, 5)

	RunOnce(ctx, now)

	good, total, err := telemetry.SLOBucketRepository.SumRange(ctx, projectId, slo.Id, lastClosed.Add(-7*24*time.Hour), lastClosed)
	if err != nil || total != 100 || good != 75 {
		t.Fatalf("page views under 2.5 s: %d/%d (%v), want 75/100", good, total, err)
	}
	if got := reloadSLO(t, slo.Id); got.Status != models.SLOStatusOk {
		t.Fatalf("75 of 100 good against a 75%% target is ok, got %q", got.Status)
	}
}

func TestWorkerMonitorUptime(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	at := now.Add(-5 * time.Minute)
	for i, status := range []string{"up", "up", "down", "missed", "up"} {
		result := shared.CheckResult{ProjectId: projectId, CheckId: 3, RunId: i + 1, CheckType: "http", RecordedAt: at.Add(time.Duration(i) * 10 * time.Second), ExecutedAt: at, Status: status, LatencyMs: 12}
		if err := telemetry.CheckResultRepository.Insert(ctx, result); err != nil {
			t.Fatal(err)
		}
	}
	foreign := shared.CheckResult{ProjectId: projectId, CheckId: 4, RunId: 9, CheckType: "http", RecordedAt: at, ExecutedAt: at, Status: "down"}
	if err := telemetry.CheckResultRepository.Insert(ctx, foreign); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindMonitor, `{"checkIds":[3]}`, 90, 7, 1)

	RunOnce(ctx, now)

	got := reloadSLO(t, entity.Id)
	if got.CurrentSli == nil || *got.CurrentSli != 75 {
		t.Fatalf("3 up of 4 measured probes is 75%%: %v", got.CurrentSli)
	}
	if got.Status != models.SLOStatusBreached {
		t.Fatalf("75%% against 90%% is breached: %q", got.Status)
	}
}

func setSLISince(t *testing.T, id int, since time.Time) {
	t.Helper()
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		_, err := tx.Exec("UPDATE slos SET sli_since = ? WHERE id = ?", since.UTC(), id)
		return struct{}{}, err
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestWorkerDiscardsBucketsOfAnEditDuringTheTick(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	var endpoints []models.Endpoint
	for minute := 1; minute <= 120; minute++ {
		at := now.Add(-time.Duration(minute) * time.Minute)
		bad := endpointAt(projectId, 500, at)
		bad.Endpoint = "GET /old"
		good := endpointAt(projectId, 200, at)
		good.Endpoint = "GET /new"
		endpoints = append(endpoints, bad, good)
	}
	if err := telemetry.EndpointRepository.InsertAsync(ctx, endpoints); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindEndpoint, `{"endpoint":"GET /old","good":"availability"}`, 99, 7, 1)
	loadedByTheTick := reloadSLO(t, entity.Id)

	edited := reloadSLO(t, entity.Id)
	edited.SliConfig = models.JSONText(`{"endpoint":"GET /new","good":"availability"}`)
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		if err := transactional.SLORepository.Update(tx, edited); err != nil {
			return struct{}{}, err
		}
		return struct{}{}, transactional.SLORepository.ResetHistory(tx, edited.Id, now)
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := telemetry.SLOBucketRepository.DeleteBySLO(ctx, projectId, entity.Id); err != nil {
		t.Fatal(err)
	}

	computeAll(ctx, []*models.SLO{loadedByTheTick}, now)
	if got := reloadSLO(t, entity.Id); got.LastBucketAt != nil {
		t.Fatalf("the stale tick must not write its snapshot over the reset: %v", got.LastBucketAt)
	}
	RunOnce(ctx, now.Add(time.Minute))

	got := reloadSLO(t, entity.Id)
	if got.CurrentSli == nil || *got.CurrentSli != 100 {
		t.Fatalf("the new definition only sees 200s: %v", got.CurrentSli)
	}
}

func TestWorkerKeepsBucketsWhenOnlyTheTargetChangedDuringTheTick(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	if err := telemetry.EndpointRepository.InsertAsync(ctx, []models.Endpoint{endpointAt(projectId, 200, now.Add(-2*time.Minute))}); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindEndpoint, `{"endpoint":"","good":"availability"}`, 99, 7, 1)
	loadedByTheTick := reloadSLO(t, entity.Id)
	edited := reloadSLO(t, entity.Id)
	edited.TargetPercent = 95
	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.SLORepository.Update(tx, edited)
	}); err != nil {
		t.Fatal(err)
	}

	computeAll(ctx, []*models.SLO{loadedByTheTick}, now)
	_, total, err := telemetry.SLOBucketRepository.SumRange(ctx, projectId, entity.Id, now.Add(-time.Hour), now)
	if err != nil || total != 1 {
		t.Fatalf("buckets of an unchanged definition stay: %d (%v)", total, err)
	}
}

func TestWorkerFillsTheGapOfAnOutage(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	var endpoints []models.Endpoint
	for hour := 1; hour <= 96; hour++ {
		endpoints = append(endpoints, endpointAt(projectId, 500, now.Add(-time.Duration(hour)*time.Hour)))
	}
	if err := telemetry.EndpointRepository.InsertAsync(ctx, endpoints); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindEndpoint, `{"endpoint":"","good":"availability"}`, 99, 7, 1)
	computeAll(ctx, []*models.SLO{entity}, now.Add(-72*time.Hour))

	RunOnce(ctx, now)

	got := reloadSLO(t, entity.Id)
	if got.GapFrom != nil || got.GapTo != nil {
		t.Fatalf("the gap is filled within one budget: %v %v", got.GapFrom, got.GapTo)
	}
	window, err := WindowSums(ctx, got, 7*24*time.Hour, now)
	if err != nil || window.Total != 96 {
		t.Fatalf("every request of the window counts after an outage: %d (%v)", window.Total, err)
	}
}

func TestWorkerCountsASessionCrashThatArrivesLate(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	start := now.Add(-2 * time.Minute)
	sessions := make([]models.Session, 0, 10)
	for i := 0; i < 10; i++ {
		sessions = append(sessions, models.Session{Id: uuid.New(), ProjectId: projectId, StartedAt: start.Add(time.Duration(i) * time.Second), Attributes: map[string]string{}})
	}
	if err := telemetry.SessionRepository.Upsert(ctx, sessions); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindSession, `{}`, 99, 7, 1)
	for minute := 0; minute < 30; minute++ {
		RunOnce(ctx, now.Add(time.Duration(minute)*time.Minute))
	}
	crash := models.ExceptionStackTrace{Id: uuid.New(), ProjectId: projectId, ExceptionHash: "crash", StackTrace: "boom", RecordedAt: now.Add(30 * time.Minute), SessionId: &sessions[0].Id}
	if err := telemetry.ExceptionStackTraceRepository.InsertAsync(ctx, []models.ExceptionStackTrace{crash}); err != nil {
		t.Fatal(err)
	}
	for minute := 30; minute < 30+int(lateArrivalInterval/time.Minute); minute++ {
		RunOnce(ctx, now.Add(time.Duration(minute)*time.Minute))
	}

	got := reloadSLO(t, entity.Id)
	if got.CurrentSli == nil || *got.CurrentSli != 90 {
		t.Fatalf("a crash 30 minutes into a session must still count: %v", derefSLI(got.CurrentSli))
	}
}

func TestWorkerCountsAMobileCrashUploadedTheNextDay(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(-48 * time.Hour).Add(30 * time.Second)
	start := now.Add(-2 * time.Minute)
	sessions := make([]models.Session, 0, 10)
	for i := 0; i < 10; i++ {
		sessions = append(sessions, models.Session{Id: uuid.New(), ProjectId: projectId, StartedAt: start.Add(time.Duration(i) * time.Second), Attributes: map[string]string{}})
	}
	if err := telemetry.SessionRepository.Upsert(ctx, sessions); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, projectId, models.SLIKindSession, `{}`, 99, 7, 1)
	RunOnce(ctx, now)
	RunOnce(ctx, now.Add(time.Hour))

	crash := models.ExceptionStackTrace{Id: uuid.New(), ProjectId: projectId, ExceptionHash: "crash", StackTrace: "SIGSEGV", RecordedAt: start.Add(40 * time.Second), SessionId: &sessions[0].Id}
	if err := telemetry.ExceptionStackTraceRepository.InsertAsync(ctx, []models.ExceptionStackTrace{crash}); err != nil {
		t.Fatal(err)
	}
	RunOnce(ctx, now.Add(25*time.Hour))

	got := reloadSLO(t, entity.Id)
	if got.CurrentSli == nil || *got.CurrentSli != 90 {
		t.Fatalf("a crash uploaded on the next launch must still count: %v", derefSLI(got.CurrentSli))
	}
}

func TestWorkerWritesEveryBucketOfATickInOneInsert(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	now := time.Now().UTC().Truncate(time.Minute).Add(30 * time.Second)
	if err := telemetry.EndpointRepository.InsertAsync(ctx, []models.Endpoint{endpointAt(projectId, 200, now.Add(-2*time.Minute)), endpointAt(projectId, 500, now.Add(-2*time.Minute))}); err != nil {
		t.Fatal(err)
	}
	first := createTestSLO(t, projectId, models.SLIKindEndpoint, `{"endpoint":"","good":"availability"}`, 99, 7, 1)
	second := createTestSLO(t, projectId, models.SLIKindEndpoint, `{"endpoint":"GET /users","good":"availability"}`, 40, 7, 1)
	results := []*tickResult{
		computeBuckets(ctx, first, now, time.Now().Add(backfillBudget), lateDataWindow),
		computeBuckets(ctx, second, now, time.Now().Add(backfillBudget), lateDataWindow),
	}
	if err := storeBuckets(ctx, results); err != nil {
		t.Fatal(err)
	}
	for _, entity := range []*models.SLO{first, second} {
		good, total, err := telemetry.SLOBucketRepository.SumRange(ctx, projectId, entity.Id, now.Add(-time.Hour), now)
		if err != nil || good != 1 || total != 2 {
			t.Fatalf("SLO %d: %d/%d (%v), want 1/2", entity.Id, good, total, err)
		}
	}
}

func derefSLI(sli *float64) any {
	if sli == nil {
		return nil
	}
	return *sli
}

func TestDistributionSLIThresholdEquality(t *testing.T) {
	projectId := setupSLODB(t)
	ctx := context.Background()
	at := time.Now().UTC().Truncate(time.Minute).Add(-time.Minute)
	h := shared.NewHistogram()
	h.Observe(2500, 10)
	if err := telemetry.MetricHistogramRepository.InsertCells(ctx, []shared.MetricHistogramCell{{ProjectId: projectId, Name: "browser.web_vital.lcp", RecordedAt: at, Dims: map[string]string{}, Hist: h}}); err != nil {
		t.Fatal(err)
	}
	for operator, want := range map[string]int64{"lt": 0, "lte": 10, "gt": 0, "gte": 10} {
		points, err := distributionBuckets(ctx, &models.SLO{ProjectId: projectId, BucketMinutes: 1}, &models.MetricSLIConfig{MetricName: "browser.web_vital.lcp", Operator: operator, Threshold: 2500}, at, at.Add(time.Minute), 1)
		if err != nil {
			t.Fatal(err)
		}
		if len(points) != 1 || points[0].Good != want || points[0].Total != 10 {
			t.Errorf("%s: %+v, want %d/10", operator, points, want)
		}
	}
}

func TestQuerySLISlicesAndWorker(t *testing.T) {
	project := setupSLODB(t)
	ctx := context.Background()
	end := time.Now().UTC().Truncate(5 * time.Minute)
	start := end.Add(-15 * time.Minute)
	var logs []models.LogRecord
	var spans []models.OtelSpan
	var points []models.MetricPoint
	for _, minute := range []int{1, 5, 12} {
		at := start.Add(time.Duration(minute) * time.Minute)
		logs = append(logs, models.LogRecord{ProjectId: project, Id: uuid.New(), Timestamp: at, ServiceName: "api", Body: "failed"})
		spans = append(spans, models.OtelSpan{Span: models.Span{ProjectId: project, Name: "test", TraceId: fmt.Sprintf("%032x", minute), SpanId: fmt.Sprintf("%016x", minute), StartTime: at, RecordedAt: at, Duration: time.Second}})
		points = append(points, models.MetricPoint{ProjectId: project, Name: "queue.depth", Value: 1, RecordedAt: at, Tags: map[string]string{"node": "a"}})
	}
	logs = append(logs, models.LogRecord{ProjectId: uuid.New(), Id: uuid.New(), Timestamp: end, ServiceName: "api", Body: "failed"})
	if err := telemetry.LogRecordRepository.InsertAsync(ctx, logs); err != nil {
		t.Fatal(err)
	}
	if err := telemetry.MetricPointRepository.InsertAsync(ctx, points); err != nil {
		t.Fatal(err)
	}
	if _, err := telemetry.OtelSpanRepository.InsertAsync(ctx, spans); err != nil {
		t.Fatal(err)
	}
	for _, config := range []string{
		`{"type":"traceql","query":"{} | count_over_time()","operator":"lt","threshold":2,"missingIsBad":true}`,
		`{"type":"logql","query":"sum(count_over_time({service_name=\"api\"} |= \"failed\" [$__auto]))","operator":"lt","threshold":2,"missingIsBad":true}`,
		`{"type":"promql","query":"sum(sum_over_time(queue_depth[$__range]))","operator":"lt","threshold":2,"missingIsBad":true}`,
	} {
		entity := createTestSLO(t, project, "metric", config, 99, 7, 5)
		entity.SliSince = &start
		got, err := ComputeBuckets(ctx, entity, start, end)
		if err != nil || len(got) != 3 || got[0].Good != 0 || got[0].Total != 1 || got[1].Total != 1 || got[1].Good != 0 || got[2].Good != 1 || !got[2].Bucket.Equal(end.Add(-5*time.Minute)) {
			t.Fatalf("%s: %+v %v", config, got, err)
		}
		RunOnce(ctx, end.Add(time.Second))
		saved := reloadSLO(t, entity.Id)
		if saved.CurrentSli == nil || *saved.CurrentSli != 50 || saved.Status != models.SLOStatusBreached {
			t.Fatalf("%s: %+v", config, saved)
		}
	}
}

func TestQuerySLIRejectsMultipleValues(t *testing.T) {
	project := setupSLODB(t)
	end := time.Now().UTC().Truncate(time.Minute)
	entity := createTestSLO(t, project, "metric", `{"type":"promql","query":"vector(1) or label_replace(vector(2), \"job\", \"b\", \"job\", \".*\")","operator":"gt","threshold":0}`, 99, 7, 1)
	if _, err := ComputeBuckets(context.Background(), entity, end.Add(-time.Minute), end); err == nil {
		t.Fatal("silently selected one series")
	} else if _, ok := err.(*QueryProblem); !ok {
		t.Fatal(err)
	}
}

func TestQuerySLIStorageKind(t *testing.T) {
	project := setupSLODB(t)
	const query = `{"type":"promql","query":"vector(1)","operator":"gt","threshold":0}`
	entity := createTestSLO(t, project, "metric", query, 99, 7, 5)
	check := func(want string) {
		t.Helper()
		var kind string
		if err := db.DB.QueryRow("SELECT sli_kind FROM slos WHERE id = ?", entity.Id).Scan(&kind); err != nil || kind != want {
			t.Fatalf("stored kind %q, want %q: %v", kind, want, err)
		}
		if got := reloadSLO(t, entity.Id); got.SliKind != "metric" || string(got.SliConfig) != string(entity.SliConfig) {
			t.Fatalf("round trip: %+v", got)
		}
		if kind != "metric" {
			if _, err := models.ParseSLIConfig(kind, entity.SliConfig); err == nil {
				t.Fatal("unmapped query kind must stop workers that do not recognize it")
			}
		}
	}
	check("metric_query")
	update := func(config string) {
		entity.SliConfig = models.JSONText(config)
		if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) { return struct{}{}, transactional.SLORepository.Update(tx, entity) }); err != nil {
			t.Fatal(err)
		}
	}
	update(`{"metricName":"queue","aggregation":"avg","operator":"gt","threshold":0}`)
	check("metric")
	update(query)
	check("metric_query")
}

func TestQuerySLICounterResetAcrossReads(t *testing.T) {
	project := setupSLODB(t)
	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.MetricRegistryRepository.EnsureRegisteredWithUnits(tx, project, []transactional.MetricRegistrationEntry{{Name: "requests", MetricType: models.MetricTypeCounter}})
	}); err != nil {
		t.Fatal(err)
	}
	end := time.Now().UTC().Truncate(time.Minute)
	var points []models.MetricPoint
	for _, sample := range []struct {
		minutes int
		value   float64
	}{{40, 100}, {30, 150}, {20, 10}, {1, 30}} {
		points = append(points, models.MetricPoint{ProjectId: project, Name: "requests", Tags: map[string]string{}, Value: sample.value, RecordedAt: end.Add(-time.Duration(sample.minutes) * time.Minute)})
	}
	if err := telemetry.MetricPointRepository.InsertAsync(t.Context(), points); err != nil {
		t.Fatal(err)
	}
	entity := createTestSLO(t, project, "metric", `{"type":"promql","query":"requests","operator":"lt","threshold":100}`, 99, 7, 1)
	for _, window := range []time.Duration{time.Hour, time.Minute} {
		got, err := ComputeBuckets(t.Context(), entity, end.Add(-window), end)
		if err != nil || len(got) == 0 || got[len(got)-1].Good != 1 {
			t.Fatalf("reset for window %s: %v %v", window, got, err)
		}
	}
	// Prometheus drops empty labels, so these two stored counters would
	// otherwise be merged into a total relative to the start of the read.
	duplicate := points[len(points)-1]
	duplicate.Tags = map[string]string{"node": ""}
	if err := telemetry.MetricPointRepository.InsertAsync(t.Context(), []models.MetricPoint{duplicate}); err != nil {
		t.Fatal(err)
	}
	for _, window := range []time.Duration{time.Hour, time.Minute} {
		_, err := ComputeBuckets(t.Context(), entity, end.Add(-window), end)
		if _, ok := err.(*QueryProblem); !ok {
			t.Fatalf("ambiguous counter for window %s: %v", window, err)
		}
	}
}
