package shared

import (
	"cmp"
	"context"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
)

// TraceListQuery is one page of the traces that pass through a set of projects.
type TraceListQuery struct {
	ProjectIds []uuid.UUID
	From, To   time.Time
	// AcrossProjects keeps the traces with spans in at least two of the projects, Through those with a span in that one.
	AcrossProjects           bool
	Through                  *uuid.UUID
	Search, Service, TraceId string
	Failed                   *bool
	MinDuration, MaxDuration time.Duration
	SlowestFirst             bool
	Page, PageSize           int
}

// TracePart is the time one service spent in a trace.
type TracePart struct {
	ProjectId   uuid.UUID `json:"projectId"`
	ServiceName string    `json:"serviceName"`
	// StartMs and EndMs count from the start of the trace.
	StartMs float64 `json:"startMs"`
	EndMs   float64 `json:"endMs"`
	Spans   int64   `json:"spans"`
	Errors  int64   `json:"errors"`

	startNs, endNs int64
}

type TraceError struct {
	ProjectId   uuid.UUID `json:"projectId"`
	ServiceName string    `json:"serviceName"`
	Message     string    `json:"message"`
}

type TraceListItem struct {
	TraceId    string      `json:"traceId"`
	StartedAt  time.Time   `json:"startedAt"`
	DurationMs float64     `json:"durationMs"`
	Name       string      `json:"name"`
	ProjectId  uuid.UUID   `json:"projectId"`
	Spans      int64       `json:"spans"`
	Error      *TraceError `json:"error"`
	Parts      []TracePart `json:"parts"`
}

func traceEnd(dialect OtelSearchDialect) string {
	return strings.ReplaceAll(dialect.StartOrder, "start_time_unix_nano", "end_time_unix_nano")
}

func nanosToMs(nanos int64) float64 { return float64(nanos) / float64(time.Millisecond) }

