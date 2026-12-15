// Package tracequery evaluates TraceQL, Grafana Tempo's query language, over
// Traceway's spans. Tempo is AGPL, so the parser and evaluator are Traceway's
// own. SQL narrows what is read to the traces that can match; every span is then
// checked here, against the stored OTLP payload.
package tracequery

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"math"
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
	// maxSliceTraces is the page size for candidate IDs within a time slice.
	maxSliceTraces       = 1000
	maxTraceBytes  int64 = 64 << 20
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
func streamTraces(ctx context.Context, sel shared.TraceQLSelect, stats *Stats, filters map[string]string, fn func(*Trace) error) error {
	var b *traceBuilder
	flush := func() error {
		if b == nil {
			return nil
		}
		t, err := b.build(ctx, filters)
		if err != nil {
			return err
		}
		b = nil
		if len(t.Spans) == 0 {
			return nil
		}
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
		if len(b.rows) > maxTraceSpans || b.bytes > maxTraceBytes {
			return execution("a trace exceeds the query limit of %d spans or %d bytes", maxTraceSpans, maxTraceBytes)
		}
		return ctx.Err()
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

func validateRange(start, end time.Time) error {
	if end.Before(start) {
		return badData(errors.New("the end must not be before the start"))
	}
	if end.Sub(start) > MaxRange {
		return badData(fmt.Errorf("the range is longer than the %s a query may read", MaxRange))
	}
	// Metrics may read one full step before start. Whole traces need the
	// margin on both sides. Keep all storage bounds representable as UnixNano.
	if start.Before(time.Unix(0, math.MinInt64).Add(MaxRange+traceMargin)) || end.After(time.Unix(0, math.MaxInt64).Add(-traceMargin)) {
		return badData(errors.New("the time range is outside the supported nanosecond timestamps"))
	}
	return nil
}

// Search finds the traces that match a query, those that ran last first.
func Search(ctx context.Context, req SearchRequest) (*SearchResult, error) {
	if err := validateRange(req.Start, req.End); err != nil {
		return nil, err
	}
	if req.Query.Metrics != nil {
		return nil, badData(errors.New("a metrics query is answered by the metrics API, not by a search"))
	}
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	limit := req.Limit
	if limit <= 0 {
		limit = DefaultLimit
	}
	limit = min(limit, MaxLimit)
	result := &SearchResult{}
	predicate := req.Query.predicate()
	seen := map[string]bool{}
	newer := func(a, b TraceMatch) int {
		if c := cmp.Compare(b.Trace.Start, a.Trace.Start); c != 0 {
			return c
		}
		return cmp.Compare(a.Trace.ID, b.Trace.ID)
	}
	var retained int64
	until, width := req.End, firstSearchSlice
	for !until.Before(req.Start) {
		after := until.Add(-width)
		if after.Before(req.Start) {
			after = req.Start
		}
		sel := shared.TraceQLSelect{ProjectId: req.ProjectId, After: after, Until: until, Where: predicate, Limit: maxSliceTraces}
		for {
			ids, err := telemetry.OtelSpanRepository.TraceQLTraceIds(ctx, sel)
			if err != nil {
				return nil, storageFailed(ctx, err)
			}
			if len(ids) == 0 {
				break
			}
			sel.BeforeTraceID = ids[len(ids)-1]
			for batch := range slices.Chunk(ids, traceBatch) {
				fresh := batch[:0]
				for _, id := range batch {
					if !seen[id] {
						seen[id] = true
						fresh = append(fresh, id)
					}
				}
				if len(fresh) == 0 {
					continue
				}
				// Use the same context window whichever slice first found this trace.
				read := shared.TraceQLSelect{ProjectId: req.ProjectId, After: req.Start, Until: req.End, TraceIds: fresh, Margin: traceMargin}
				err := streamTraces(ctx, read, &result.Stats, req.Query.filters, func(t *Trace) error {
					match := TraceMatch{Trace: t}
					i, _ := slices.BinarySearchFunc(result.Traces, match, newer)
					if i >= limit {
						return nil
					}
					match.Spansets = req.Query.Pipeline.eval(ctx, []Spanset{{Spans: t.Spans}})
					if err := ctx.Err(); err != nil {
						return err
					}
					if !inRange(match.Spansets, req.Start.UnixNano(), req.End.UnixNano()) {
						return nil
					}
					if len(result.Traces) == limit {
						retained -= result.Traces[limit-1].Trace.payloadSize
						result.Traces = result.Traces[:limit-1]
					}
					retained += t.payloadSize
					if retained > maxTraceBytes {
						return execution("the search retained more than %d bytes of trace data; lower the trace limit", maxTraceBytes)
					}
					result.Traces = slices.Insert(result.Traces, i, match)
					return nil
				})
				if err != nil {
					return nil, err
				}
			}
			// Every matching trace starts at or before its matching span.
			// Keep ties for the trace ID tiebreaker.
			if len(result.Traces) == limit {
				cutoff := time.Unix(0, int64(result.Traces[limit-1].Trace.Start)).UTC()
				if cutoff.After(sel.After) {
					sel.After = cutoff
				}
			}
			if len(ids) < sel.Limit {
				break
			}
		}
		if !after.After(req.Start) || len(result.Traces) == limit && int64(result.Traces[limit-1].Trace.Start) >= after.UnixNano() {
			break
		}
		until, width = after.Add(-time.Nanosecond), width*4
	}
	return result, nil
}

// FindTrace reads every span of a trace recorded from start to end. It reports
// whether the trace had more spans than one answer holds.
func FindTrace(ctx context.Context, projectId uuid.UUID, traceId string, start, end time.Time) (*Trace, bool, error) {
	if err := validateRange(start, end); err != nil {
		return nil, false, err
	}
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
		if b.bytes > maxTraceBytes {
			return execution("the trace is larger than %d bytes", maxTraceBytes)
		}
		return stats.read(row)
	})
	if err != nil && !errors.Is(err, errStop) {
		return nil, false, storageFailed(ctx, err)
	}
	if len(b.rows) == 0 {
		return nil, false, nil
	}
	found, err = b.build(ctx, nil)
	if err != nil {
		return nil, false, storageFailed(ctx, err)
	}
	return found, partial, nil
}

func inRange(sets []Spanset, start, end int64) bool {
	for _, set := range sets {
		for _, s := range set.Spans {
			if ts := int64(s.Start()); ts >= start && ts <= end {
				return true
			}
		}
	}
	return false
}
