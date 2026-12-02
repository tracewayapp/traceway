package shared

import (
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
)

const (
	visitorPathDefaultSteps  = 5
	visitorPathRoutesPerStep = 6
	VisitorPathReadLimit     = 200_000
	visitorPathTextLimit     = 16 << 20
	VisitorPathMaxFilters    = 16
	visitorPathSuggestLimit  = 100
)

var ErrVisitorPathReadLimit = errors.New("too many visitor path events in the selected period")

type VisitorPathSuggestions struct {
	Key    string
	Search string
}

type VisitorPathQuery struct {
	ProjectId   uuid.UUID
	From, To    time.Time
	Filters     []SessionAttributeFilter
	MaxSteps    int // Zero uses the default. A negative value includes every observed step.
	Suggestions *VisitorPathSuggestions
}

func (q VisitorPathQuery) needsAttributes() bool {
	return q.Suggestions != nil || slices.ContainsFunc(q.Filters, func(filter SessionAttributeFilter) bool {
		return filter.Key != "event.name"
	})
}

// VisitorPathExtraRows includes rows needed for filters and discovery inside the selected window only.
// The SQL expressions come from the storage implementation. User-supplied values are bound separately.
func (q VisitorPathQuery) VisitorPathExtraRows(fromExpression string, from any, attributesExpression string) (string, string, []any) {
	if q.needsAttributes() {
		return " OR timestamp >= " + fromExpression, attributesExpression, []any{from}
	}
	if len(q.Filters) == 0 {
		return "", "''", nil
	}
	if slices.ContainsFunc(q.Filters, func(filter SessionAttributeFilter) bool { return filter.Contains }) {
		return " OR (timestamp >= " + fromExpression + " AND event_name <> '')", "''", []any{from}
	}
	args := []any{from}
	for _, filter := range q.Filters {
		args = append(args, filter.Value)
	}
	params := strings.Repeat("?, ", len(q.Filters)-1) + "?"
	return " OR (timestamp >= " + fromExpression + " AND event_name IN (" + params + "))", "''", args
}

func (q VisitorPathQuery) Lookback() time.Time {
	return q.From.Add(-SessionMaxSpan)
}

type VisitorPathNode struct {
	Step     int    `json:"step"`
	Kind     string `json:"kind"`
	Route    string `json:"route,omitempty"`
	Sessions int    `json:"sessions"`
}

type VisitorPathLink struct {
	Source   int `json:"source"`
	Target   int `json:"target"`
	Sessions int `json:"sessions"`
}

type VisitorPaths struct {
	Sessions    int               `json:"sessions"`
	Nodes       []VisitorPathNode `json:"nodes"`
	Links       []VisitorPathLink `json:"links"`
	Suggestions []string          `json:"suggestions"`
}

type visitorPathRows interface {
	Next() bool
	Scan(...any) error
	Err() error
}

type observedPath struct {
	routes      []string
	before      bool
	ended       bool
	matches     uint32
	suggestions map[string]struct{}
}

// ReadVisitorPaths consumes events in timestamp order. A pre-window start or view rules out a new
// entry, and any view after an end invalidates that end. Only a recorded end adds an Exit node.
func ReadVisitorPaths(rows visitorPathRows, q VisitorPathQuery) (VisitorPaths, error) {
	paths := make(map[string]*observedPath)
	textBytes := 0
	maxSteps := q.MaxSteps
	if maxSteps == 0 {
		maxSteps = visitorPathDefaultSteps
	}
	if maxSteps < 0 {
		maxSteps = VisitorPathReadLimit + 1
	}
	var filterMask uint32
	foldedValues := make([]string, len(q.Filters))
	for i, filter := range q.Filters {
		if !filter.Exclude {
			filterMask |= 1 << i
		}
		if filter.Contains {
			foldedValues[i] = strings.ToLower(filter.Value)
		}
	}
	for i := 1; rows.Next(); i++ {
		if i > VisitorPathReadLimit {
			return VisitorPaths{}, ErrVisitorPathReadLimit
		}
		var session, event, route, encodedAttrs string
		var before bool
		if err := rows.Scan(&session, &event, &route, &before, &encodedAttrs); err != nil {
			return VisitorPaths{}, err
		}
		textBytes += len(session) + len(event) + len(route) + len(encodedAttrs)
		if textBytes > visitorPathTextLimit {
			return VisitorPaths{}, ErrVisitorPathReadLimit
		}
		route = strings.TrimSpace(route)
		path := paths[session]
		if path == nil {
			path = &observedPath{}
			paths[session] = path
		}
		if !before && (len(q.Filters) > 0 || q.Suggestions != nil) {
			var attrs map[string]string
			if encodedAttrs != "" {
				if err := json.Unmarshal([]byte(encodedAttrs), &attrs); err != nil {
					return VisitorPaths{}, err
				}
			}
			for i, filter := range q.Filters {
				value, exists := attrs[filter.Key]
				if filter.Key == "event.name" {
					value, exists = event, event != ""
				}
				if !exists || path.matches&(1<<i) != 0 {
					continue
				}
				matches := value == filter.Value
				if filter.Contains {
					matches = strings.Contains(strings.ToLower(value), foldedValues[i])
				}
				if matches {
					path.matches |= 1 << i
				}
			}
			if q.Suggestions != nil {
				path.collectSuggestions(attrs, q.Suggestions)
			}
		}
		switch event {
		case "page_view":
			if route == "" {
				continue
			}
			path.before = path.before || before
			if !path.before && len(path.routes) < maxSteps {
				path.routes = append(path.routes, route)
			}
			path.ended = false
		case "session.start":
			path.before = path.before || before
		case "session.end":
			path.ended = !before
		}
	}
	if err := rows.Err(); err != nil {
		return VisitorPaths{}, err
	}
	// A negative condition passes only if no record in the session matched it.
	cohort := make([]*observedPath, 0, len(paths))
	for _, path := range paths {
		if !path.before && len(path.routes) > 0 && path.matches == filterMask {
			cohort = append(cohort, path)
		}
	}
	if q.Suggestions != nil {
		return VisitorPaths{Suggestions: visitorPathSuggestions(cohort, q)}, nil
	}
	return aggregateVisitorPaths(cohort, maxSteps), nil
}

