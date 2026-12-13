package tracequery

import (
	"slices"

	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

const (
	defaultCompareTopN = 10
	// The attributes compare() counts, and the values per attribute, are
	// bounded: beyond them, new ones are not counted.
	maxCompareAttributes = 100
	maxCompareValues     = 100
	compareTypeLabel     = "__meta_type"
)

// comparison counts, per time step, the spans of the selection and of the
// baseline that hold each value of each attribute, and how many hold the
// attribute at all.
type comparison struct {
	m      *MetricsAggregate
	counts map[string]*seriesAcc
	// values counts the distinct values seen per side and attribute.
	values map[string]map[string]bool
	totals map[string]int64
}

func newComparison(m *MetricsAggregate) *comparison {
	if m.Fn != "compare" {
		return nil
	}
	return &comparison{m: m, counts: map[string]*seriesAcc{}, values: map[string]map[string]bool{}, totals: map[string]int64{}}
}

func (c *comparison) observe(s *Span, k int) {
	side := "baseline"
	if c.m.Selection.matches(s) {
		start := int64(s.Start())
		if c.m.SelectionStart == 0 || start > c.m.SelectionStart && start <= c.m.SelectionEnd {
			side = "selection"
		}
	}
	ctx := evalContext{span: s}
	count := func(key string, v Value) {
		if v.IsNil() || v.K == KindArray {
			return
		}
		attr := side + "\x00" + key
		seen := c.values[attr]
		if seen == nil {
			if len(c.values) >= 2*maxCompareAttributes {
				return
			}
			seen = map[string]bool{}
			c.values[attr] = seen
		}
		vk := v.key()
		if !seen[vk] {
			if len(seen) >= maxCompareValues {
				return
			}
			seen[vk] = true
		}
		c.cell([]Label{{Key: compareTypeLabel, Value: String(side)}, {Key: key, Value: v}}, k).count++
		c.totals[attr+"\x00"+vk]++
		c.cell([]Label{{Key: compareTypeLabel, Value: String(side + "_total")}, {Key: key}}, k).count++
	}
	for _, in := range compareIntrinsics {
		if v := ctx.intrinsic(in.Intrinsic); v.K != KindString || v.S != "" {
			count(in.Text, v)
		}
	}
	each := func(scope string, attrs []*commonpb.KeyValue) {
		for _, kv := range attrs {
			count(scope+"."+kv.Key, fromAnyValue(kv.Value))
		}
	}
	each("span", s.S.GetAttributes())
	each("resource", s.Context.GetResource().GetAttributes())
	each("instrumentation", s.Scope.GetAttributes())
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

func (c *comparison) cell(labels []Label, k int) *cell {
	key := labelsKey(labels)
	acc := c.counts[key]
	if acc == nil {
		acc = &seriesAcc{labels: labels, cells: map[int]*cell{}}
		c.counts[key] = acc
	}
	if acc.cells[k] == nil {
		acc.cells[k] = &cell{}
	}
	return acc.cells[k]
}

// series keeps, per side and attribute, the TopN values held by the most spans,
// and every total.
func (c *comparison) series() map[string]*seriesAcc {
	keep := map[string]bool{}
	for attr, seen := range c.values {
		ranked := make([]string, 0, len(seen))
		for vk := range seen {
			ranked = append(ranked, vk)
		}
		slices.SortFunc(ranked, func(a, b string) int {
			ca, cb := c.totals[attr+"\x00"+a], c.totals[attr+"\x00"+b]
			switch {
			case ca > cb:
				return -1
			case ca < cb:
				return 1
			}
			return compareStrings(a, b)
		})
		for _, vk := range ranked[:min(c.m.TopN, len(ranked))] {
			keep[attr+"\x00"+vk] = true
		}
	}
	out := map[string]*seriesAcc{}
	for key, acc := range c.counts {
		side, label := acc.labels[0].Value.S, acc.labels[1]
		if label.Value.IsNil() || keep[side+"\x00"+label.Key+"\x00"+label.Value.key()] {
			out[key] = acc
		}
	}
	return out
}

func compareStrings(a, b string) int {
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	}
	return 0
}
