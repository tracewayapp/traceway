package promquery

import (
	"strings"

	"github.com/prometheus/common/model"

	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql/parser"
)

// escapeName is Prometheus' underscore escaping: every character a classic metric
// or label name cannot hold becomes an underscore, so the OpenTelemetry name
// http.server.duration is also reachable as http_server_duration. One character
// always becomes one, which is what lets the storage filter on an escaped label
// with a LIKE pattern.
func escapeName(name string, metric bool) string {
	var b strings.Builder
	b.Grow(len(name))
	for i, r := range name {
		switch {
		case r == '_', r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9' && i > 0, metric && r == ':':
			b.WriteRune(r)
		default:
			b.WriteByte('_')
		}
	}
	return b.String()
}

// names records which metric and label names a query writes, so a stored name is
// shown the way the query refers to it: a query that groups by host_name gets the
// tag host.name back as host_name, one that writes {"host.name"="a"} keeps the dot.
type names struct {
	metrics map[string]bool
	labels  map[string]bool
}

func referencedNames(exprs ...parser.Node) names {
	refs := names{metrics: map[string]bool{}, labels: map[string]bool{}}
	for _, expr := range exprs {
		parser.Inspect(expr, func(node parser.Node, _ []parser.Node) error {
			switch n := node.(type) {
			case *parser.VectorSelector:
				refs.addMatchers(n.LabelMatchers)
			case *parser.AggregateExpr:
				for _, l := range n.Grouping {
					refs.labels[l] = true
				}
			case *parser.BinaryExpr:
				if n.VectorMatching != nil {
					for _, l := range n.VectorMatching.MatchingLabels {
						refs.labels[l] = true
					}
					for _, l := range n.VectorMatching.Include {
						refs.labels[l] = true
					}
				}
			case *parser.Call:
				for i, arg := range n.Args {
					if s, ok := arg.(*parser.StringLiteral); ok && namesLabel(n.Func.Name, i) {
						refs.labels[s.Val] = true
					}
				}
			}
			return nil
		})
	}
	return refs
}

// namesLabel reports whether argument i of a function is a label name. The other
// string arguments, such as label_replace's replacement and regular expression
// or label_join's separator, are text.
func namesLabel(function string, i int) bool {
	switch function {
	case "label_replace":
		return i == 1 || i == 3
	case "label_join":
		return i == 1 || i >= 3
	case "sort_by_label", "sort_by_label_desc":
		return i >= 1
	}
	return false
}

func (n names) addMatchers(matchers []*labels.Matcher) {
	for _, m := range matchers {
		if m.Name != model.MetricNameLabel {
			n.labels[m.Name] = true
		} else if m.Type == labels.MatchEqual {
			n.metrics[m.Value] = true
		}
	}
}

func (n names) metricName(name string) string {
	if escaped := escapeName(name, true); escaped != name && n.metrics[escaped] && !n.metrics[name] {
		return escaped
	}
	return name
}

// labelNames returns the names a stored tag is shown under: escaped when the query
// writes only the escaped form, both when it writes both (a dashboard filter on
// host.name added to a query that groups by host_name), else as stored.
func (n names) labelNames(key string) []string {
	escaped := escapeName(key, false)
	switch {
	case escaped == key || !n.labels[escaped]:
		return []string{key}
	case n.labels[key]:
		return []string{key, escaped}
	}
	return []string{escaped}
}

// MetricNameMatches reports whether a metric name a client wrote, as stored or
// underscore-escaped, names the stored metric.
func MetricNameMatches(stored, asked string) bool {
	return stored == asked || escapeName(stored, true) == asked
}

// matchesName reports whether a __name__ matcher accepts a stored metric name,
// written as stored or escaped. A negative matcher excludes either spelling.
func matchesName(m *labels.Matcher, name string) bool {
	escaped := escapeName(name, true)
	if m.Type == labels.MatchNotEqual || m.Type == labels.MatchNotRegexp {
		return m.Matches(name) && m.Matches(escaped)
	}
	return m.Matches(name) || m.Matches(escaped)
}
