//go:build telemetry_ch

package clickhouse

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func TestSearchFoldsNonASCIICase(t *testing.T) {
	ctx, conn := scratchDatabase(t)
	previous := chdb.Conn
	chdb.Conn = conn
	t.Cleanup(func() { chdb.Conn = previous })

	migrations, err := filepath.Glob("../../../migrations/ch/*.up.sql")
	if err != nil || len(migrations) == 0 {
		t.Fatalf("no migrations found: %v", err)
	}
	for _, migration := range migrations {
		schema, err := os.ReadFile(migration)
		if err != nil {
			t.Fatal(err)
		}
		if err := conn.Exec(ctx, string(schema)); err != nil {
			t.Fatalf("%s: %v", filepath.Base(migration), err)
		}
	}

	const stored, other = "Ошибка Über Checkout", "unrelated"
	project := uuid.New()
	now := time.Now().UTC().Truncate(time.Microsecond)
	from, to := now.Add(-time.Hour), now.Add(time.Hour)

	var endpoints []models.Endpoint
	var tasks []models.Task
	var exceptions []models.ExceptionStackTrace
	var profiles []models.Profile
	var aiTraces []models.AiTrace
	var logs []models.LogRecord
	var spans []models.OtelSpan
	for _, text := range []string{stored, other} {
		attributes := map[string]string{"label": text}
		endpoints = append(endpoints, models.Endpoint{Id: uuid.New(), ProjectId: project, Endpoint: text, RecordedAt: now, StatusCode: 200, IsRoot: true})
		tasks = append(tasks, models.Task{Id: uuid.New(), ProjectId: project, TaskName: text, RecordedAt: now, IsRoot: true})
		exceptions = append(exceptions, models.ExceptionStackTrace{Id: uuid.New(), ProjectId: project, ExceptionHash: text, StackTrace: text, RecordedAt: now})
		profiles = append(profiles, models.Profile{Id: uuid.New(), ProjectId: project, RecordedAt: now, ServiceName: text, ProfileType: "cpu", Unit: "nanoseconds"})
		aiTraces = append(aiTraces, models.AiTrace{Id: uuid.New(), ProjectId: project, RecordedAt: now, TraceName: text, UserId: text, ConversationId: text, Model: "m", IsRoot: true})
		logs = append(logs, models.LogRecord{Id: uuid.New(), ProjectId: project, Timestamp: now, ServiceName: text, ScopeName: text, Body: "b", LogAttributes: attributes})
		traceId := strings.ReplaceAll(uuid.NewString(), "-", "")
		spans = append(spans, models.OtelSpan{Span: models.Span{
			ProjectId: project, TraceId: traceId, SpanId: traceId[:16], Name: text, ServiceName: text,
			StartTime: now, RecordedAt: now, Duration: time.Millisecond, Attributes: attributes,
		}})
	}
	for name, insert := range map[string]func() error{
		"endpoints":  func() error { return EndpointRepository.InsertAsync(ctx, endpoints) },
		"tasks":      func() error { return TaskRepository.InsertAsync(ctx, tasks) },
		"exceptions": func() error { return ExceptionStackTraceRepository.InsertAsync(ctx, exceptions) },
		"profiles":   func() error { return ProfileRepository.InsertProfilesAsync(ctx, profiles) },
		"ai traces":  func() error { return AiTraceRepository.InsertAsync(ctx, aiTraces) },
		"logs":       func() error { return LogRecordRepository.InsertAsync(ctx, logs) },
		"spans":      func() error { _, err := OtelSpanRepository.InsertAsync(ctx, spans); return err },
	} {
		if err := insert(); err != nil {
			t.Fatalf("insert %s: %v", name, err)
		}
	}

	searchLogs := func(change func(*shared.LogSearchParams)) (int64, error) {
		params := shared.LogSearchParams{ProjectId: project, FromDate: from, ToDate: to, Page: 1, PageSize: 10}
		change(&params)
		_, total, err := LogRecordRepository.Search(ctx, params)
		return total, err
	}
	searchSpans := func(change func(*shared.OtelSpanSearch)) (int64, error) {
		search := shared.OtelSpanSearch{ProjectId: project, From: from, To: to, Page: 1, PageSize: 10}
		change(&search)
		_, total, err := OtelSpanRepository.Search(ctx, search)
		return int64(total), err
	}
	for _, path := range []struct {
		name  string
		count func(text string) (int64, error)
	}{
		{"endpoints", func(text string) (int64, error) {
			_, total, err := EndpointRepository.FindGroupedByEndpoint(ctx, project, from, to, 1, 10, "count", "desc", text, "", "")
			return total, err
		}},
		{"tasks", func(text string) (int64, error) {
			_, total, err := TaskRepository.FindGroupedByTaskName(ctx, project, from, to, 1, 10, "count", "desc", text, "")
			return total, err
		}},
		{"issues", func(text string) (int64, error) {
			_, total, err := ExceptionStackTraceRepository.FindGrouped(ctx, project, from, to, 1, 10, "count", text, "", false)
			return total, err
		}},
		{"profiles", func(text string) (int64, error) {
			_, total, err := ProfileRepository.FindGroupedByService(ctx, project, from, to, 1, 10, "count", "desc", text)
			return total, err
		}},
		{"AI trace names", func(text string) (int64, error) {
			_, total, err := AiTraceRepository.FindGroupedByTraceName(ctx, project, from, to, 1, 10, "count", "desc", text, "")
			return total, err
		}},
		{"AI conversations", func(text string) (int64, error) {
			_, total, _, err := AiTraceRepository.FindConversations(ctx, project, from, to, 1, 10, "last_seen", "desc", text, "", "", "", false)
			return total, err
		}},
		{"AI users", func(text string) (int64, error) {
			_, total, err := AiTraceRepository.FindUserStats(ctx, project, from, to, 1, 10, "last_seen", "desc", text)
			return total, err
		}},
		{"log service", func(text string) (int64, error) {
			return searchLogs(func(p *shared.LogSearchParams) { p.ServiceName, p.ServiceOp = text, "~=" })
		}},
		{"log attribute", func(text string) (int64, error) {
			return searchLogs(func(p *shared.LogSearchParams) {
				p.AttributeFilters = []shared.LogAttributeFilter{{Scope: "log", Key: "label", Value: text, Contains: true}}
			})
		}},
		{"log attribute, excluded", func(text string) (int64, error) {
			return searchLogs(func(p *shared.LogSearchParams) {
				p.AttributeFilters = []shared.LogAttributeFilter{{Scope: "log", Key: "label", Value: text, Contains: true, Exclude: true}}
			})
		}},
		{"span name", func(text string) (int64, error) {
			return searchSpans(func(s *shared.OtelSpanSearch) { s.Name = text })
		}},
		{"span attribute", func(text string) (int64, error) {
			return searchSpans(func(s *shared.OtelSpanSearch) {
				s.Attributes = []shared.OtelAttributeFilter{{Key: "label", Value: text, Contains: true}}
			})
		}},
	} {
		t.Run(path.name, func(t *testing.T) {
			for _, text := range []string{"ошибка", "über", "checkout"} {
				if total, err := path.count(text); err != nil || total != 1 {
					t.Errorf("search %q = %d rows, %v; want 1", text, total, err)
				}
			}
		})
	}
}
