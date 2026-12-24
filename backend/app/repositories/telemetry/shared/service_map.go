package shared

import (
	"cmp"
	"context"
	"fmt"
	"math"
	"net/url"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/errgroup"
)

// ServiceMapSpanBudget is how many spans a service map reads before it samples: past it, whole traces are kept by the
// last characters of their id, so every connection inside a kept trace survives, and the counts are scaled back up.
const ServiceMapSpanBudget = 2_000_000

// ServiceMapMaxNodes keeps the busiest nodes of a map: a service name per instance or a host per customer would
// otherwise fill it with boxes nobody can read.
const ServiceMapMaxNodes = 150

const (
	serviceMapSampleSteps = 4096
	serviceMapRowLimit    = 2000
	// Durations are counted in buckets of equal ratio, 16 to every doubling, which puts a percentile within 2.2% of the
	// exact one with the same query on every backend.
	serviceMapDurationBuckets = 16
)

const (
	ServiceNode  = "service"
	DatabaseNode = "database"
	QueueNode    = "queue"
	HostNode     = "host"
)

// ServiceMapQuery selects the spans a map is drawn from: every span of the projects in the range, or one trace.
type ServiceMapQuery struct {
	ProjectIds []uuid.UUID
	From, To   time.Time
	TraceId    string
	SpanBudget int64
}

// ServiceMapNode is a service that reported spans, or something a service called that did not.
type ServiceMapNode struct {
	Id        string     `json:"id"`
	Kind      string     `json:"kind"`
	ProjectId *uuid.UUID `json:"projectId,omitempty"`
	Name      string     `json:"name"`
	// System is the database or messaging system of a dependency, such as postgresql or kafka.
	System string `json:"system,omitempty"`
	Calls  int64  `json:"calls"`
	Errors int64  `json:"errors"`
	// Roots counts the requests that started here, with nothing above them.
	Roots int64   `json:"roots"`
	P95Ms float64 `json:"p95Ms"`
}

type ServiceMapEdge struct {
	From   string  `json:"from"`
	To     string  `json:"to"`
	Calls  int64   `json:"calls"`
	Errors int64   `json:"errors"`
	AvgMs  float64 `json:"avgMs"`
	// SpanId is one span of the connection, set on the map of a single trace.
	SpanId string `json:"spanId,omitempty"`

	durationNs float64
}

type ServiceMap struct {
	Nodes []ServiceMapNode `json:"nodes"`
	Edges []ServiceMapEdge `json:"edges"`
	// SampledShare is the share of the traces that was read, 1 for all of them.
	SampledShare float64 `json:"sampledShare"`
	Truncated    bool    `json:"truncated"`
}

// SpanStatRows is what *sql.Rows and ClickHouse's driver.Rows have in common.
type SpanStatRows interface {
	Next() bool
	Scan(dest ...any) error
	Err() error
	Close() error
}

type SpanStatQuery func(ctx context.Context, query string, args ...any) (SpanStatRows, error)

func readSpanStats(ctx context.Context, run SpanStatQuery, query string, args []any, scan func(SpanStatRows) error) error {
	rows, err := run(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		if err := scan(rows); err != nil {
			return err
		}
	}
	return rows.Err()
}

func spanProjectsScope(projectIds []uuid.UUID, from, to time.Time, traceIds []string, dialect OtelSearchDialect) (string, []any) {
	args := make([]any, 0, len(projectIds)+len(traceIds)+2)
	for _, id := range projectIds {
		args = append(args, dialect.Project(id))
	}
	scope := "project_id IN (" + OtelPlaceholders(len(projectIds)) + ") AND recorded_at >= ? AND recorded_at <= ?"
	args = append(args, dialect.Time(from), dialect.Time(to))
	if len(traceIds) == 0 {
		return scope, args
	}
	// Trace is `column = ?`; DuckDB's column combines the project and the trace, the others repeat the trace per project.
	column, seen := "", map[any]bool{}
	for _, traceId := range traceIds {
		for _, project := range projectIds {
			condition, value := dialect.Trace(project, traceId)
			column = strings.TrimSuffix(condition, " = ?")
			if !seen[value] {
				seen[value] = true
				args = append(args, value)
			}
		}
	}
	return scope + " AND " + column + " IN (" + OtelPlaceholders(len(seen)) + ")", args
}

