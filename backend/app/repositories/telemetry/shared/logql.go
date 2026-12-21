package shared

import (
	"errors"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
)

// LogQLField is a label a LogQL query can filter or group on in SQL.
type LogQLField struct {
	// Kind is LogQLService (the service_name label), LogQLLevel (detected_level,
	// whose values are LogLevel* names) or LogQLAttribute.
	Kind string
	// Key is the attribute an attribute field reads: the first of the resource,
	// log and scope attributes that holds a non-empty value. It is alphanumeric.
	Key string
}

const (
	LogQLService   = "service"
	LogQLLevel     = "level"
	LogQLAttribute = "attribute"
)

// LogQLCondition keeps the lines whose field is one of Values, or with Negate
// none of them. An empty value is the field's absence.
type LogQLCondition struct {
	Field  LogQLField
	Values []string
	Negate bool
}

// LogQLFilter is what a LogQL query hands to SQL: the project, a time range open
// at After and closed at Until, and conditions every line it reads must meet.
// The query still checks each line itself, so the filter may keep more lines than
// the query wants, never fewer.
type LogQLFilter struct {
	ProjectId  uuid.UUID
	After      time.Time
	Until      time.Time
	Conditions []LogQLCondition
	// Alternatives are ORed selector groups for index stats.
	Alternatives [][]LogQLCondition
	// LineContains and LineExcludes are case-sensitive substrings of the body.
	LineContains []string
	LineExcludes []string
}

type LogQLOrder int

const (
	LogQLUnordered LogQLOrder = iota
	LogQLAscending
	LogQLDescending
)

type LogQLSelect struct {
	LogQLFilter
	Order LogQLOrder
	// Limit stops the read after that many lines; zero reads them all.
	Limit int
}

// LogQLCount counts lines and their bytes per bucket of BucketNs nanoseconds:
// bucket k holds the lines after Origin + (k-1)*BucketNs up to Origin +
// k*BucketNs. GroupBy splits each bucket by the fields' values.
type LogQLCount struct {
	LogQLFilter
	InputLimit    int
	MaxGroupBytes int
	Origin        time.Time
	BucketNs      int64
	GroupBy       []LogQLField
	Limit         int
}

type LogQLCountRow struct {
	Bucket int64
	Values []string
	Count  int64
	Bytes  int64
}

// LogQLServiceValues are the service_name values a condition matches in the
// column: the label of a line without a service is unknown_service.
func LogQLServiceValues(values []string) []string {
	out := make([]string, 0, len(values)+1)
	for _, v := range values {
		switch v {
		case "":
		case LogQLUnknownService:
			out = append(out, "", v)
		default:
			out = append(out, v)
		}
	}
	return out
}

const LogQLUnknownService = "unknown_service"

// LogQLLevelCodes are the LogLevel* codes of the detected_level names.
func LogQLLevelCodes(names []string) []int {
	var codes []int
	for _, name := range names {
		for code, n := range LogQLLevelNames {
			if n == name {
				codes = append(codes, code)
			}
		}
	}
	return codes
}

// LogQLLevelNames are the detected_level values, indexed by LogLevel*. Grafana
// colours lines by them; it knows critical, not fatal.
var LogQLLevelNames = [...]string{
	LogLevelUnknown: "unknown",
	LogLevelTrace:   "trace",
	LogLevelDebug:   "debug",
	LogLevelInfo:    "info",
	LogLevelWarn:    "warn",
	LogLevelError:   "error",
	LogLevelFatal:   "critical",
}

// LogQLWhere adds label and line predicates to the backend's time and project bounds.
func (f LogQLFilter) LogQLWhere(clauses []string, args []any, field func(LogQLField) string, position string) (string, []any) {
	conditions := func(conditions []LogQLCondition) string {
		var terms []string
		for _, c := range conditions {
			expr, values := field(c.Field), logqlConditionValues(c)
			if len(values) == 0 {
				if !c.Negate {
					terms = append(terms, "1 = 0")
				}
				continue
			}
			op := " IN ("
			if c.Negate {
				op = " NOT IN ("
			}
			terms = append(terms, expr+op+strings.Repeat("?, ", len(values)-1)+"?)")
			args = append(args, values...)
		}
		if len(terms) == 0 {
			return "1 = 1"
		}
		return strings.Join(terms, " AND ")
	}
	if len(f.Conditions) > 0 {
		clauses = append(clauses, conditions(f.Conditions))
	}
	if len(f.Alternatives) > 0 {
		var selectors []string
		for _, group := range f.Alternatives {
			selectors = append(selectors, conditions(group))
		}
		clauses = append(clauses, "("+strings.Join(selectors, " OR ")+")")
	}
	for _, s := range f.LineContains {
		clauses = append(clauses, position+" > 0")
		args = append(args, s)
	}
	for _, s := range f.LineExcludes {
		clauses = append(clauses, position+" = 0")
		args = append(args, s)
	}
	return strings.Join(clauses, " AND "), args
}

