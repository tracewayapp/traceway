package shared

import (
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
)

// The fields a TraceQL condition can be checked on in SQL.
const (
	TraceQLName      = "name"
	TraceQLService   = "service"
	TraceQLStatus    = "status"
	TraceQLKind      = "kind"
	TraceQLDuration  = "duration"
	TraceQLTraceId   = "trace_id"
	TraceQLSpanId    = "span_id"
	TraceQLAttribute = "attribute"
)

// TraceQLCondition compares one field of a span with a value: a string, or an
// int64 for status, kind, duration (nanoseconds) and numeric attributes. An
// attribute condition is always an equality, on the span's own attributes.
type TraceQLCondition struct {
	Field string
	Key   string
	Op    string
	Value any
}

// TraceQLPredicate is a condition on one span: a leaf, or all of And, or any of
// Or. The zero predicate is true.
type TraceQLPredicate struct {
	Leaf *TraceQLCondition
	And  []TraceQLPredicate
	Or   []TraceQLPredicate
}

func (p TraceQLPredicate) IsTrue() bool {
	return p.Leaf == nil && len(p.And) == 0 && len(p.Or) == 0
}

// TraceQLSelect is what a TraceQL query reads. Its spans are those recorded from
// After to Until that meet Where, and with WholeTraces every span of the traces
// that hold one, recorded within Margin of the range. With TraceIds it reads
// every span of those traces within Margin of the range instead.
//
// The query checks every span again, so Where may keep more spans than the query
// wants, never fewer. Rows come ordered by trace, or newest first with Newest.
type TraceQLSelect struct {
	ProjectId     uuid.UUID
	After         time.Time
	Until         time.Time
	Where         TraceQLPredicate
	TraceIds      []string
	WholeTraces   bool
	Margin        time.Duration
	Newest        bool
	Limit         int
	BeforeTraceID string
}

// TraceQLSpanRow is one stored version of a span. Version orders the versions of
// a retried span: the one with the longest duration, then the greatest Version,
// is the one every other read shows.
type TraceQLSpanRow struct {
	TraceId  string
	SpanId   string
	Duration int64
	Version  []byte
	Payload  []byte
}

// TraceQLDialect holds what differs between the backends. Every fragment uses ?
// placeholders.
type TraceQLDialect struct {
	Project func(uuid.UUID) any
	Time    func(time.Time) any
	// Attribute is a span attribute's stored text, with the key as its one
	// placeholder: '' or NULL when the span lacks it.
	Attribute string
	// IsArray tests whether stored attribute text holds an array.
	IsArray func(text string) string
	// Traces restricts the rows to the traces, as a predicate.
	Traces    func(project uuid.UUID, ids []string) (string, []any)
	StartNs   string
	Columns   string
	Version   string
	Settings  string
	ProjectEq string
}

var traceQLColumns = map[string]string{
	TraceQLName:     "name",
	TraceQLService:  "service_name",
	TraceQLStatus:   "status_code",
	TraceQLKind:     "span_kind",
	TraceQLDuration: "duration",
	TraceQLTraceId:  "trace_id",
	TraceQLSpanId:   "span_id",
}

var traceQLOps = map[string]bool{"=": true, "!=": true, "<": true, "<=": true, ">": true, ">=": true}

// Even a legal 16 KiB query can overflow a database parser's nesting limit.
// Dropping a subtree here only widens the read. Go evaluates the full filter.
const maxTraceQLPredicateDepth = 32

func (p TraceQLPredicate) sql(d TraceQLDialect, depth int) (string, []any) {
	if depth >= maxTraceQLPredicateDepth {
		return "1 = 1", nil
	}
	switch {
	case p.Leaf != nil:
		return p.Leaf.sql(d)
	case len(p.And) > 0:
		return joinTraceQL(p.And, " AND ", d, depth)
	case len(p.Or) > 0:
		return joinTraceQL(p.Or, " OR ", d, depth)
	}
	return "1 = 1", nil
}

func joinTraceQL(parts []TraceQLPredicate, sep string, d TraceQLDialect, depth int) (string, []any) {
	clauses := make([]string, 0, len(parts))
	var args []any
	for _, part := range parts {
		clause, partArgs := part.sql(d, depth+1)
		clauses = append(clauses, clause)
		args = append(args, partArgs...)
	}
	return "(" + strings.Join(clauses, sep) + ")", args
}