func (p *observedPath) collectSuggestions(attrs map[string]string, q *VisitorPathSuggestions) {
	if p.suggestions == nil {
		p.suggestions = make(map[string]struct{})
	}
	if q.Key == "" {
		for key, value := range attrs {
			if value != "" {
				p.suggestions[key] = struct{}{}
			}
		}
	} else if value := attrs[q.Key]; value != "" && strings.Contains(strings.ToLower(value), q.Search) {
		p.suggestions[value] = struct{}{}
	}
}

func visitorPathSuggestions(cohort []*observedPath, q VisitorPathQuery) []string {
	excluded := make(map[string]bool)
	for _, f := range q.Filters {
		if q.Suggestions.Key == "" && f.Key != "event.name" {
			excluded[f.Key] = true
		} else if f.Key == q.Suggestions.Key && !f.Contains && !f.Exclude {
			excluded[f.Value] = true
		}
	}
	values := make(map[string]bool)
	for _, path := range cohort {
		for value := range path.suggestions {
			if !excluded[value] {
				values[value] = true
			}
		}
	}
	result := make([]string, 0, len(values))
	for value := range values {
		result = append(result, value)
	}
	slices.Sort(result)
	if q.Suggestions.Key == "" {
		for _, preferred := range []string{"user.id", "event.name"} {
			if i := slices.Index(result, preferred); i > 0 {
				copy(result[1:i+1], result[:i])
				result[0] = preferred
			}
		}
	}
	return result[:min(len(result), visitorPathSuggestLimit)]
}

func aggregateVisitorPaths(paths []*observedPath, maxSteps int) VisitorPaths {
	result := VisitorPaths{Nodes: []VisitorPathNode{}, Links: []VisitorPathLink{}}
	result.Sessions = len(paths)
	steps := 0
	for _, path := range paths {
		columns := len(path.routes)
		if path.ended && columns < maxSteps {
			columns++
		}
		steps = max(steps, columns)
	}
	routeCounts := make([]map[string]int, steps)
	exits := make([]int, steps)
	for i := range routeCounts {
		routeCounts[i] = make(map[string]int)
	}
	for _, path := range paths {
		for i, route := range path.routes {
			routeCounts[i][route]++
		}
		if path.ended && len(path.routes) < maxSteps {
			exits[len(path.routes)]++
		}
	}

	nodeIDs := make([]map[string]int, steps)
	otherIDs, exitIDs := make([]int, steps), make([]int, steps)
	for i, counts := range routeCounts {
		nodeIDs[i] = make(map[string]int)
		routes := make([]string, 0, len(counts))
		for route := range counts {
			routes = append(routes, route)
		}
		slices.SortFunc(routes, func(a, b string) int {
			if counts[a] != counts[b] {
				return counts[b] - counts[a]
			}
			return strings.Compare(a, b)
		})
		other := 0
		for rank, route := range routes {
			if rank >= visitorPathRoutesPerStep {
				other += counts[route]
				continue
			}
			nodeIDs[i][route] = len(result.Nodes)
			result.Nodes = append(result.Nodes, VisitorPathNode{i + 1, "route", route, counts[route]})
		}
		if other > 0 {
			otherIDs[i] = len(result.Nodes)
			result.Nodes = append(result.Nodes, VisitorPathNode{i + 1, "other", "", other})
		}
		if exits[i] > 0 {
			exitIDs[i] = len(result.Nodes)
			result.Nodes = append(result.Nodes, VisitorPathNode{i + 1, "exit", "", exits[i]})
		}
	}

	links := make(map[[2]int]int)
	for _, path := range paths {
		var previous int
		for i, route := range path.routes {
			node, ok := nodeIDs[i][route]
			if !ok {
				node = otherIDs[i]
			}
			if i > 0 {
				links[[2]int{previous, node}]++
			}
			previous = node
		}
		if path.ended && len(path.routes) < maxSteps {
			links[[2]int{previous, exitIDs[len(path.routes)]}]++
		}
	}
	for pair, count := range links {
		result.Links = append(result.Links, VisitorPathLink{pair[0], pair[1], count})
	}
	slices.SortFunc(result.Links, func(a, b VisitorPathLink) int {
		if a.Source != b.Source {
			return a.Source - b.Source
		}
		return a.Target - b.Target
	})
	return result
}
