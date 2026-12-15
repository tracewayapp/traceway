package tracequery

import (
	"cmp"
	"context"
	"maps"
	"slices"

	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

const (
	defaultCompareTopN = 10
	// Untracked values still count towards the attribute total.
	maxCompareAttributes = 100
	maxCompareValues     = 100
	compareTypeLabel     = "__meta_type"
)

// comparison counts, per time step, the spans of the selection and of the
// baseline that hold each value of each attribute, and how many hold the
// attribute at all.
type comparison struct {
	m          *MetricsAggregate
	store      *metricStore
	attributes map[string]bool
	counts     map[comparisonAttribute]map[string]int64
}

type comparisonAttribute struct {
	side, key string
}

func newComparison(m *MetricsAggregate, store *metricStore) *comparison {
	if m.Fn != "compare" {
		return nil
	}
	return &comparison{m: m, store: store, attributes: map[string]bool{}, counts: map[comparisonAttribute]map[string]int64{}}
}

func (c *comparison) observe(ctx context.Context, s *Span, k int) error {
	side := "baseline"
	if c.m.Selection.matches(ctx, s) {
		start := int64(s.Start())
		if !c.m.HasWindow || start > c.m.SelectionStart && start <= c.m.SelectionEnd {
			side = "selection"
		}
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	count := func(key string, v Value) error {
		if v.IsNil() {
			return nil
		}
		attr := comparisonAttribute{side, key}
		counts := c.counts[attr]
		if counts == nil {
			if !c.attributes[key] && len(c.attributes) >= maxCompareAttributes {
				return nil
			}
			c.attributes[key] = true
			counts = map[string]int64{}
			c.counts[attr] = counts
		}
		total, err := c.store.cell([]Label{{Key: compareTypeLabel, Value: String(side + "_total")}, {Key: key}}, k)
		if err != nil {
			return err
		}
		total.count++
		if v.K == KindArray {
			return nil
		}
		vk := v.key()
		if counts[vk] == 0 && len(counts) >= maxCompareValues {
			return nil
		}
		value, err := c.store.cell([]Label{{Key: compareTypeLabel, Value: String(side)}, {Key: key, Value: v}}, k)
		if err != nil {
			return err
		}
		value.count++
		counts[vk]++
		return nil
	}
	ec := evalContext{span: s}
	for _, in := range compareIntrinsics {
		if v := ec.intrinsic(in.Intrinsic); v.K != KindString || v.S != "" {
			if err := count(in.Text, v); err != nil {
				return err
			}
		}
	}
	// Preserve encounter order for admission but resolve repeated keys the
	// same way as the evaluator before counting each span once.
	var keys []string
	values := map[string]*commonpb.AnyValue{}
	for _, scope := range []struct {
		prefix string
		attrs  []*commonpb.KeyValue
	}{
		{"span.", s.S.GetAttributes()},
		{"resource.", s.Context.GetResource().GetAttributes()},
		{"instrumentation.", s.Scope.GetAttributes()},
	} {
		for _, kv := range scope.attrs {
			if err := ctx.Err(); err != nil {
				return err
			}
			if kv.Key == shared.DebugIdsAttribute {
				continue
			}
			key := scope.prefix + kv.Key
			if !c.attributes[key] {
				if len(c.attributes) >= maxCompareAttributes || kv.GetValue().GetValue() == nil {
					continue
				}
				c.attributes[key] = true
			}
			if _, seen := values[key]; !seen {
				keys = append(keys, key)
			}
			values[key] = kv.Value
		}
	}
	for _, key := range keys {
		if err := ctx.Err(); err != nil {
			return err
		}
		v := fromAnyValue(values[key])
		if key == "resource.service.name" {
			v, _ = s.resourceAttribute("service.name")
		}
		if err := count(key, v); err != nil {
			return err
		}
	}
	return nil
}

// The intrinsics compare() counts, by their TraceQL names: the others are
// unique per span, measures, or properties of the whole trace.
var compareIntrinsics = []Attribute{
	{Text: "span:name", Intrinsic: iName},
	{Text: "span:status", Intrinsic: iStatus},
	{Text: "span:statusMessage", Intrinsic: iStatusMessage},
	{Text: "span:kind", Intrinsic: iKind},
	{Text: "instrumentation:name", Intrinsic: iScopeName},
	{Text: "instrumentation:version", Intrinsic: iScopeVersion},
}

// series keeps, per side and attribute, the TopN values held by the most spans,
// and every total.
func (c *comparison) series() map[string]*seriesAcc {
	type group struct {
		attr  comparisonAttribute
		value string
	}
	keep := map[group]bool{}
	for attr, counts := range c.counts {
		ranked := slices.Collect(maps.Keys(counts))
		slices.SortFunc(ranked, func(a, b string) int {
			if order := cmp.Compare(counts[b], counts[a]); order != 0 {
				return order
			}
			return cmp.Compare(a, b)
		})
		for _, vk := range ranked[:min(c.m.TopN, len(ranked))] {
			keep[group{attr, vk}] = true
		}
	}
	out := map[string]*seriesAcc{}
	for key, acc := range c.store.series {
		side, label := acc.labels[0].Value.S, acc.labels[1]
		if label.Value.IsNil() || keep[group{comparisonAttribute{side, label.Key}, label.Value.key()}] {
			out[key] = acc
		}
	}
	return out
}
