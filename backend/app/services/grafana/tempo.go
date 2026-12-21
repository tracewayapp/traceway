package grafana

import (
	"encoding/json"
	"fmt"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
)

// convertTempoTarget keeps a Tempo panel's TraceQL metrics query as a traceql
// source. A search, or a query builder target, finds traces, which a widget
// cannot draw.
func (v dashboardVariables) convertTempoTarget(target grafanaTarget, panel string) (map[string]any, string) {
	var query, queryType, mode string
	if (len(target.QueryType) > 0 && json.Unmarshal(target.QueryType, &queryType) != nil) ||
		(queryType != "" && queryType != "traceql") ||
		(len(target.Query) > 0 && json.Unmarshal(target.Query, &query) != nil) {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: only TraceQL queries written as text can be converted.", panel)
	}
	if (len(target.MetricsQueryType) > 0 && json.Unmarshal(target.MetricsQueryType, &mode) != nil) || (mode != "" && mode != "range" && mode != "instant") {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: expected range or instant mode.", panel)
	}
	query = strings.TrimSpace(query)
	if query == "" {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: no TraceQL text.", panel)
	}
	var pinned []string
	var out strings.Builder
	tooLong := fmt.Sprintf("Skipped a Tempo query of %s: the query exceeds %d bytes.", panel, tracequery.MaxQueryLength)
	if len(query) > tracequery.MaxQueryLength {
		return nil, tooLong
	}
	for i := 0; i < len(query); {
		if query[i] != '"' && query[i] != '`' {
			if out.Len() == tracequery.MaxQueryLength {
				return nil, tooLong
			}
			out.WriteByte(query[i])
			i++
			continue
		}
		end := quotedEnd(query, i)
		operand := query[i:end]
		if len(operand) < 2 || operand[len(operand)-1] != operand[0] {
			return nil, fmt.Sprintf("Skipped a Tempo query of %s: unterminated string.", panel)
		}
		if templateVariableRe.MatchString(operand) {
			ref := operand[1 : len(operand)-1]
			prefix := strings.TrimSpace(query[:i])
			selected, ok := v.values[referenceName(ref)]
			switch {
			case ok && (strings.HasSuffix(prefix, "=~") || strings.HasSuffix(prefix, "!~")):
				operand = selected.pattern
			case ok && selected.exact != "" && strings.HasSuffix(prefix, "="):
				operand = selected.exact
			default:
				return nil, fmt.Sprintf("Skipped a Tempo query of %s: it uses an embedded variable or a variable without a saved selection. Traceway has no dashboard variables.", panel)
			}
			pinned = append(pinned, ref)
		}
		if len(operand) > tracequery.MaxQueryLength-out.Len() {
			return nil, tooLong
		}
		out.WriteString(operand)
		i = end
	}
	query = out.String()
	if templateVariableRe.MatchString(query) {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: unresolved dashboard variable.", panel)
	}
	q, err := tracequery.Parse(query)
	if err != nil {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: %v.", panel, err)
	}
	if q.Metrics == nil {
		return nil, fmt.Sprintf("Skipped a Tempo query of %s: it searches traces, and a widget charts TraceQL metrics queries only.", panel)
	}
	source := map[string]any{"type": "traceql", "query": query}
	if mode == "instant" {
		source["instant"] = true
	}
	if label := strings.TrimSpace(target.LegendFormat); label != "" && label != "__auto" && !strings.Contains(label, "{{") {
		source["label"] = label
	}
	if len(pinned) > 0 {
		return source, fmt.Sprintf("Fixed %s at the saved selection in %s. Traceway has no dashboard variables.", strings.Join(pinned, ", "), panel)
	}
	return source, ""
}
