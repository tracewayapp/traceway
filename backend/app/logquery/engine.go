// Package logquery evaluates LogQL, Grafana Loki's query language, over
// Traceway's logs. A log query is parsed and run here; a metric query has its
// range aggregations (count_over_time and the like) evaluated over the logs and
// everything around them, which is PromQL, evaluated by the Prometheus engine.
package logquery

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

const (
	QueryTimeout = 30 * time.Second
	// MaxQueryLength bounds the text of a query, as in promquery.
	MaxQueryLength = 16 << 10
	// MaxRange is Loki's default max_query_length.
	MaxRange = 721 * time.Hour
	// MaxPointsPerSeries is Loki's bound on (end - start) / step.
	MaxPointsPerSeries = 11_000
	DefaultLimit       = 100
	// MaxLimit is Loki's default max_entries_limit_per_query.
	MaxLimit = 5_000
)

// Variables so that tests can lower them.
var (
	// maxLinesRead bounds the log lines one query reads from storage.
	maxLinesRead = 5_000_000
	// maxSeries bounds the series a range aggregation produces before the query
	// around it aggregates them.
	maxSeries = 50_000
	// Fall back to streaming when SQL would materialize too many rows.
	maxCountCells = 100_000
	// maxPoints bounds the samples all range aggregations of a query produce, as
	// the engine bounds what it evaluates.
	maxPoints = engineMaxSamples
	// A line limit alone does not bound the memory held by formatted results.
	maxResultBytes = 32 << 20
	// countInSQL lets a sum of counted lines be counted by the database.
	countInSQL = true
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
		return &Error{ErrorTimeout, fmt.Errorf("the query timed out after %s; shorten the range or narrow the stream selector", QueryTimeout)}
	case ctx.Err() != nil, errors.Is(err, context.Canceled):
		return &Error{ErrorCanceled, errors.New("the request was canceled")}
	}
	return &Error{ErrorInternal, err}
}

// Query is a parsed LogQL query: a log query or a metric query.
type Query struct {
	Log    *LogExpr
	Metric *MetricQuery
}

// Parse parses a query and tells a log query from a metric query.
func Parse(query string) (*Query, error) {
	return parseQuery(query, false)
}

func parseQuery(query string, dashboard bool) (*Query, error) {
	if len(query) > MaxQueryLength {
		return nil, badData(fmt.Errorf("the query is %d bytes long; a query may be at most %d", len(query), MaxQueryLength))
	}
	tokens, err := lex(query)
	if err != nil {
		return nil, badData(err)
	}
	first := 0
	for tokens[first].is("(") {
		first++
	}
	if tokens[first].is("{") {
		expr, err := parseLogTokens(tokens)
		if err != nil {
			return nil, badData(err)
		}
		return &Query{Log: expr}, nil
	}
	metric, err := parseMetric(query, tokens, dashboard)
	if err != nil {
		return nil, badData(err)
	}
	return &Query{Metric: metric}, nil
}

type Stats struct {
	LinesRead int64
	BytesRead int64
	Duration  time.Duration
}

func (s *Stats) read(r *models.LogRecord) error {
	return s.add(1, int64(len(r.Body)))
}

func (s *Stats) add(lines, bytes int64) error {
	s.LinesRead += lines
	s.BytesRead += bytes
	if s.LinesRead > int64(maxLinesRead) {
		return execution("the query would read more than %d log lines; shorten the range or narrow the stream selector", maxLinesRead)
	}
	return nil
}

type resultBudget int

// Charge JSON escapes before keeping a line. Count repeated stream labels
// each time, reserving space for the timestamp, wrappers and label maps.
func (b *resultBudget) charge(line string, l *lineLabels) error {
	*b -= 256 + textCost(line)
	for name, e := range l.m {
		*b -= 64 + textCost(name) + textCost(e.value)
	}
	if *b < 0 {
		return execution("the log result exceeds the %d MiB response budget; reduce the limit, shorten the range or return fewer labels", maxResultBytes>>20)
	}
	return nil
}

