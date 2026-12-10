package promquery

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/prometheus/common/model"

	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
)

// oldestStore records the oldest time the plan asks a resolution for.
type oldestStore struct {
	memStore
	oldest []time.Time
}

func (s *oldestStore) SeriesResolution(oldest time.Time, want int) int {
	s.oldest = append(s.oldest, oldest)
	return s.memStore.SeriesResolution(oldest, want)
}

func TestAnInstantQueryWithoutAStartPlansFromItsTime(t *testing.T) {
	store := &oldestStore{memStore: memStore{points: []memSeries{counter("x", nil, 1)}}}
	err := Run(context.Background(), Request{Query: `rate(x[5m])`, End: t0.Add(30 * time.Minute), Store: store}, func(res Result) error {
		if v := res.Value.(promql.Vector); len(v) != 1 {
			return fmt.Errorf("got %v", v)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(store.oldest) != 1 || store.oldest[0].Before(t0) {
		t.Fatalf("the plan reads from %v", store.oldest)
	}
}

func TestTheLookbackDeltaReachesTheReadPlan(t *testing.T) {
	store := &oldestStore{}
	at := t0.Add(100 * time.Hour)
	err := Run(context.Background(), Request{Query: `x`, Start: at, End: at, LookbackDelta: 72 * time.Hour, Store: store}, func(Result) error { return nil })
	if err != nil {
		t.Fatal(err)
	}
	if len(store.oldest) != 1 || store.oldest[0].After(at.Add(-72*time.Hour+time.Millisecond)) {
		t.Fatalf("the plan reads from %v, the query from %v", store.oldest, at.Add(-72*time.Hour))
	}
}

func TestTheMetadataCapHoldsAcrossSelectors(t *testing.T) {
	defer func(limit int) { maxMetadataSeries = limit }(maxMetadataSeries)
	maxMetadataSeries = 2
	store := &memStore{points: []memSeries{
		gauge("a", map[string]string{"s": "1"}, 1),
		gauge("a", map[string]string{"s": "2"}, 1),
		gauge("b", map[string]string{"s": "1"}, 1),
		gauge("b", map[string]string{"s": "2"}, 1),
	}}
	a, _ := ParseMatchers(`a`)
	b, _ := ParseMatchers(`b`)
	series, warnings, err := Series(context.Background(), SeriesRequest{Store: store, Start: t0, End: t0.Add(time.Hour), Matchers: [][]*labels.Matcher{a, b, a}})
	if err != nil {
		t.Fatal(err)
	}
	if len(series) != 2 || series[0].Get(model.MetricNameLabel) != "a" || series[1].Get(model.MetricNameLabel) != "a" || len(warnings) != 1 {
		t.Fatalf("series %v, warnings %v", series, warnings)
	}

	series, warnings, err = Series(context.Background(), SeriesRequest{Store: store, Start: t0, End: t0.Add(time.Hour), Matchers: [][]*labels.Matcher{a, a}})
	if err != nil || len(series) != 2 || len(warnings) != 0 {
		t.Fatalf("a repeated selector takes no more room: %v %v %v", series, warnings, err)
	}

	many := make([][]*labels.Matcher, MaxMatchSelectors+1)
	for i := range many {
		many[i] = a
	}
	var perr *Error
	if _, _, err := Series(context.Background(), SeriesRequest{Store: store, Matchers: many}); !errors.As(err, &perr) || perr.Type != ErrorBadData {
		t.Fatalf("got %v", err)
	}
}

func TestLabelReplaceTextIsNotALabelName(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("m", map[string]string{"host.name": "h"}, 1)}}
	v := instant(t, store, `label_replace(m, "dst", "host_name", "src", "")`, t0.Add(time.Minute), nil)
	if len(v) != 1 || v[0].Metric.Get("host.name") != "h" || v[0].Metric.Get("dst") != "host_name" {
		t.Fatalf("got %v", v)
	}
	v = instant(t, store, `label_replace(m, "dst", "$1", "host_name", "(.*)")`, t0.Add(time.Minute), nil)
	if len(v) != 1 || v[0].Metric.Get("host_name") != "h" || v[0].Metric.Get("dst") != "h" {
		t.Fatalf("the source label is a label name: %v", v)
	}
}

func TestAMetricNameTagFilterIsRefused(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("a", map[string]string{"s": "1"}, 1), gauge("b", map[string]string{"s": "1"}, 1)}}
	err := Run(context.Background(), Request{Query: `{s="1"}`, End: t0.Add(time.Minute), TagFilters: map[string]string{model.MetricNameLabel: "b"}, Store: store}, func(Result) error { return nil })
	var perr *Error
	if !errors.As(err, &perr) || perr.Type != ErrorBadData {
		t.Fatalf("got %v", err)
	}
}

func TestDashboardVariablesAreMatchedByTheirWholeName(t *testing.T) {
	if got := ExpandVariables(`x / $__range_ms_test + $__range_ms`, time.Minute, time.Hour); got != `x / $__range_ms_test + 3600000` {
		t.Fatal(got)
	}
	for _, q := range []string{`x / $__range_ms_test`, `{"$__range_ms_test"}`, `count_values("$host", x)`} {
		if _, err := ParseDashboardQuery(q); err == nil || !strings.Contains(err.Error(), "is not a variable") {
			t.Fatalf("%s: %v", q, err)
		}
	}
}

func TestLabelReplaceMayNameItsGroups(t *testing.T) {
	for _, q := range []string{
		`label_replace(up, "dst", "${host}", "src", "(?P<host>.*)")`,
		`label_replace(up, "dst", "$1-$host", "src", "(?P<host>.*)")`,
	} {
		if _, err := ParseDashboardQuery(q); err != nil {
			t.Fatalf("%s: %v", q, err)
		}
	}
	if _, err := ParseDashboardQuery(`label_replace(up{a="$instance"}, "dst", "$1", "src", "(.*)")`); err == nil || !strings.Contains(err.Error(), "$instance is not a variable") {
		t.Fatalf("a matcher still may not hold one: %v", err)
	}
}

func TestADashboardQueryMayExpandPastTheLengthLimit(t *testing.T) {
	rng := 400*24*time.Hour + time.Hour + time.Minute + time.Second
	query := "vector(1)" + strings.Repeat(" + rate(x[$__range])", (MaxQueryLength-20)/len(" + rate(x[$__range])"))
	if _, err := ParseDashboardQueryAt(query, time.Minute, rng); err != nil {
		t.Fatal(err)
	}
	if len(ExpandVariables(query, time.Minute, rng)) <= MaxQueryLength {
		t.Fatal("the test needs an expansion past the limit")
	}
	if _, err := ParseDashboardQueryAt(query+strings.Repeat(" ", MaxQueryLength), time.Minute, time.Hour); err == nil {
		t.Fatal("the query as written is still limited")
	}
}