func logqlConditionValues(c LogQLCondition) []any {
	var values []any
	switch c.Field.Kind {
	case LogQLService:
		for _, v := range LogQLServiceValues(c.Values) {
			values = append(values, v)
		}
	case LogQLLevel:
		for _, code := range LogQLLevelCodes(c.Values) {
			values = append(values, code)
		}
	default:
		for _, v := range c.Values {
			values = append(values, v)
		}
	}
	return values
}

// Group on at most one byte (or character) beyond the allowed width.
// ReadRows rejects that marker so truncated keys never reach a result.
const maxSQLLabelBytes = 256

// Limit matching lines before grouping as well as groups after it. Callers
// request one extra line and reject the count if it crosses their budget.
func (q LogQLCount) SQL(where, bucket, size string, expr func(LogQLField) string) string {
	keys := []string{"bucket"}
	fields := []string{bucket + " AS bucket", size + " AS line_bytes"}
	for i, f := range q.GroupBy {
		key := "g" + strconv.Itoa(i)
		keys = append(keys, key)
		value := expr(f)
		if q.MaxGroupBytes > 0 && f.Kind != LogQLLevel {
			// SQLite returns NULL for substr of an empty BLOB.
			value = "coalesce(substr(" + value + ", 1, " + strconv.Itoa(maxSQLLabelBytes+1) + "), '')"
		}
		fields = append(fields, value+" AS "+key)
	}
	input := "SELECT " + strings.Join(fields, ", ") + " FROM log_records WHERE " + where
	if q.InputLimit > 0 {
		input += " LIMIT " + strconv.Itoa(q.InputLimit)
	}
	group := strings.Join(keys, ", ")
	query := "SELECT " + group + ", CAST(count(*) AS BIGINT), CAST(sum(line_bytes) AS BIGINT)" +
		" FROM (" + input + ") AS matched GROUP BY " + group
	if q.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(q.Limit)
	}
	return query
}

// SQL selects only the columns the pipeline sees.
func (sel LogQLSelect) SQL(where string) string {
	query := `SELECT timestamp,trace_id,span_id,severity_text,severity_number,service_name,body,
  resource_attributes,scope_name,scope_attributes,log_attributes
  FROM log_records WHERE ` + where
	switch sel.Order {
	case LogQLAscending:
		query += " ORDER BY timestamp, id"
	case LogQLDescending:
		query += " ORDER BY timestamp DESC, id DESC"
	}
	if sel.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(sel.Limit)
	}
	return query
}

type countRows interface {
	Next() bool
	Scan(...any) error
	Err() error
}

var ErrLogQLGroupBytes = errors.New("LogQL group values exceed the memory budget")

func (q LogQLCount) ReadRows(rows countRows) ([]LogQLCountRow, error) {
	remaining := q.MaxGroupBytes
	var out []LogQLCountRow
	for rows.Next() {
		row := LogQLCountRow{Values: make([]string, len(q.GroupBy))}
		dest := []any{&row.Bucket}
		for i := range row.Values {
			dest = append(dest, &row.Values[i])
		}
		dest = append(dest, &row.Count, &row.Bytes)
		if err := rows.Scan(dest...); err != nil {
			return nil, err
		}
		if q.MaxGroupBytes > 0 {
			for _, value := range row.Values {
				if len(value) > maxSQLLabelBytes {
					return nil, ErrLogQLGroupBytes
				}
				remaining -= len(value) + 16
			}
			if remaining < 0 {
				return nil, ErrLogQLGroupBytes
			}
		}
		out = append(out, row)
	}
	return out, rows.Err()
}
