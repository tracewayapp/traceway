// Suggestions must respect project boundaries and the filters applied to the table.
package telemetry

import (
	"context"
	"slices"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func TestFilterSuggestions(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	project := uuid.New()
	now := time.Now().UTC().Truncate(time.Second)
	from, to := now.Add(-time.Hour), now.Add(time.Hour)
	expect := func(want ...string) func([]string, error) {
		return func(got []string, err error) {
			t.Helper()
			if err != nil || !slices.Equal(got, want) {
				t.Fatalf("suggestions: got %q want %q err %v", got, want, err)
			}
		}
	}
	var logs []models.LogRecord
	for i, val := range []string{"Berlin", "Bern", "Berlin", "Beijing", "Beirut", "Boston"} {
		l := makeLogRecord(project, 17, "checkout", now)
		l.ResourceAttributes = map[string]string{"env": "test"}
		l.LogAttributes = map[string]string{"city.id": val}
		if i == 1 {
			l.SeverityNumber = 9
		}
		if i == 3 {
			l.ProjectId = uuid.New()
		}
		if i == 4 {
			l.Timestamp = now.Add(-3 * time.Hour)
		}
		logs = append(logs, l)
	}
	if err := LogRecordRepository.InsertAsync(ctx, logs); err != nil {
		t.Fatal(err)
	}
	p := shared.LogSearchParams{ProjectId: project, FromDate: from, ToDate: to, MinSeverity: 17, PageSize: 1}
	expect("log.city.id", "resource.env")(LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{}))
	expect("Berlin", "Boston")(LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Key: "log.city.id"}))
	expect("Berlin")(LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Key: "log.city.id", Search: "BE"}))
	expect("svc")(LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Field: "serviceName"}))
	if _, err := LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Field: "body"}); err == nil {
		t.Fatal("unexpected field")
	}
	span := canonicalSpan(project, uuid.New(), uuid.New(), nil)
	span.StartTime, span.RecordedAt = now, now
	span.Attributes = map[string]string{"db.name": "shop"}
	if _, err := OtelSpanRepository.InsertAsync(ctx, []models.OtelSpan{span}); err != nil {
		t.Fatal(err)
	}
	sp := shared.OtelSpanSearch{ProjectId: project, From: from, To: to}
	expect("shop")(OtelSpanRepository.Suggest(ctx, sp, shared.FilterSuggestion{Key: "db.name"}))
	sp.Name = "no such operation"
	expect()(OtelSpanRepository.Suggest(ctx, sp, shared.FilterSuggestion{}))
	key := `odd."key`
	attrs := map[string]string{key: "literal%_value", "user.id": "u1"}
	ss := models.Session{Id: uuid.New(), ProjectId: project, StartedAt: now, Attributes: attrs}
	if err := SessionRepository.Upsert(ctx, []models.Session{ss}); err != nil {
		t.Fatal(err)
	}
	f := []shared.SessionAttributeFilter{{Key: "user.id", Value: "u1"}}
	target := shared.FilterSuggestion{Key: key, Search: "%_"}
	expect("literal%_value")(SessionRepository.Suggest(ctx, project, from, to, "", f, target))
	ep := makeEndpoint(project, "GET /shop", time.Second, 200, now)
	ep.Attributes = attrs
	if err := EndpointRepository.InsertAsync(ctx, []models.Endpoint{ep}); err != nil {
		t.Fatal(err)
	}
	expect("literal%_value")(EndpointRepository.Suggest(ctx, project, ep.Endpoint, from, to, "", f, target))
	expect()(EndpointRepository.Suggest(ctx, project, "other", from, to, "", f, target))
	f[0].Value = "u2"
	expect()(SessionRepository.Suggest(ctx, project, from, to, "", f, target))
}