func bigint(expression string) string { return "CAST(" + expression + " AS BIGINT)" }

const (
	spanFailed        = "CASE WHEN status_code = 2 THEN 1 ELSE 0 END"
	spanEntersService = "span_kind IN (2, 5)"
	spanProjectText   = "CAST(project_id AS VARCHAR)"
)

func firstSpanAttribute(dialect OtelSearchDialect, keys ...string) (string, []any) {
	parts, args := make([]string, len(keys)), make([]any, len(keys))
	for i, key := range keys {
		parts[i], args[i] = "NULLIF("+dialect.AttributeValue+", '')", key
	}
	return "COALESCE(" + strings.Join(parts, ", ") + ", '')", args
}

type serviceMapBuilder struct {
	nodes    map[string]*ServiceMapNode
	edges    map[[2]string]*ServiceMapEdge
	buckets  map[string]map[int64]int64
	scale    float64
	withSpan bool
}

func (b *serviceMapBuilder) scaled(count int64) int64 {
	return int64(math.Round(float64(count) * b.scale))
}

func (b *serviceMapBuilder) service(project, name string) (*ServiceMapNode, error) {
	id := project + "|" + name
	if node := b.nodes[id]; node != nil {
		return node, nil
	}
	projectId, err := uuid.Parse(project)
	if err != nil {
		return nil, err
	}
	node := &ServiceMapNode{Id: id, Kind: ServiceNode, ProjectId: &projectId, Name: name}
	b.nodes[id] = node
	return node, nil
}

func (b *serviceMapBuilder) dependency(target serviceMapTarget) *ServiceMapNode {
	id := target.kind + "|" + target.system + "|" + target.name
	node := b.nodes[id]
	if node == nil {
		node = &ServiceMapNode{Id: id, Kind: target.kind, Name: target.name, System: target.system}
		b.nodes[id] = node
	}
	return node
}

func (b *serviceMapBuilder) connect(from, to string, calls, errors int64, durationNs float64, spanId string) {
	key := [2]string{from, to}
	edge := b.edges[key]
	if edge == nil {
		edge = &ServiceMapEdge{From: from, To: to}
		b.edges[key] = edge
	}
	edge.Calls += calls
	edge.Errors += errors
	edge.durationNs += durationNs
	if b.withSpan && (edge.SpanId == "" || spanId < edge.SpanId) {
		edge.SpanId = spanId
	}
}

func bucketPercentile(buckets map[int64]int64, quantile float64) float64 {
	keys := make([]int64, 0, len(buckets))
	var total int64
	for bucket, count := range buckets {
		keys = append(keys, bucket)
		total += count
	}
	slices.Sort(keys)
	rank, seen := int64(math.Ceil(quantile*float64(total))), int64(0)
	for _, bucket := range keys {
		if seen += buckets[bucket]; seen >= rank {
			return math.Exp2((float64(bucket)+0.5)/serviceMapDurationBuckets) / float64(time.Millisecond)
		}
	}
	return 0
}

type serviceMapTarget struct{ kind, system, name string }

// newServiceMapTarget names what a span without an instrumented other side talked to. ok is false when the span says nothing about it.
func newServiceMapTarget(database, namespace, messaging, destination, address, peer, fullURL string) (serviceMapTarget, bool) {
	first := func(values ...string) string {
		for _, value := range values {
			if value != "" {
				return value
			}
		}
		return ""
	}
	switch {
	case messaging != "":
		return serviceMapTarget{QueueNode, messaging, first(destination, address, messaging)}, true
	case database != "":
		if loopbackAddress(address) {
			address = first(namespace, address)
		}
		return serviceMapTarget{DatabaseNode, database, first(address, namespace, database)}, true
	}
	if address == "" && fullURL != "" {
		if parsed, err := url.Parse(fullURL); err == nil {
			address = parsed.Hostname()
		}
	}
	name := first(peer, address)
	return serviceMapTarget{HostNode, "", name}, name != ""
}

