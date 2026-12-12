package logquery

import (
	"maps"
	"slices"
	"strconv"
	"strings"

	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// A log line's labels come in Loki's three kinds. Stream labels identify where a
// line comes from (the service and its OpenTelemetry resource), structured
// metadata describes the line itself (its level, trace, scope and attributes),
// and parsed labels are what the pipeline extracted or set.
type category uint8

const (
	catStream category = iota
	catMeta
	catParsed
)

const (
	LabelServiceName   = "service_name"
	LabelDetectedLevel = "detected_level"
	LabelError         = "__error__"
	LabelErrorDetails  = "__error_details__"
)

// The __error__ values Loki uses, which queries filter on.
const (
	errJSON        = "JSONParserErr"
	errLogfmt      = "LogfmtParserErr"
	errLabelFilter = "LabelFilterErr"
	errTemplate    = "TemplateFormatErr"
	errSample      = "SampleExtractionErr"
)

// escapeLabel turns an OpenTelemetry attribute name into a label name: every
// character a LogQL label cannot hold becomes an underscore, as Loki does on
// OTLP ingest, so service.name is service_name.
func escapeLabel(name string) string {
	ok := name != ""
	for i := 0; i < len(name) && ok; i++ {
		c := name[i]
		ok = c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' && i > 0
	}
	if ok {
		return name
	}
	var b strings.Builder
	b.Grow(len(name))
	for i := 0; i < len(name); i++ {
		c := name[i]
		if c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' && i > 0 {
			b.WriteByte(c)
		} else {
			b.WriteByte('_')
		}
	}
	if b.Len() == 0 {
		return "_"
	}
	return b.String()
}

type entry struct {
	value string
	cat   category
}

// lineLabels holds one line's labels while its pipeline runs.
type lineLabels struct {
	m map[string]entry
}

func recordLabels(r *models.LogRecord) *lineLabels {
	l := &lineLabels{m: make(map[string]entry, 8+len(r.ResourceAttributes)+len(r.LogAttributes)+len(r.ScopeAttributes))}
	service := r.ServiceName
	if service == "" {
		service = shared.LogQLUnknownService
	}
	l.m[LabelServiceName] = entry{service, catStream}
	// The record's own fields come before any attribute, so an attribute named
	// detected.level cannot replace the level SQL filters on.
	l.add(LabelDetectedLevel, shared.LogQLLevelNames[shared.LogLevelOf(r.SeverityText, r.SeverityNumber)], catMeta)
	l.add("severity_text", r.SeverityText, catMeta)
	if r.SeverityNumber > 0 {
		l.add("severity_number", strconv.Itoa(int(r.SeverityNumber)), catMeta)
	}
	l.add("trace_id", r.TraceId, catMeta)
	l.add("span_id", r.SpanId, catMeta)
	l.add("scope_name", r.ScopeName, catMeta)
	l.addAttributes(r.ResourceAttributes, catStream)
	l.addAttributes(r.LogAttributes, catMeta)
	l.addAttributes(r.ScopeAttributes, catMeta)
	return l
}

// add sets a label unless one of that name came first or the value is empty,
// which in Loki, as in Prometheus, is the same as no label.
func (l *lineLabels) add(name, value string, cat category) {
	if value == "" {
		return
	}
	if _, exists := l.m[name]; !exists {
		l.m[name] = entry{value, cat}
	}
}

// addAttributes adds a map's attributes in key order, so that of two keys that
// escape to the same label name the same one always wins.
func (l *lineLabels) addAttributes(attrs map[string]string, cat category) {
	if len(attrs) == 0 {
		return
	}
	for _, k := range slices.Sorted(maps.Keys(attrs)) {
		name := escapeLabel(k)
		if reservedLabel(name) {
			name += "_extracted"
		}
		l.add(name, attrs[k], cat)
	}
}

func (l *lineLabels) get(name string) string { return l.m[name].value }

func (l *lineLabels) has(name string) bool {
	_, ok := l.m[name]
	return ok
}

func (l *lineLabels) set(name, value string, cat category) {
	if value == "" {
		delete(l.m, name)
		return
	}
	if e, ok := l.m[name]; ok {
		cat = e.cat
	}
	l.m[name] = entry{value, cat}
}

func reservedLabel(name string) bool {
	return name == LabelError || name == LabelErrorDetails || name == "__name__"
}

// setParsed sets a label a parser extracted. One that would overwrite a stream
// label or structured metadata is named with _extracted instead, as in Loki.
func (l *lineLabels) setParsed(name, value string) {
	if reservedLabel(name) {
		name += "_extracted"
	}
	for e, ok := l.m[name]; ok && e.cat != catParsed; e, ok = l.m[name] {
		name += "_extracted"
	}
	l.set(name, value, catParsed)
}

func (l *lineLabels) del(name string) { delete(l.m, name) }

func (l *lineLabels) hasErr() bool { return l.has(LabelError) }

// setErr records the first error of a line, as Loki keeps it.
func (l *lineLabels) setErr(kind, details string) {
	if l.hasErr() {
		return
	}
	l.m[LabelError] = entry{kind, catParsed}
	if details != "" {
		l.m[LabelErrorDetails] = entry{details, catParsed}
	}
}

func (l *lineLabels) values() map[string]string {
	out := make(map[string]string, len(l.m))
	for k, e := range l.m {
		out[k] = e.value
	}
	return out
}

// labelsOf returns the labels keep selects, sorted.
func (l *lineLabels) labelsOf(keep func(name string, e entry) bool) labels.Labels {
	b := labels.NewScratchBuilder(len(l.m))
	for k, e := range l.m {
		if keep(k, e) {
			b.Add(k, e.value)
		}
	}
	b.Sort()
	return b.Labels()
}

func (l *lineLabels) ofCategory(cat category) labels.Labels {
	return l.labelsOf(func(_ string, e entry) bool { return e.cat == cat })
}

func (l *lineLabels) matches(matchers []*labels.Matcher) bool {
	for _, m := range matchers {
		if !m.Matches(l.get(m.Name)) {
			return false
		}
	}
	return true
}
