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
	ProjectId   uuid.UUID
	After       time.Time
	Until       time.Time
	Where       TraceQLPredicate
	TraceIds    []string
	WholeTraces bool
	Margin      time.Duration
	Newest      bool
	Limit       int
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

func (p TraceQLPredicate) sql(d TraceQLDialect) (string, []any) {
	switch {
	case p.Leaf != nil:
		return p.Leaf.sql(d)
	case len(p.And) > 0:
		return joinTraceQL(p.And, " AND ", d)
	case len(p.Or) > 0:
		return joinTraceQL(p.Or, " OR ", d)
	}
	return "1 = 1", nil
}

func joinTraceQL(parts []TraceQLPredicate, sep string, d TraceQLDialect) (string, []any) {
	clauses := make([]string, 0, len(parts))
	var args []any
	for _, part := range parts {
		clause, partArgs := part.sql(d)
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
	// recorded_at is held to the second on ClickHouse; the query checks the
	// span's own start.
	return d.ProjectEq + " AND recorded_at >= ? AND recorded_at <= ?", []any{d.Project(s.ProjectId), d.Time(from.Truncate(time.Second)), d.Time(to)}
}

// SQL is the query that reads the selected spans, with dialect.Columns.
func (s TraceQLSelect) SQL(d TraceQLDialect) (string, []any) {
	query := "SELECT " + d.Columns + " FROM " + SpansTable + " WHERE "
	var args []any
	switch {
	case len(s.TraceIds) > 0 || s.WholeTraces:
		where, whereArgs := s.rangeClause(d, s.After.Add(-s.Margin), s.Until.Add(s.Margin))
		query += where
		args = whereArgs
		if len(s.TraceIds) > 0 {
			traces, traceArgs := d.Traces(s.ProjectId, s.TraceIds)
			query += " AND " + traces
			args = append(args, traceArgs...)
		} else {
			inner, innerArgs := s.matchingSQL(d)
			query += " AND trace_id IN (SELECT trace_id FROM " + SpansTable + " WHERE " + inner + ")"
			args = append(args, innerArgs...)
		}
	default:
		where, whereArgs := s.matchingSQL(d)
		query += where
		args = whereArgs
	}
	if s.Newest {
		query += " ORDER BY " + d.StartNs + " DESC"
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
		pred, predArgs := s.Where.sql(d)
		where += " AND " + pred
		args = append(args, predArgs...)
	}
	return where, args
}

// TraceIdsSQL is the query that finds the traces holding a selected span, those
// with the latest span first, at most s.Limit of them.
func (s TraceQLSelect) TraceIdsSQL(d TraceQLDialect) (string, []any) {
	where, args := s.matchingSQL(d)
	query := "SELECT trace_id FROM " + SpansTable + " WHERE " + where + " GROUP BY trace_id ORDER BY max(" + d.StartNs + ") DESC"
	if s.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(s.Limit)
	}
	return query + d.Settings, args
}
