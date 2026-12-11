package shared

import (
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
	Origin   time.Time
	BucketNs int64
	GroupBy  []LogQLField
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
