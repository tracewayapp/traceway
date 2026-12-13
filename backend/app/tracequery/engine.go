// Package tracequery evaluates TraceQL, Grafana Tempo's query language, over
// Traceway's spans. Tempo is AGPL, so the parser and evaluator are Traceway's
// own. SQL narrows what is read to the traces that can match; every span is then
// checked here, against the stored OTLP payload.
package tracequery

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

const (
	QueryTimeout = 30 * time.Second
	// MaxQueryLength bounds the text of a query, as in promquery.
	MaxQueryLength = 16 << 10
	// MaxRange bounds what one query reads, as LogQL's does.
	MaxRange = 721 * time.Hour
	// MaxPointsPerSeries bounds (end - start) / step of a metrics query.
	MaxPointsPerSeries = 11_000
	DefaultLimit       = 20
	MaxLimit           = 1_000
	DefaultSpansPerSet = 3
	MaxSpansPerSet     = 1_000
	// traceMargin is how far around the searched range a matching trace's other
	// spans are read: the bound every read of a trace keeps.
	traceMargin = 24 * time.Hour
	// The first slice a search reads, newest first; each next one is four
	// times as long, so a search for recent traces reads little.
	firstSearchSlice = 5 * time.Minute
)

// Variables so that tests can lower them.
var (
	// maxSpansRead bounds the stored spans one query reads.
	maxSpansRead = 5_000_000
	// maxTraceSpans bounds the spans returned for one trace.
	maxTraceSpans = 100_000
	// maxSeries bounds the series of a metrics query.
	maxSeries = 10_000
	// traceBatch is how many traces a search reads at a time.
	traceBatch = 100
	// maxSliceTraces bounds the traces one slice of a search considers.
	maxSliceTraces = 50_000
)

type ErrorType string

const (
	ErrorBadData   ErrorType = "bad_data"
	ErrorExecution ErrorType = "execution"
	ErrorTimeout   ErrorType = "timeout"
	ErrorCanceled  ErrorType = "canceled"
	ErrorInternal  ErrorType = "internal"
)

type Error struct {
	Type ErrorType
	Err  error
}

func (e *Error) Error() string { return e.Err.Error() }
func (e *Error) Unwrap() error { return e.Err }

func badData(err error) error { return &Error{ErrorBadData, err} }

func execution(format string, args ...any) error {
	return &Error{ErrorExecution, fmt.Errorf(format, args...)}
}

// storageFailed classifies a failed read: as the query's timeout or cancellation
// when its context ended, else as an internal error.
func storageFailed(ctx context.Context, err error) error {
	var qerr *Error
	switch {
	case errors.As(err, &qerr):
		return err
	case errors.Is(ctx.Err(), context.DeadlineExceeded), errors.Is(err, context.DeadlineExceeded):
		return &Error{ErrorTimeout, fmt.Errorf("the query timed out after %s; shorten the range or add conditions", QueryTimeout)}
	case ctx.Err() != nil, errors.Is(err, context.Canceled):
		return &Error{ErrorCanceled, errors.New("the request was canceled")}
	}
	return &Error{ErrorInternal, err}
}

// Stats counts what a query read.
type Stats struct {
	InspectedTraces int64
	InspectedSpans  int64
	InspectedBytes  int64
}

func (s *Stats) read(row shared.TraceQLSpanRow) error {
	s.InspectedSpans++
	s.InspectedBytes += int64(len(row.Payload))
	if s.InspectedSpans > int64(maxSpansRead) {
		return execution("the query read more than %d spans; shorten the range or add conditions on the span name, service, status, kind, duration or span attributes", maxSpansRead)
	}
	return nil
}

var errStop = errors.New("stop")

// streamTraces reads the selected spans and hands them to fn a trace at a time.
func streamTraces(ctx context.Context, sel shared.TraceQLSelect, stats *Stats, fn func(*Trace) error) error {
	var b *traceBuilder
	flush := func() error {
		if b == nil {
			return nil
		}
		t, err := b.build()
		if err != nil {
			return &Error{ErrorInternal, err}
		}
		b = nil
		stats.InspectedTraces++
		return fn(t)
	}
	err := telemetry.OtelSpanRepository.StreamTraceQL(ctx, sel, func(row shared.TraceQLSpanRow) error {
		if err := stats.read(row); err != nil {
			return err
		}
		if b == nil || b.id != row.TraceId {
			if err := flush(); err != nil {
				return err
			}
			b = &traceBuilder{id: row.TraceId}
		}
		b.add(row)
		return nil
	})
	if err == nil {
		err = flush()
	}
	if errors.Is(err, errStop) {
		return nil
	}
	if err != nil {
		return storageFailed(ctx, err)
	}
	return nil
}