func loopbackAddress(address string) bool {
	return address == "localhost" || address == "127.0.0.1" || address == "::1"
}

// LoadServiceMap reads the services of the projects, which of them called which, and the databases, queues and hosts
// they called. A service is a (project, service name) pair, since two projects may use one name.
//
// A span an export was retried with is counted twice: picking one version of every span would sort the whole range,
// and retries are too rare to move a count people read as "about this many".
func LoadServiceMap(ctx context.Context, run SpanStatQuery, query ServiceMapQuery, dialect OtelSearchDialect) (*ServiceMap, error) {
	result := &ServiceMap{Nodes: []ServiceMapNode{}, Edges: []ServiceMapEdge{}, SampledShare: 1}
	if len(query.ProjectIds) == 0 {
		return result, nil
	}
	var traceIds []string
	if query.TraceId != "" {
		traceIds = []string{query.TraceId}
	}
	scope, scopeArgs := spanProjectsScope(query.ProjectIds, query.From, query.To, traceIds, dialect)
	if query.TraceId == "" {
		var total int64
		err := readSpanStats(ctx, run, "SELECT "+bigint("COUNT(*)")+" FROM "+SpansTable+" WHERE "+scope+dialect.ReadSetting, scopeArgs, func(rows SpanStatRows) error {
			return rows.Scan(&total)
		})
		if err != nil {
			return nil, err
		}
		budget := query.SpanBudget
		if budget <= 0 {
			budget = ServiceMapSpanBudget
		}
		if total > budget {
			kept := max(1, int(serviceMapSampleSteps*budget/total))
			scope += " AND SUBSTR(trace_id, 30, 3) < ?"
			scopeArgs = append(scopeArgs, fmt.Sprintf("%03x", kept))
			result.SampledShare = float64(kept) / serviceMapSampleSteps
		}
	}

	builder := &serviceMapBuilder{
		nodes: map[string]*ServiceMapNode{}, edges: map[[2]string]*ServiceMapEdge{}, buckets: map[string]map[int64]int64{},
		scale: 1 / result.SampledShare, withSpan: query.TraceId != "",
	}
	type serviceRow struct {
		project, service             string
		bucket, calls, errors, roots int64
	}
	type edgeRow struct {
		fromProject, fromService, toProject, toService, spanId string
		calls, errors                                          int64
		duration                                               float64
	}
	type targetRow struct {
		project, service, database, namespace, messaging, destination, address, peer, url, spanId string
		consumes, calls, errors                                                                   int64
		duration                                                                                  float64
	}
	var services []serviceRow
	var edges []edgeRow
	var targets []targetRow

	group, groupCtx := errgroup.WithContext(ctx)
	group.Go(func() error {
		bucket := bigint(fmt.Sprintf("FLOOR(LOG2(CASE WHEN duration < 1 THEN 1 ELSE duration END) * %d)", serviceMapDurationBuckets))
		sql := "SELECT project_text, service_name, duration_bucket, " + bigint("COUNT(*)") + ", " + bigint("SUM(failed)") + ", " + bigint("SUM(is_root)") +
			" FROM (SELECT " + spanProjectText + " AS project_text, service_name, " + bucket + " AS duration_bucket, " + spanFailed +
			" AS failed, CASE WHEN parent_span_id = '' THEN 1 ELSE 0 END AS is_root FROM " + SpansTable + " WHERE " + scope +
			" AND (" + spanEntersService + " OR parent_span_id = '')) entries GROUP BY project_text, service_name, duration_bucket" + dialect.ReadSetting
		return readSpanStats(groupCtx, run, sql, scopeArgs, func(rows SpanStatRows) error {
			var row serviceRow
			err := rows.Scan(&row.project, &row.service, &row.bucket, &row.calls, &row.errors, &row.roots)
			services = append(services, row)
			return err
		})
	})
	group.Go(func() error {
		// Only a server or consumer span is entered from another service. One trace is small enough to look at every span,
		// which also finds services that report their entry as a plain span.
		entry := " AND " + spanEntersService
		if query.TraceId != "" {
			entry = ""
		}
		sql := "SELECT parents.project_text, parents.service, children.project_text, children.service, " + bigint("COUNT(*)") + ", " + bigint("SUM(children.failed)") +
			", CAST(SUM(children.duration_ns) AS DOUBLE PRECISION), MIN(children.child_id) FROM (SELECT " + spanProjectText +
			" AS project_text, trace_id AS parent_trace, span_id AS parent_id, service_name AS service FROM " + SpansTable + " WHERE " + scope +
			") parents JOIN (SELECT " + spanProjectText + " AS project_text, trace_id AS child_trace, parent_span_id AS child_parent, span_id AS child_id, service_name AS service, " +
			spanFailed + " AS failed, duration AS duration_ns FROM " + SpansTable + " WHERE " + scope + entry + " AND parent_span_id != ''" +
			") children ON parents.parent_trace = children.child_trace AND parents.parent_id = children.child_parent" +
			" WHERE parents.project_text != children.project_text OR parents.service != children.service" +
			" GROUP BY parents.project_text, parents.service, children.project_text, children.service" +
			fmt.Sprintf(" ORDER BY COUNT(*) DESC LIMIT %d", serviceMapRowLimit) + dialect.ReadSetting
		return readSpanStats(groupCtx, run, sql, append(slices.Clone(scopeArgs), scopeArgs...), func(rows SpanStatRows) error {
			var row edgeRow
			err := rows.Scan(&row.fromProject, &row.fromService, &row.toProject, &row.toService, &row.calls, &row.errors, &row.duration, &row.spanId)
			edges = append(edges, row)
			return err
		})
	})
	group.Go(func() error {
		var args []any
		attribute := func(name string, keys ...string) string {
			expression, keyArgs := firstSpanAttribute(dialect, keys...)
			args = append(args, keyArgs...)
			return expression + " AS " + name
		}
		columns := strings.Join([]string{
			attribute("database_system", "db.system.name", "db.system"),
			attribute("database_name", "db.namespace", "db.name"),
			attribute("queue_system", "messaging.system"),
			attribute("queue_name", "messaging.destination.name", "messaging.destination"),
			attribute("address", "server.address", "net.peer.name", "http.host"),
			attribute("peer", "peer.service"),
			attribute("full_url", "url.full", "http.url"),
		}, ", ")
		// The origin of the URL is enough for the host, and the rest of it would make a group of every request.
		origin := "CASE WHEN address != '' OR database_system != '' OR queue_system != '' THEN '' WHEN INSTR(SUBSTR(full_url, 9), '/') = 0 THEN full_url ELSE SUBSTR(full_url, 1, INSTR(SUBSTR(full_url, 9), '/') + 7) END"
		groups := "project_text, service, is_consumer, database_system, database_name, queue_system, queue_name, address, peer, origin"
		// NOT IN compares the two ids as one string: with two columns SQLite reads the whole list again for every row.
		sql := "SELECT " + groups + ", " + bigint("COUNT(*)") + ", " + bigint("SUM(failed)") + ", CAST(SUM(duration_ns) AS DOUBLE PRECISION), MIN(call_id) FROM (SELECT calls.*, " + origin +
			" AS origin FROM (SELECT " + spanProjectText + " AS project_text, service_name AS service, span_id AS call_id, " + bigint("CASE WHEN span_kind = 5 THEN 1 ELSE 0 END") + " AS is_consumer, " + spanFailed +
			" AS failed, duration AS duration_ns, " + columns + " FROM " + SpansTable + " WHERE " + scope + " AND (span_kind IN (3, 4) OR (span_kind = 5 AND parent_span_id = ''))" +
			" AND trace_id || span_id NOT IN (SELECT trace_id || parent_span_id FROM " + SpansTable + " WHERE " + scope + " AND " + spanEntersService +
			" AND parent_span_id != '')) calls) unanswered GROUP BY " + groups +
			fmt.Sprintf(" ORDER BY COUNT(*) DESC LIMIT %d", serviceMapRowLimit) + dialect.ReadSetting
		args = append(append(args, scopeArgs...), scopeArgs...)
		return readSpanStats(groupCtx, run, sql, args, func(rows SpanStatRows) error {
			var row targetRow
			err := rows.Scan(&row.project, &row.service, &row.consumes, &row.database, &row.namespace, &row.messaging, &row.destination, &row.address, &row.peer, &row.url,
				&row.calls, &row.errors, &row.duration, &row.spanId)
			targets = append(targets, row)
			return err
		})
	})
	if err := group.Wait(); err != nil {
		return nil, err
	}
	result.Truncated = len(edges) == serviceMapRowLimit || len(targets) == serviceMapRowLimit

	for _, row := range services {
		node, err := builder.service(row.project, row.service)
		if err != nil {
			return nil, err
		}
		node.Calls += builder.scaled(row.calls)
		node.Errors += builder.scaled(row.errors)
		node.Roots += builder.scaled(row.roots)
		if builder.buckets[node.Id] == nil {
			builder.buckets[node.Id] = map[int64]int64{}
		}
		builder.buckets[node.Id][row.bucket] += row.calls
	}
	for id, buckets := range builder.buckets {
		builder.nodes[id].P95Ms = bucketPercentile(buckets, 0.95)
	}
	for _, row := range edges {
		from, err := builder.service(row.fromProject, row.fromService)
		if err != nil {
			return nil, err
		}
		to, err := builder.service(row.toProject, row.toService)
		if err != nil {
			return nil, err
		}
		builder.connect(from.Id, to.Id, builder.scaled(row.calls), builder.scaled(row.errors), row.duration*builder.scale, row.spanId)
	}
	consumed := map[string]int64{}
	for _, row := range targets {
		target, ok := newServiceMapTarget(row.database, row.namespace, row.messaging, row.destination, row.address, row.peer, row.url)
		if !ok {
			continue
		}
		service, err := builder.service(row.project, row.service)
		if err != nil {
			return nil, err
		}
		dependency := builder.dependency(target)
		calls, errors := builder.scaled(row.calls), builder.scaled(row.errors)
		from, to := service.Id, dependency.Id
		if row.consumes == 1 {
			from, to = to, from
			consumed[dependency.Id] += calls
		} else {
			dependency.Calls += calls
			dependency.Errors += errors
		}
		builder.connect(from, to, calls, errors, row.duration*builder.scale, row.spanId)
	}
	// A queue whose producers are not traced is as busy as its consumers.
	for id, calls := range consumed {
		builder.nodes[id].Calls = max(builder.nodes[id].Calls, calls)
	}
	builder.finish(result)
	return result, nil
}

func (b *serviceMapBuilder) finish(result *ServiceMap) {
	for _, node := range b.nodes {
		result.Nodes = append(result.Nodes, *node)
	}
	slices.SortFunc(result.Nodes, func(x, y ServiceMapNode) int {
		return cmp.Or(cmp.Compare(y.Calls, x.Calls), cmp.Compare(x.Id, y.Id))
	})
	if len(result.Nodes) > ServiceMapMaxNodes {
		result.Nodes = result.Nodes[:ServiceMapMaxNodes]
		result.Truncated = true
	}
	kept := make(map[string]bool, len(result.Nodes))
	for _, node := range result.Nodes {
		kept[node.Id] = true
	}
	for _, edge := range b.edges {
		if !kept[edge.From] || !kept[edge.To] {
			continue
		}
		if edge.Calls > 0 {
			edge.AvgMs = edge.durationNs / float64(edge.Calls) / float64(time.Millisecond)
		}
		result.Edges = append(result.Edges, *edge)
	}
	slices.SortFunc(result.Edges, func(x, y ServiceMapEdge) int {
		return cmp.Or(cmp.Compare(y.Calls, x.Calls), cmp.Compare(x.From, y.From), cmp.Compare(x.To, y.To))
	})
}
