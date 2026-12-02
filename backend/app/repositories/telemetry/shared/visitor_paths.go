package shared

import (
	"errors"
	"maps"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
)

const (
	visitorPathSteps         = 5
	visitorPathRoutesPerStep = 6
	VisitorPathReadLimit     = 200_000
	visitorPathTextLimit     = 16 << 20
)

var ErrVisitorPathReadLimit = errors.New("too many visitor path events in the selected period")

type VisitorPathQuery struct {
	ProjectId uuid.UUID
	From, To  time.Time
	EventName string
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
	Sessions int               `json:"sessions"`
	Nodes    []VisitorPathNode `json:"nodes"`
	Links    []VisitorPathLink `json:"links"`
}

type visitorPathRows interface {
	Next() bool
	Scan(...any) error
	Err() error
}

type observedPath struct {
	routes       []string
	before       bool
	ended        bool
	matchedEvent bool
}

// ReadVisitorPaths consumes events in timestamp order. A pre-window start or view rules out a new
// entry, and any view after an end invalidates that end. Only a recorded end adds an Exit node.
func ReadVisitorPaths(rows visitorPathRows, eventName string) (VisitorPaths, error) {
	paths := make(map[string]*observedPath)
	textBytes := 0
	for i := 1; rows.Next(); i++ {
		if i > VisitorPathReadLimit {
			return VisitorPaths{}, ErrVisitorPathReadLimit
		}
		var session, event, route string
		var before bool
		if err := rows.Scan(&session, &event, &route, &before); err != nil {
			return VisitorPaths{}, err
		}
		textBytes += len(session) + len(route)
		if textBytes > visitorPathTextLimit {
			return VisitorPaths{}, ErrVisitorPathReadLimit
		}
		route = strings.TrimSpace(route)
		path := paths[session]
		if path == nil {
			path = &observedPath{}
			paths[session] = path
		}
		path.matchedEvent = path.matchedEvent || (!before && event == eventName)
		switch event {
		case "page_view":
			if route == "" {
				continue
			}
			path.before = path.before || before
			if !path.before && len(path.routes) < visitorPathSteps {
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
	if eventName != "" {
		maps.DeleteFunc(paths, func(_ string, path *observedPath) bool { return !path.matchedEvent })
	}
	return aggregateVisitorPaths(paths), nil
}

func aggregateVisitorPaths(paths map[string]*observedPath) VisitorPaths {
	result := VisitorPaths{Nodes: []VisitorPathNode{}, Links: []VisitorPathLink{}}
	var routeCounts [visitorPathSteps]map[string]int
	var exits [visitorPathSteps]int
	for i := range routeCounts {
		routeCounts[i] = make(map[string]int)
	}
	for _, path := range paths {
		if path.before || len(path.routes) == 0 {
			continue
		}
		result.Sessions++
		for i, route := range path.routes {
			routeCounts[i][route]++
		}
		if path.ended && len(path.routes) < visitorPathSteps {
			exits[len(path.routes)]++
		}
	}

	var nodeIDs [visitorPathSteps]map[string]int
	var otherIDs, exitIDs [visitorPathSteps]int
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
		if path.before || len(path.routes) == 0 {
			continue
		}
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
		if path.ended && len(path.routes) < visitorPathSteps {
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
