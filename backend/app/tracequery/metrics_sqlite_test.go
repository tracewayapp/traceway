//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package tracequery

import (
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

func TestMetricsRetryWindow(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	for i, offset := range []time.Duration{-time.Minute, time.Minute} {
		storeTrace(t, p, i, t0, []testSpan{{name: "old", parent: -1, durMs: 1}})
		storeTrace(t, p, i, t0.Add(offset), []testSpan{{name: "new", parent: -1, durMs: 2}})
	}
	for _, query := range []string{
		`{name="old"} | count_over_time()`,
		`{} | {name="old"} | count_over_time()`,
	} {
		if got := metrics(t, p, query, t0.Add(-time.Second), t0.Add(time.Second), 0); got != "" {
			t.Errorf("%s counted a losing retry: %s", query, got)
		}
	}
}

func TestMetricsDuplicateSpanAttribute(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	storeTrace(t, p, 1, t0, []testSpan{{parent: -1, attrs: []*commonpb.KeyValue{str("key", "one"), str("key", "two")}}})
	for query, want := range map[string]string{
		`{span.key="one"} | count_over_time()`:      "",
		`{} | {span.key="one"} | count_over_time()`: "",
		`{span.key="two"} | count_over_time()`:      `{__name__="count_over_time"} 1s=1`,
		`{} | {span.key="two"} | count_over_time()`: `{__name__="count_over_time"} 1s=1`,
	} {
		if got := metrics(t, p, query, t0.Add(-time.Second), t0.Add(time.Second), 0); got != want {
			t.Errorf("%s got %q, want %q", query, got, want)
		}
	}
}

func TestMetricsLargeFiniteAverage(t *testing.T) {
	dbtest.SetupSQLite(t)
	p := uuid.New()
	for i, v := range []float64{1e308, 1e308, -1e308} {
		attribute := &commonpb.KeyValue{Key: "v", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_DoubleValue{DoubleValue: v}}}
		storeTrace(t, p, i, t0.Add(time.Duration(i)*time.Second), []testSpan{{parent: -1, attrs: []*commonpb.KeyValue{attribute}}})
	}
	for _, test := range []struct {
		fn    string
		start time.Duration
		want  string
	}{
		{"avg_over_time", -time.Second, `{__name__="avg_over_time"} 1s=1e+308`},
		{"avg_over_time", 0, `{__name__="avg_over_time"} 2s=0`},
		{"sum_over_time", -time.Second, ""},
	} {
		query := "{} | " + test.fn + "(span.v)"
		start := t0.Add(test.start)
		if got := metrics(t, p, query, start, start.Add(2*time.Second), 0); got != test.want {
			t.Errorf("%s got %q, want %q", query, got, test.want)
		}
	}
}