// LoadTraceList finds the traces of a page by grouping every span in the range, then reads what each row shows for
// those traces only.
func LoadTraceList(ctx context.Context, run SpanStatQuery, query TraceListQuery, dialect OtelSearchDialect) ([]TraceListItem, int64, error) {
	items := []TraceListItem{}
	if len(query.ProjectIds) == 0 {
		return items, 0, nil
	}
	var traceIds []string
	if query.TraceId != "" {
		traceIds = []string{query.TraceId}
	}
	scope, args := spanProjectsScope(query.ProjectIds, query.From, query.To, traceIds, dialect)
	start, end := bigint("MIN("+dialect.StartOrder+")"), bigint("MAX("+traceEnd(dialect)+")")
	var having []string
	keep := func(condition string, values ...any) {
		having, args = append(having, condition), append(args, values...)
	}
	anySpan := func(condition string) string {
		return "MAX(CASE WHEN " + condition + " THEN 1 ELSE 0 END) = 1"
	}
	if query.AcrossProjects {
		keep("MIN(project_id) != MAX(project_id)")
	}
	if query.Through != nil {
		keep(anySpan("project_id = ?"), dialect.Project(*query.Through))
	}
	if query.Service != "" {
		keep(anySpan("service_name = ?"), query.Service)
	}
	if query.Search != "" {
		keep(anySpan("("+spanEntersService+" OR parent_span_id = '') AND "+dialect.NameLike), query.Search)
	}
	if query.Failed != nil {
		condition := anySpan("status_code = 2")
		if !*query.Failed {
			condition = "NOT (" + condition + ")"
		}
		keep(condition)
	}
	if query.MinDuration > 0 {
		keep(end+" - "+start+" >= ?", int64(query.MinDuration))
	}
	if query.MaxDuration > 0 {
		keep(end+" - "+start+" <= ?", int64(query.MaxDuration))
	}
	grouped := "SELECT trace_id, " + start + " AS started, " + end + " AS ended FROM " + SpansTable + " WHERE " + scope + " AND trace_id != '' GROUP BY trace_id"
	if len(having) > 0 {
		grouped += " HAVING " + strings.Join(having, " AND ")
	}
	order := "started DESC, trace_id"
	if query.SlowestFirst {
		order = "ended - started DESC, trace_id"
	}
	var total int64
	args = append(args, query.PageSize, (query.Page-1)*query.PageSize)
	err := readSpanStats(ctx, run, "SELECT trace_id, "+bigint("COUNT(*) OVER ()")+" FROM ("+grouped+") traces ORDER BY "+order+" LIMIT ? OFFSET ?"+dialect.ReadSetting, args, func(rows SpanStatRows) error {
		var item TraceListItem
		err := rows.Scan(&item.TraceId, &total)
		items = append(items, item)
		return err
	})
	if err != nil || len(items) == 0 {
		return items, total, err
	}

	byTrace := make(map[string]*TraceListItem, len(items))
	pageIds := make([]string, len(items))
	for i := range items {
		pageIds[i] = items[i].TraceId
		byTrace[items[i].TraceId] = &items[i]
	}
	from, _ := TraceWindowBounds(query.From)
	_, to := TraceWindowBounds(query.To)
	pageScope, pageArgs := spanProjectsScope(query.ProjectIds, from, to, pageIds, dialect)
	parts := "SELECT trace_id, " + spanProjectText + ", service_name, " + start + ", " + end + ", " + bigint("COUNT(*)") + ", " + bigint("SUM("+spanFailed+")") +
		" FROM " + SpansTable + " WHERE " + pageScope + " GROUP BY trace_id, project_id, service_name" + dialect.ReadSetting
	err = readSpanStats(ctx, run, parts, pageArgs, func(rows SpanStatRows) error {
		var traceId, project string
		var part TracePart
		if err := rows.Scan(&traceId, &project, &part.ServiceName, &part.startNs, &part.endNs, &part.Spans, &part.Errors); err != nil {
			return err
		}
		var err error
		part.ProjectId, err = uuid.Parse(project)
		if item := byTrace[traceId]; item != nil {
			item.Parts = append(item.Parts, part)
		}
		return err
	})
	if err != nil {
		return nil, 0, err
	}

	// The first span of a trace names it, preferring one without a parent. Of the failed spans the last to start is
	// closest to the cause, preferring one that says what went wrong.
	first := func(filter, order string, scan func(*TraceListItem, uuid.UUID, string, string, string)) error {
		sql := "SELECT trace_id, project_text, service_name, name, status_message FROM (SELECT trace_id, " + spanProjectText +
			" AS project_text, service_name, name, status_message, ROW_NUMBER() OVER (PARTITION BY trace_id ORDER BY " + order + ", span_id) AS position_in_trace FROM " +
			SpansTable + " WHERE " + pageScope + filter + ") ranked WHERE position_in_trace = 1" + dialect.ReadSetting
		return readSpanStats(ctx, run, sql, pageArgs, func(rows SpanStatRows) error {
			var traceId, project, service, name, message string
			if err := rows.Scan(&traceId, &project, &service, &name, &message); err != nil {
				return err
			}
			projectId, err := uuid.Parse(project)
			if item := byTrace[traceId]; item != nil {
				scan(item, projectId, service, name, message)
			}
			return err
		})
	}
	err = first("", "CASE WHEN parent_span_id = '' THEN 0 ELSE 1 END, "+dialect.StartOrder, func(item *TraceListItem, project uuid.UUID, _, name, _ string) {
		item.ProjectId, item.Name = project, name
	})
	if err != nil {
		return nil, 0, err
	}
	err = first(" AND status_code = 2", "CASE WHEN status_message = '' THEN 1 ELSE 0 END, "+dialect.StartOrder+" DESC", func(item *TraceListItem, project uuid.UUID, service, name, message string) {
		item.Error = &TraceError{ProjectId: project, ServiceName: service, Message: cmp.Or(message, name)}
	})
	if err != nil {
		return nil, 0, err
	}
	for i := range items {
		items[i].place()
	}
	return items, total, nil
}

func (item *TraceListItem) place() {
	if len(item.Parts) == 0 {
		item.Parts = []TracePart{}
		return
	}
	slices.SortFunc(item.Parts, func(a, b TracePart) int {
		return cmp.Or(cmp.Compare(a.startNs, b.startNs), cmp.Compare(b.endNs, a.endNs), cmp.Compare(a.ServiceName, b.ServiceName))
	})
	started, ended := item.Parts[0].startNs, item.Parts[0].endNs
	for _, part := range item.Parts {
		ended = max(ended, part.endNs)
	}
	for i := range item.Parts {
		part := &item.Parts[i]
		part.StartMs, part.EndMs = nanosToMs(part.startNs-started), nanosToMs(part.endNs-started)
		item.Spans += part.Spans
	}
	item.StartedAt, item.DurationMs = time.Unix(0, started).UTC(), nanosToMs(ended-started)
}