// SearchRequest asks for the traces with spans recorded from Start to End that
// match a query.
type SearchRequest struct {
	ProjectId   uuid.UUID
	Query       *Query
	Start, End  time.Time
	Limit       int
	SpansPerSet int
}

// TraceMatch is a trace that matched, with the spansets the query selected.
type TraceMatch struct {
	Trace    *Trace
	Spansets []Spanset
}

type SearchResult struct {
	Traces []TraceMatch
	Stats  Stats
}

// Search finds the traces that match a query, those that ran last first.
func Search(ctx context.Context, req SearchRequest) (*SearchResult, error) {
	if req.Query.Metrics != nil {
		return nil, badData(errors.New("a metrics query is answered by the metrics API, not by a search"))
	}
	if req.End.Sub(req.Start) > MaxRange {
		return nil, badData(fmt.Errorf("the range is longer than the %s a query may read", MaxRange))
	}
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	limit := req.Limit
	if limit <= 0 {
		limit = DefaultLimit
	}
	result := &SearchResult{}
	predicate := req.Query.predicate()
	seen := map[string]bool{}
	until, width := req.End, firstSearchSlice
	for until.After(req.Start) || until.Equal(req.Start) {
		after := until.Add(-width)
		if after.Before(req.Start) {
			after = req.Start
		}
		ids, err := telemetry.OtelSpanRepository.TraceQLTraceIds(ctx, shared.TraceQLSelect{
			ProjectId: req.ProjectId, After: after, Until: until, Where: predicate, Limit: maxSliceTraces,
		})
		if err != nil {
			return nil, storageFailed(ctx, err)
		}
		fresh := ids[:0]
		for _, id := range ids {
			if !seen[id] {
				seen[id] = true
				fresh = append(fresh, id)
			}
		}
		for len(fresh) > 0 && len(result.Traces) < limit {
			batch := fresh[:min(traceBatch, len(fresh))]
			fresh = fresh[len(batch):]
			// The traces arrive by id; keep the matches in the order they ran.
			matches := map[string]TraceMatch{}
			err := streamTraces(ctx, shared.TraceQLSelect{ProjectId: req.ProjectId, After: after, Until: until, TraceIds: batch, Margin: traceMargin}, &result.Stats, func(t *Trace) error {
				if sets := req.Query.Pipeline.eval([]Spanset{{Spans: t.Spans}}); len(sets) > 0 {
					matches[t.ID] = TraceMatch{Trace: t, Spansets: sets}
				}
				return nil
			})
			if err != nil {
				return nil, err
			}
			for _, id := range batch {
				if match, ok := matches[id]; ok && len(result.Traces) < limit {
					result.Traces = append(result.Traces, match)
				}
			}
		}
		if len(result.Traces) >= limit || !after.After(req.Start) {
			break
		}
		until, width = after, width*4
	}
	slices.SortStableFunc(result.Traces, func(a, b TraceMatch) int {
		switch {
		case a.Trace.Start > b.Trace.Start:
			return -1
		case a.Trace.Start < b.Trace.Start:
			return 1
		}
		return 0
	})
	return result, nil
}

// FindTrace reads every span of a trace recorded from start to end. It reports
// whether the trace had more spans than one answer holds.
func FindTrace(ctx context.Context, projectId uuid.UUID, traceId string, start, end time.Time) (*Trace, bool, error) {
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	var found *Trace
	partial := false
	b := &traceBuilder{id: traceId}
	n := 0
	stats := &Stats{}
	err := telemetry.OtelSpanRepository.StreamTraceQL(ctx, shared.TraceQLSelect{ProjectId: projectId, After: start, Until: end, TraceIds: []string{traceId}}, func(row shared.TraceQLSpanRow) error {
		if _, ok := b.rows[row.SpanId]; !ok {
			if n >= maxTraceSpans {
				partial = true
				return errStop
			}
			n++
		}
		b.add(row)
		return stats.read(row)
	})
	if err != nil && !errors.Is(err, errStop) {
		return nil, false, storageFailed(ctx, err)
	}
	if len(b.rows) == 0 {
		return nil, false, nil
	}
	found, err = b.build()
	if err != nil {
		return nil, false, &Error{ErrorInternal, err}
	}
	return found, partial, nil
}
