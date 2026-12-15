// Package tracequery evaluates TraceQL metrics queries for dashboard widgets over
// Traceway's spans. Tempo is AGPL, so the parser and evaluator are Traceway's
// own. SQL narrows what is read to the traces that can match; every span is then
// checked here, against the stored OTLP payload.
package tracequery

import (
	"context"
	"errors"
	"fmt"
	"math"
	"time"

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
	// traceMargin is how far around the searched range a matching trace's other
	// spans are read: the bound every read of a trace keeps.
	traceMargin = 24 * time.Hour
)

// Variables so that tests can lower them.
var (
	// maxSpansRead bounds the stored spans one query reads.
	maxSpansRead = 5_000_000
	// maxTraceSpans bounds the spans returned for one trace.
	maxTraceSpans = 100_000
	// maxSeries bounds the series of a metrics query.
	maxSeries           = 10_000
	maxTraceBytes int64 = 64 << 20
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

// streamTraces reads the selected spans and hands them to fn a trace at a time.
func streamTraces(ctx context.Context, sel shared.TraceQLSelect, filters map[string]string, fn func(*Trace) error) error {
	var b *traceBuilder
	var spansRead int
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
		return fn(t)
	}
	err := telemetry.OtelSpanRepository.StreamTraceQL(ctx, sel, func(row shared.TraceQLSpanRow) error {
		spansRead++
		if spansRead > maxSpansRead {
			return execution("the query read more than %d spans; shorten the range or add span filters", maxSpansRead)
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
	if err != nil {
		return storageFailed(ctx, err)
	}
	return nil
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