func (c TraceQLCondition) sql(d TraceQLDialect) (string, []any) {
	if !traceQLOps[c.Op] {
		return "1 = 1", nil
	}
	if c.Field == TraceQLAttribute {
		if c.Op != "=" {
			return "1 = 1", nil
		}
		value, ok := traceQLText(c.Value)
		if !ok {
			return "1 = 1", nil
		}
		// An array holds its values as JSON, so an element can match without the
		// whole text matching.
		if c.Value == int64(0) {
			// JSON preserves a negative floating-point zero, which equals int 0.
			return "(" + d.Attribute + " IN ('0', '-0') OR " + d.IsArray(d.Attribute) + ")", []any{c.Key, c.Key}
		}
		return "(" + d.Attribute + " = ? OR " + d.IsArray(d.Attribute) + ")", []any{c.Key, value, c.Key}
	}
	column, ok := traceQLColumns[c.Field]
	if !ok {
		return "1 = 1", nil
	}
	return column + " " + c.Op + " ?", []any{c.Value}
}

func traceQLText(value any) (string, bool) {
	switch v := value.(type) {
	case string:
		return v, true
	case int64:
		return strconv.FormatInt(v, 10), true
	}
	return "", false
}

func (s TraceQLSelect) rangeClause(d TraceQLDialect, from, to time.Time) (string, []any) {
	// recorded_at prunes partitions, but only the original timestamp is
	// precise enough at the edges on every store.
	return d.ProjectEq + " AND recorded_at >= ? AND recorded_at <= ? AND " + d.StartNs + " >= ? AND " + d.StartNs + " <= ?", []any{
		d.Project(s.ProjectId), d.Time(from.Truncate(time.Second)), d.Time(to.Truncate(time.Second).Add(time.Second)), from.UnixNano(), to.UnixNano(),
	}
}

// SQL is the query that reads the selected spans, with dialect.Columns.
func (s TraceQLSelect) SQL(d TraceQLDialect) (string, []any) {
	where, args := s.rangeClause(d, s.After.Add(-s.Margin), s.Until.Add(s.Margin))
	if len(s.TraceIds) > 0 {
		traces, traceArgs := d.Traces(s.ProjectId, s.TraceIds)
		where += " AND " + traces
		args = append(args, traceArgs...)
	} else if s.WholeTraces || s.Margin > 0 {
		inner, innerArgs := s.matchingSQL(d)
		where += " AND trace_id IN (SELECT trace_id FROM " + SpansTable + " WHERE " + inner + ")"
		args = append(args, innerArgs...)
	}
	var query string
	if len(s.TraceIds) > 0 || s.WholeTraces {
		query = "SELECT " + d.Columns + " FROM " + SpansTable + " WHERE " + where
	} else {
		// Choose the same retry as the whole-trace plan, including versions
		// that moved outside the bucket range but still fall within Margin.
		pred, predArgs := s.Where.sql(d, 0)
		query = "SELECT " + d.Columns + " FROM (SELECT " + d.Columns + ", start_time_unix_nano, (" + pred + ") AS matches_span, " +
			"row_number() OVER (PARTITION BY trace_id, span_id ORDER BY duration DESC, " + d.Version + " DESC) AS retry_rank " +
			"FROM " + SpansTable + " WHERE " + where + ") AS versions WHERE retry_rank = 1 AND matches_span"
		args = append(predArgs, args...)
		if s.Margin > 0 {
			query += " AND " + d.StartNs + " BETWEEN ? AND ?"
			args = append(args, s.After.UnixNano(), s.Until.UnixNano())
		}
	}
	if s.Newest {
		query += " ORDER BY " + d.StartNs + " DESC"
	} else if len(s.TraceIds) == 1 {
		// FindTrace may stop at the first new span past the cap. Keep every
		// version of an admitted span together even when its start changed.
		query += " ORDER BY span_id"
	} else {
		query += " ORDER BY trace_id"
	}
	if s.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(s.Limit)
	}
	return query + d.Settings, args
}

func (s TraceQLSelect) matchingSQL(d TraceQLDialect) (string, []any) {
	where, args := s.rangeClause(d, s.After, s.Until)
	if !s.Where.IsTrue() {
		pred, predArgs := s.Where.sql(d, 0)
		where += " AND " + pred
		args = append(args, predArgs...)
	}
	return where, args
}

// Page on immutable trace IDs. A late span can change the latest timestamp
// of a trace between reads, but cannot move that trace across this cursor.
func (s TraceQLSelect) TraceIdsSQL(d TraceQLDialect) (string, []any) {
	where, args := s.matchingSQL(d)
	if s.BeforeTraceID != "" {
		where += " AND trace_id < ?"
		args = append(args, s.BeforeTraceID)
	}
	query := "SELECT DISTINCT trace_id FROM " + SpansTable + " WHERE " + where + " ORDER BY trace_id DESC"
	if s.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(s.Limit)
	}
	return query + d.Settings, args
}
