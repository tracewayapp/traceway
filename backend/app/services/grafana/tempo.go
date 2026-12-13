package grafana

import (
	"fmt"
	"regexp"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
)

// A string operand that is nothing but a variable, after a comparison: the
// form a TraceQL query takes a dashboard variable in, such as
// { resource.service.name = "$service" }.
var traceQLVariableOperand = regexp.MustCompile(`(=~|!~|!=|=)(\s*)"(\$\w+|\$\{\w+(?::regex)?\}|\[\[\w+\]\])"`)

// convertTempoTarget keeps a Tempo panel's TraceQL metrics query as a traceql
// source. A search, or a query builder target, finds traces, which a widget
// cannot draw.
func (v dashboardVariables) convertTempoTarget(target grafanaTarget, panel string) (map[string]any, string) {
	query := strings.TrimSpace(target.Query)
	if query == "" {
		return nil, ""
	}
	if target.QueryType != "" && target.QueryType != "traceql" {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: only TraceQL queries written as text can be converted.", panel)
	}
	var pinned []string
	var unbound bool
	query = traceQLVariableOperand.ReplaceAllStringFunc(query, func(m string) string {
		parts := traceQLVariableOperand.FindStringSubmatch(m)
		op, space, ref := parts[1], parts[2], parts[3]
		selected, ok := v.values[referenceName(ref)]
		switch {
		case ok && (op == "=~" || op == "!~"):
			pinned = append(pinned, ref)
			return op + space + selected.pattern
		case ok && selected.exact != "":
			pinned = append(pinned, ref)
			return op + space + selected.exact
		}
		unbound = true
		return m
	})
	if unbound {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: it uses a dashboard variable without a saved selection. Traceway has no dashboard variables.", panel)
	}
	q, err := tracequery.Parse(query)
	if err != nil {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: %v.", panel, err)
	}
	if q.Metrics == nil {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: it searches traces, and a widget charts TraceQL metrics queries only.", panel)
	}
	source := map[string]any{"type": "traceql", "query": query}
	if label := strings.TrimSpace(target.LegendFormat); label != "" && label != "__auto" && !strings.Contains(label, "{{") {
		source["label"] = label
	}
	if len(pinned) > 0 {
		return source, fmt.Sprintf("Fixed %s at the saved selection in %s. Traceway has no dashboard variables.", strings.Join(pinned, ", "), panel)
	}
	return source, ""
}