func TestLogFieldOperators(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	project := uuid.New()
	now := time.Now().UTC().Truncate(time.Second)
	var logs []models.LogRecord
	for _, name := range []string{"worker", "payments", "payments-api", "api"} {
		l := makeLogRecord(project, 17, name, now)
		l.ServiceName = name
		l.ScopeName, l.SpanId, l.TraceId = name, name, name
		logs = append(logs, l)
	}
	if err := LogRecordRepository.InsertAsync(ctx, logs); err != nil {
		t.Fatal(err)
	}
	for _, tt := range []struct {
		op    shared.FieldOperator
		value string
		want  []string
	}{
		{"", "payments", []string{"payments"}},
		{"=", "payments", []string{"payments"}},
		{"!=", "payments", []string{"api", "payments-api", "worker"}},
		{"~=", "PAY", []string{"payments", "payments-api"}},
		{"!~=", "PAY", []string{"api", "worker"}},
		{"!~=", "%_", []string{"api", "payments", "payments-api", "worker"}},
	} {
		p := shared.LogSearchParams{ProjectId: project, FromDate: now.Add(-time.Hour), ToDate: now.Add(time.Hour), ServiceName: tt.value, ServiceOp: tt.op, Page: 1, PageSize: 1}
		_, total, err := LogRecordRepository.Search(ctx, p)
		if err != nil || int(total) != len(tt.want) {
			t.Fatalf("%q total %d: %v", tt.op, total, err)
		}
		buckets, err := LogRecordRepository.Histogram(ctx, p, 60)
		if err != nil || len(buckets) != 1 || buckets[0].Count != total {
			t.Fatalf("%q histogram %v: %v", tt.op, buckets, err)
		}
		got, err := LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Field: "scopeName"})
		if err != nil || !slices.Equal(got, tt.want) {
			t.Fatalf("%q got %v want %v: %v", tt.op, got, tt.want, err)
		}
	}
	p := shared.LogSearchParams{ProjectId: project, FromDate: now.Add(-time.Hour), ToDate: now.Add(time.Hour), Page: 1, PageSize: 5,
		ScopeName: "pay", ScopeOp: "!~=", SpanId: "payments-api", SpanIdOp: "!=", Body: "api", BodyOp: "!=", TraceId: "payments", TraceIdOp: "!="}
	rows, total, err := LogRecordRepository.Search(ctx, p)
	if err != nil || total != 1 || rows[0].ServiceName != "worker" {
		t.Fatalf("combined operators: %v %v", rows, err)
	}
	p = shared.LogSearchParams{ProjectId: project, FromDate: now.Add(-time.Hour), ToDate: now.Add(time.Hour), Page: 1, PageSize: 5}
	for _, tt := range []struct {
		filters []shared.FieldFilter
		want    []string
	}{
		{[]shared.FieldFilter{{Field: "serviceName", Op: "!=", Value: "worker"}, {Field: "serviceName", Op: "!=", Value: "api"}}, []string{"payments", "payments-api"}},
		{[]shared.FieldFilter{{Field: "serviceName", Op: "~=", Value: "PAY"}, {Field: "serviceName", Op: "!~=", Value: "api"}}, []string{"payments"}},
		{[]shared.FieldFilter{{Field: "serviceName", Value: "api"}, {Field: "serviceName", Op: "=", Value: "worker"}}, []string{}},
		{[]shared.FieldFilter{{Field: "scopeName", Op: "!=", Value: "api"}, {Field: "traceId", Op: "!=", Value: "worker"}, {Field: "spanId", Op: "!=", Value: "payments"}, {Field: "body", Op: "!=", Value: "none"}}, []string{"payments-api"}},
	} {
		p.FieldFilters = tt.filters
		_, total, err := LogRecordRepository.Search(ctx, p)
		if err != nil || int(total) != len(tt.want) {
			t.Fatalf("%v total %d: %v", tt.filters, total, err)
		}
		got, err := LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Field: "serviceName"})
		if err != nil || !slices.Equal(got, tt.want) {
			t.Fatalf("%v got %v want %v: %v", tt.filters, got, tt.want, err)
		}
	}
	p.FieldFilters = nil
	got, err := LogRecordRepository.Suggest(ctx, p, shared.FilterSuggestion{Field: "serviceName", Search: "api"})
	if err != nil || !slices.Equal(got, []string{"api", "payments-api"}) {
		t.Fatalf("shortest match first: %v %v", got, err)
	}
}