func textCost(s string) resultBudget {
	n := len(s)
	for _, r := range s {
		switch {
		case r == '"' || r == '\\':
			n++
		case r < ' ', r == '<', r == '>', r == '&', r == '\u2028', r == '\u2029', r == '\ufffd':
			n += 5
		}
	}
	return resultBudget(n)
}

type LogsRequest struct {
	Interval  time.Duration
	ProjectId uuid.UUID
	Expr      *LogExpr
	// Start is inclusive and End exclusive, as in Loki.
	Start, End time.Time
	Limit      int
	Forward    bool
}

// Entry is one line of a log query's result with its labels by kind.
type Entry struct {
	Time   time.Time
	Line   string
	Stream labels.Labels
	Meta   labels.Labels
	Parsed labels.Labels
}

type LogsResult struct {
	// Entries are in the order asked for: newest first unless Forward.
	Entries []Entry
	Stats   Stats
}

// The first window a log query reads; each next one is four times as long, so a
// query whose lines are recent reads little and an old one takes few reads.
const firstLogWindow = 5 * time.Minute

// RunLogs evaluates a log query: the first Limit lines from the end of the range
// backwards (or from its start forwards) that pass the pipeline.
func RunLogs(ctx context.Context, req LogsRequest) (*LogsResult, error) {
	started := time.Now()
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	if req.Limit <= 0 {
		req.Limit = DefaultLimit
	}
	p := planFor(req.Expr)
	if err := p.checkBodySearch(req.End.Sub(req.Start)); err != nil {
		return nil, err
	}
	budget := resultBudget(maxResultBytes)
	res := &LogsResult{}
	window := firstLogWindow
	lo, hi := req.Start, req.End
	for len(res.Entries) < req.Limit {
		if req.Forward {
			if lo.Compare(req.End) >= 0 {
				break
			}
			hi = minTime(lo.Add(window), req.End)
		} else {
			if hi.Compare(req.Start) <= 0 {
				break
			}
			lo = maxTime(hi.Add(-window), req.Start)
		}
		sel := shared.LogQLSelect{LogQLFilter: p.filter(), Order: shared.LogQLDescending}
		if req.Forward {
			sel.Order = shared.LogQLAscending
		}
		sel.ProjectId = req.ProjectId
		sel.After, sel.Until = lo.Add(-time.Nanosecond), hi.Add(-time.Nanosecond)
		if p.exact && req.Interval == 0 {
			sel.Limit = req.Limit - len(res.Entries)
		}
		errDone := errors.New("done")
		err := telemetry.LogRecordRepository.StreamLogQL(ctx, sel, func(r *models.LogRecord) error {
			if err := res.Stats.read(r); err != nil {
				return err
			}
			if n := len(res.Entries); req.Interval > 0 && n > 0 && r.Timestamp.Sub(res.Entries[n-1].Time).Abs() < req.Interval {
				return nil
			}
			l := recordLabels(r)
			if !l.matches(req.Expr.Matchers) {
				return nil
			}
			line, keep := req.Expr.process(r.Timestamp, r.Body, l)
			if !keep {
				return nil
			}
			if err := budget.charge(line, l); err != nil {
				return err
			}
			res.Entries = append(res.Entries, Entry{Time: r.Timestamp, Line: line, Stream: l.ofCategory(catStream), Meta: l.ofCategory(catMeta), Parsed: l.ofCategory(catParsed)})
			if len(res.Entries) >= req.Limit {
				return errDone
			}
			return nil
		})
		if err != nil && err != errDone {
			return nil, storageFailed(ctx, err)
		}
		if req.Forward {
			lo = hi
		} else {
			hi = lo
		}
		window *= 4
	}
	if err := ctx.Err(); err != nil {
		return nil, storageFailed(ctx, err)
	}
	res.Stats.Duration = time.Since(started)
	return res, nil
}

func minTime(a, b time.Time) time.Time {
	if a.Before(b) {
		return a
	}
	return b
}

func maxTime(a, b time.Time) time.Time {
	if a.After(b) {
		return a
	}
	return b
}
