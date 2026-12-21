package tracequery

import (
	"context"
	"errors"
	"testing"

	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

func TestCompareCountsEachAttributeOncePerSpan(t *testing.T) {
	q, err := Parse("{} | compare({})")
	if err != nil {
		t.Fatal(err)
	}
	c := newComparison(q.Metrics, &metricStore{series: map[string]*seriesAcc{}, points: 1, fanout: 1})
	span := requestTrace().Root
	span.S.Attributes = []*commonpb.KeyValue{str("key", "obsolete"), str("key", "one")}
	if err := c.observe(t.Context(), span, 0); err != nil {
		t.Fatal(err)
	}
	series := c.series()
	for side, value := range map[string]Value{"selection": String("one"), "selection_total": nilValue} {
		key := labelsKey([]Label{{compareTypeLabel, String(side)}, {"span.key", value}})
		if s := series[key]; s == nil || s.cells[0].count != 1 {
			t.Fatalf("%s: expected one span, got %+v", key, s)
		}
	}
}

func TestCompareCancellation(t *testing.T) {
	q, err := Parse("{} | compare({})")
	if err != nil {
		t.Fatal(err)
	}
	c := newComparison(q.Metrics, &metricStore{series: map[string]*seriesAcc{}, points: 1, fanout: 1})
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := c.observe(ctx, requestTrace().Root, 0); !errors.Is(err, context.Canceled) || len(c.store.series) != 0 {
		t.Fatalf("canceled comparison: got %v, %d series", err, len(c.store.series))
	}
}

func TestCompareCountsArraysInTotalsOnly(t *testing.T) {
	q, err := Parse("{} | compare({})")
	if err != nil {
		t.Fatal(err)
	}
	c := newComparison(q.Metrics, &metricStore{series: map[string]*seriesAcc{}, points: 1, fanout: 1})
	span := requestTrace().Root
	tags := &commonpb.KeyValue{Key: "tags", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_ArrayValue{ArrayValue: &commonpb.ArrayValue{}}}}
	span.S.Attributes = []*commonpb.KeyValue{tags, tags, {Key: "missing"}}
	if err := c.observe(t.Context(), span, 0); err != nil {
		t.Fatal(err)
	}
	series := c.series()
	total := labelsKey([]Label{{compareTypeLabel, String("selection_total")}, {"span.tags", nilValue}})
	if s := series[total]; s == nil || s.cells[0].count != 1 {
		t.Fatalf("expected one span with tags, got %+v", s)
	}
	for key, s := range series {
		if s.labels[1].Key == "span.missing" || s.labels[1].Key == "span.tags" && key != total {
			t.Errorf("unexpected series %s", key)
		}
	}
}
