package logquery

import (
	"context"
	"errors"
	"sort"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// The label endpoints answer from a sample of the lines in their range rather
// than an index, which Traceway does not keep: the newest lines of each of a few
// slices of the range, so that a label seen only early in it is still found.
const (
	sampleSlices        = 8
	sampleLinesPerSlice = 500
	// sampleReadsPerSlice bounds the lines a slice reads looking for matches,
	// when SQL cannot apply the selector itself.
	sampleReadsPerSlice = 50_000
	// MaxSelectors bounds the match[] selectors of one request.
	MaxSelectors = 16
)

type MetadataRequest struct {
	ProjectId uuid.UUID
	// Selectors are alternatives, as Loki reads several match[]: a line matching
	// any of them counts. None selects every line.
	Selectors  [][]*labels.Matcher
	Start, End time.Time
	Store      Store
}

func (req MetadataRequest) selectors() [][]*labels.Matcher {
	if len(req.Selectors) == 0 {
		return [][]*labels.Matcher{nil}
	}
	return req.Selectors
}

func (req MetadataRequest) sample(ctx context.Context) ([]*lineLabels, error) {
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	store := req.Store
	if store == nil {
		store = DefaultStore
	}
	var out []*lineLabels
	for _, matchers := range req.selectors() {
		lines, err := req.sampleSelector(ctx, store, matchers)
		if err != nil {
			return nil, err
		}
		out = append(out, lines...)
	}
	return out, nil
}

func (req MetadataRequest) sampleSelector(ctx context.Context, store Store, matchers []*labels.Matcher) ([]*lineLabels, error) {
	p := planFor(&LogExpr{Matchers: matchers})
	slice := req.End.Sub(req.Start) / sampleSlices
	var out []*lineLabels
	for i := 0; i < sampleSlices; i++ {
		hi := req.End.Add(-time.Duration(i) * slice)
		lo := hi.Add(-slice)
		if i == sampleSlices-1 {
			lo = req.Start
		}
		if !hi.After(lo) {
			continue
		}
		sel := shared.LogQLSelect{LogQLFilter: p.filter(), Order: shared.LogQLDescending, Limit: sampleLinesPerSlice}
		sel.ProjectId, sel.After, sel.Until = req.ProjectId, lo, hi
		if !p.exact {
			sel.Limit = 0
		}
		kept, read := 0, 0
		errDone := errors.New("done")
		err := store.StreamLogs(ctx, sel, func(r *models.LogRecord) error {
			if read++; read > sampleReadsPerSlice {
				return errDone
			}
			l := recordLabels(r)
			if l.matches(matchers) {
				out = append(out, l)
				if kept++; kept >= sampleLinesPerSlice {
					return errDone
				}
			}
			return nil
		})
		if err != nil && err != errDone {
			return nil, storageFailed(ctx, err)
		}
	}
	return out, nil
}

// LabelNames lists the stream labels of the matching lines, and detected_level,
// which Grafana groups log volume by.
func LabelNames(ctx context.Context, req MetadataRequest) ([]string, error) {
	lines, err := req.sample(ctx)
	if err != nil {
		return nil, err
	}
	names := map[string]bool{}
	for _, l := range lines {
		for name, e := range l.m {
			if e.cat == catStream || name == LabelDetectedLevel {
				names[name] = true
			}
		}
	}
	return sortedNames(names), nil
}

// LabelValues lists the values of any label of the matching lines, structured
// metadata included.
func LabelValues(ctx context.Context, req MetadataRequest, name string) ([]string, error) {
	lines, err := req.sample(ctx)
	if err != nil {
		return nil, err
	}
	values := map[string]bool{}
	for _, l := range lines {
		if v := l.get(name); v != "" {
			values[v] = true
		}
	}
	return sortedNames(values), nil
}

// Series lists the distinct stream label sets of the matching lines.
func Series(ctx context.Context, req MetadataRequest) ([]labels.Labels, error) {
	lines, err := req.sample(ctx)
	if err != nil {
		return nil, err
	}
	seen := map[uint64]bool{}
	var out []labels.Labels
	for _, l := range lines {
		stream := l.ofCategory(catStream)
		if h := stream.Hash(); !seen[h] {
			seen[h] = true
			out = append(out, stream)
		}
	}
	sort.Slice(out, func(i, j int) bool { return labels.Compare(out[i], out[j]) < 0 })
	return out, nil
}

type DetectedField struct {
	Label       string `json:"label"`
	Type        string `json:"type"`
	Cardinality int    `json:"cardinality"`
}

// DetectedFields lists the structured metadata of the matching lines with the
// type its values look like, as Loki's field detection does.
func DetectedFields(ctx context.Context, req MetadataRequest) ([]DetectedField, error) {
	lines, err := req.sample(ctx)
	if err != nil {
		return nil, err
	}
	values := map[string]map[string]bool{}
	for _, l := range lines {
		for name, e := range l.m {
			if e.cat != catMeta {
				continue
			}
			if values[name] == nil {
				values[name] = map[string]bool{}
			}
			values[name][e.value] = true
		}
	}
	fields := make([]DetectedField, 0, len(values))
	for _, name := range sortedNames(mapKeys(values)) {
		fields = append(fields, DetectedField{Label: name, Type: fieldType(values[name]), Cardinality: len(values[name])})
	}
	return fields, nil
}

func mapKeys[V any](m map[string]V) map[string]bool {
	out := make(map[string]bool, len(m))
	for k := range m {
		out[k] = true
	}
	return out
}

func fieldType(values map[string]bool) string {
	kinds := []struct {
		name string
		ok   func(string) bool
	}{
		{"int", func(v string) bool { _, err := strconv.ParseInt(v, 10, 64); return err == nil }},
		{"float", func(v string) bool { _, err := strconv.ParseFloat(v, 64); return err == nil }},
		{"boolean", func(v string) bool { _, err := strconv.ParseBool(v); return err == nil }},
		{"duration", func(v string) bool { _, err := time.ParseDuration(v); return err == nil }},
	}
	for _, kind := range kinds {
		all := true
		for v := range values {
			if !kind.ok(v) {
				all = false
				break
			}
		}
		if all {
			return kind.name
		}
	}
	return "string"
}

type IndexStats struct {
	Streams int64 `json:"streams"`
	Chunks  int64 `json:"chunks"`
	Bytes   int64 `json:"bytes"`
	Entries int64 `json:"entries"`
}

// EstimateStats estimates what a query over a selector reads: its lines and their bytes,
// counted per service. Matchers SQL cannot apply are left out, so the estimate can
// be high.
func EstimateStats(ctx context.Context, req MetadataRequest) (IndexStats, error) {
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	store := req.Store
	if store == nil {
		store = DefaultStore
	}
	span := req.End.Sub(req.Start).Nanoseconds()
	if span <= 0 {
		return IndexStats{}, nil
	}
	var stats IndexStats
	services := map[string]bool{}
	for _, matchers := range req.selectors() {
		p := planFor(&LogExpr{Matchers: matchers})
		q := shared.LogQLCount{LogQLFilter: p.filter(), Origin: req.Start, BucketNs: span, GroupBy: []shared.LogQLField{{Kind: shared.LogQLService}}}
		q.ProjectId, q.After, q.Until = req.ProjectId, req.Start, req.End
		rows, err := store.CountLogs(ctx, q)
		if err != nil {
			return IndexStats{}, storageFailed(ctx, err)
		}
		for _, row := range rows {
			stats.Entries += row.Count
			stats.Bytes += row.Bytes
			services[row.Values[0]] = true
		}
	}
	stats.Streams = int64(len(services))
	stats.Chunks = stats.Streams
	return stats, nil
}
