package telemetry

import (
	"context"
	"errors"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// The LogQL reads must agree on every backend: logquery checks each line again,
// but a filter that drops a line the query wants loses it for good, and a count
// is taken as it comes.
func TestLogRecordRepository_LogQL(t *testing.T) {
	setupTestDB(t)
	testLogQLReads(t)
}

func testLogQLReads(t *testing.T) {
	ctx := context.Background()
	projectId := uuid.New()
	// Recent, or ClickHouse's TTL drops the rows.
	base := time.Now().UTC().Truncate(time.Minute).Add(-time.Hour)
	record := func(offset time.Duration, service, severity, body string, resource, attrs map[string]string) models.LogRecord {
		return models.LogRecord{Id: uuid.New(), ProjectId: projectId, Timestamp: base.Add(offset), ServiceName: service,
			SeverityText: severity, Body: body, ResourceAttributes: resource, LogAttributes: attrs}
	}
	records := []models.LogRecord{
		record(0, "api", "INFO", "GET /a ok", map[string]string{"region": "eu"}, nil),
		record(1500*time.Millisecond, "api", "ERROR", "GET /b failed", map[string]string{"region": "eu"}, map[string]string{"region": "ignored"}),
		record(2*time.Second, "web", "WARN", "slow", nil, map[string]string{"region": "us"}),
		record(2*time.Second+time.Microsecond, "", "", "no service", map[string]string{"region": ""}, map[string]string{"region": "ap"}),
		record(3*time.Second, "web", "DEBUG", "über ok", nil, nil),
	}
	other := record(time.Second, "api", "INFO", "other project", nil, nil)
	other.ProjectId = uuid.New()
	if err := LogRecordRepository.InsertAsync(ctx, append(records, other)); err != nil {
		t.Fatal(err)
	}

	filter := func(conditions ...shared.LogQLCondition) shared.LogQLFilter {
		return shared.LogQLFilter{ProjectId: projectId, After: base.Add(-time.Second), Until: base.Add(time.Minute), Conditions: conditions}
	}
	bodies := func(sel shared.LogQLSelect) string {
		t.Helper()
		var out []string
		if err := LogRecordRepository.StreamLogQL(ctx, sel, func(r *models.LogRecord) error {
			out = append(out, r.Body)
			return nil
		}); err != nil {
			t.Fatal(err)
		}
		if sel.Order == shared.LogQLUnordered {
			sort.Strings(out)
		}
		return strings.Join(out, "|")
	}
	service := shared.LogQLField{Kind: shared.LogQLService}
	level := shared.LogQLField{Kind: shared.LogQLLevel}
	region := shared.LogQLField{Kind: shared.LogQLAttribute, Key: "region"}

	for _, tc := range []struct {
		name string
		sel  shared.LogQLSelect
		want string
	}{
		{"newest first", shared.LogQLSelect{LogQLFilter: filter(), Order: shared.LogQLDescending, Limit: 2}, "über ok|no service"},
		{"oldest first", shared.LogQLSelect{LogQLFilter: filter(), Order: shared.LogQLAscending}, "GET /a ok|GET /b failed|slow|no service|über ok"},
		{"subsecond bounds", shared.LogQLSelect{LogQLFilter: shared.LogQLFilter{ProjectId: projectId, After: base.Add(1500*time.Millisecond - time.Nanosecond), Until: base.Add(2*time.Second - time.Nanosecond)}}, "GET /b failed"},
		{"after is open", shared.LogQLSelect{LogQLFilter: shared.LogQLFilter{ProjectId: projectId, After: base, Until: base.Add(2 * time.Second)}, Order: shared.LogQLAscending}, "GET /b failed|slow"},
		{"service", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: service, Values: []string{"web"}})}, "slow|über ok"},
		{"unknown service", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: service, Values: []string{"unknown_service"}})}, "no service"},
		{"no empty service label", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: service, Values: []string{""}})}, ""},
		{"not services", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: service, Values: []string{"api", "unknown_service"}, Negate: true})}, "slow|über ok"},
		{"levels", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: level, Values: []string{"error", "warn"}})}, "GET /b failed|slow"},
		{"unknown level", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: level, Values: []string{"unknown"}})}, "no service"},
		{"no level", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: level})}, ""},
		{"resource attribute first", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: region, Values: []string{"eu"}})}, "GET /a ok|GET /b failed"},
		{"empty resource attribute falls through", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: region, Values: []string{"ap", "us"}})}, "no service|slow"},
		{"missing attribute is empty", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: region, Values: []string{""}})}, "über ok"},
		{"not attribute", shared.LogQLSelect{LogQLFilter: filter(shared.LogQLCondition{Field: region, Values: []string{"eu"}, Negate: true})}, "no service|slow|über ok"},
		{"line filters are case-sensitive", shared.LogQLSelect{LogQLFilter: shared.LogQLFilter{ProjectId: projectId, After: base.Add(-time.Second), Until: base.Add(time.Minute), LineContains: []string{"ok"}, LineExcludes: []string{"GET", "OK"}}}, "über ok"},
	} {
		if got := bodies(tc.sel); got != tc.want {
			t.Errorf("%s: got %q, want %q", tc.name, got, tc.want)
		}
	}

	count := shared.LogQLCount{
		LogQLFilter: filter(), Origin: base.Add(-time.Second), BucketNs: int64(time.Minute),
		InputLimit: 3,
	}
	rows, err := LogRecordRepository.CountLogQL(ctx, count)
	if err != nil || len(rows) != 1 || rows[0].Count != 3 {
		t.Fatalf("limit must apply before grouping: %+v, %v", rows, err)
	}

	// One-second buckets after base - 1s: the line at 1.5s is in bucket 3 and the
	// one two seconds after base, on a bucket edge, in bucket 3 too.
	rows, err = LogRecordRepository.CountLogQL(ctx, shared.LogQLCount{
		LogQLFilter: filter(), Origin: base.Add(-time.Second), BucketNs: int64(time.Second),
		GroupBy: []shared.LogQLField{service, level, region},
	})
	if err != nil {
		t.Fatal(err)
	}
	var got []string
	for _, r := range rows {
		got = append(got, strings.Join([]string{itoa(r.Bucket), strings.Join(r.Values, ","), itoa(r.Count), itoa(r.Bytes)}, " "))
	}
	sort.Strings(got)
	want := []string{
		"1 api,3,eu 1 9",
		"3 api,5,eu 1 13",
		"3 web,4,us 1 4",
		"4 ,0,ap 1 10",
		"4 web,2, 1 8",
	}
	if strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatalf("counted\n%s\nwant\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
	wide := record(4*time.Second, strings.Repeat("x", 1024), "INFO", "large service", nil, nil)
	if err := LogRecordRepository.InsertAsync(ctx, []models.LogRecord{wide}); err != nil {
		t.Fatal(err)
	}
	count.InputLimit = 10
	count.GroupBy = []shared.LogQLField{service}
	count.MaxGroupBytes = 1 << 20
	if _, err := LogRecordRepository.CountLogQL(ctx, count); !errors.Is(err, shared.ErrLogQLGroupBytes) {
		t.Fatalf("expected fallback for wide SQL key, got %v", err)
	}

}

func itoa(n int64) string { return strconv.FormatInt(n, 10) }
