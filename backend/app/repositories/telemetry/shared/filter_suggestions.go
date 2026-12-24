// Use the entire filtered result set for suggestions, including rows beyond the current page.
package shared

import (
	"errors"
	"strings"
)

type FilterSuggestion struct {
	Key    string `json:"key"`
	Field  string `json:"field"`
	Search string `json:"search"`
}

type SuggestionSource int

const (
	LogSuggestions SuggestionSource = iota
	SpanSuggestions
	SessionSuggestions
	EndpointSuggestions
)

type SuggestionDialect int

const (
	SQLiteSuggestions SuggestionDialect = iota
	DuckDBSuggestions
	ClickHouseSuggestions
)

var ErrSuggestion = errors.New("invalid suggestion target")

// Only schema-defined column names may appear in SQL. Bind attribute keys as literal
// parameters so dots, quotes and brackets never become JSONPath syntax.
func (s FilterSuggestion) Query(source SuggestionSource, dialect SuggestionDialect, from string, args []any) (string, []any, error) {
	columns := []string{"attributes"}
	prefixes := []string{""}
	switch source {
	case LogSuggestions:
		columns = []string{"log_attributes", "resource_attributes", "scope_attributes"}
		prefixes = []string{"log.", "resource.", "scope."}
	case SpanSuggestions:
		columns = []string{"span_attributes"}
	case EndpointSuggestions:
		if dialect == ClickHouseSuggestions {
			columns[0] = "JSONExtract(attributes, 'Map(String, String)')"
		}
	}
	var parts []string
	if s.Field != "" {
		var col string
		if source == LogSuggestions {
			col = map[string]string{"serviceName": "service_name", "scopeName": "scope_name", "traceId": "trace_id", "spanId": "span_id"}[s.Field]
		}
		if source == SpanSuggestions {
			col = map[string]string{"service": "service_name", "traceId": "trace_id"}[s.Field]
		}
		if col == "" || s.Key != "" {
			return "", nil, ErrSuggestion
		}
		parts = append(parts, "SELECT "+col+" AS candidate FROM "+from)
	} else {
		var all []any
		for i, col := range columns {
			prefix := prefixes[i]
			if s.Key != "" && (!strings.HasPrefix(s.Key, prefix) || len(s.Key) == len(prefix)) {
				continue
			}
			key := strings.TrimPrefix(s.Key, prefix)
			var sql string
			if dialect == ClickHouseSuggestions {
				if key == "" {
					sql = "SELECT arrayJoin(arrayMap(k -> concat('" + prefix + "', k), mapKeys(" + col + "))) AS candidate FROM " + from
					all = append(all, args...)
				} else {
					sql = "SELECT attrs[?] AS candidate FROM (SELECT " + col + " AS attrs FROM " + from + ") WHERE mapContains(attrs, ?)"
					all = append(all, key)
					all = append(all, args...)
					all = append(all, key)
				}
			} else {
				all = append(all, args...)
				expr := "'" + prefix + "' || kv.key"
				if key != "" {
					expr = "CAST(kv.value AS TEXT)"
					if dialect == DuckDBSuggestions {
						expr = "json_extract_string(kv.value, '$')"
					}
				}
				if dialect == DuckDBSuggestions && key == "" {
					sql = "SELECT '" + prefix + "' || unnest(json_keys(" + col + ")) AS candidate FROM " + from
				} else {
					sql = "SELECT " + expr + " AS candidate FROM (SELECT " + col + " AS attrs FROM " + from + ") scoped, json_each(scoped.attrs) AS kv"
					if key != "" {
						sql += " WHERE kv.key = ?"
						all = append(all, key)
					}
				}
			}
			parts = append(parts, sql)
		}
		if len(parts) == 0 {
			return "", nil, ErrSuggestion
		}
		args = all
	}
	predicate := "length(candidate) BETWEEN 1 AND 256"
	if s.Search != "" {
		if dialect == ClickHouseSuggestions {
			predicate += " AND positionCaseInsensitiveUTF8(candidate, ?) > 0"
		} else {
			predicate += " AND instr(lower(candidate), lower(?)) > 0"
		}
		args = append(args, s.Search)
	}
	// The shortest match of a search comes first, so the value that is exactly what
	// was typed is never among the ones the limit cuts off.
	order := "candidate"
	if s.Search != "" {
		order = "length(candidate), candidate"
	}
	return "SELECT candidate FROM (" + strings.Join(parts, " UNION ALL ") + ") candidates WHERE " + predicate + " GROUP BY candidate ORDER BY " + order + " LIMIT 40", args, nil
}

type candidateRows interface {
	Next() bool
	Scan(...any) error
	Err() error
}

func ReadSuggestions(rows candidateRows) ([]string, error) {
	out := make([]string, 0, 40)
	for rows.Next() {
		var s string
		if err := rows.Scan(&s); err != nil {
			return nil, err
		}
		out = append(out, s)
	}
	return out, rows.Err()
}
