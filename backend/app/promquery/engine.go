// Package promquery evaluates PromQL over Traceway's metrics with the upstream
// Prometheus engine. Point metrics are read as float series and distribution
// metrics as native histograms; names are matched as stored (UTF-8, such as
// {"http.server.duration"}) or underscore-escaped (http_server_duration).
package promquery

import (
	"context"
	"errors"
	"fmt"
	"runtime"
	"sort"
	"sync"
	"time"

	"github.com/prometheus/common/model"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	"github.com/prometheus/prometheus/promql/parser"
	"github.com/prometheus/prometheus/util/annotations"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

const (
	QueryTimeout = 30 * time.Second
	// DefaultLookback is how far back an instant selector looks for a sample, as in
	// Prometheus. A read served from a coarser rollup looks back two of its steps.
	DefaultLookback = 5 * time.Minute
	// MaxPointsPerSeries is Prometheus' own bound on (end - start) / step.
	MaxPointsPerSeries = 11_000
	engineMaxSamples   = 10_000_000
	subqueryStep       = time.Minute
)

var (
	engineOnce sync.Once
	engine     *promql.Engine
	promParser = parser.NewParser(parser.Options{})
)

// MaxQueryLength bounds the text of a query. Parsing time grows with the square
// of a query's nesting and runs before the query's deadline, so a long query of
// nested parentheses could otherwise hold a CPU for minutes.
const MaxQueryLength = 16 << 10

// ParseExpr parses a query the way the engine does.
func ParseExpr(query string) (parser.Expr, error) {
	if len(query) > MaxQueryLength {
		return nil, fmt.Errorf("the query is %d bytes long; a query may be at most %d", len(query), MaxQueryLength)
	}
	return promParser.ParseExpr(query)
}

func getEngine() *promql.Engine {
	engineOnce.Do(func() {
		engine = promql.NewEngine(promql.EngineOpts{
			Parser:                   promParser,
			MaxSamples:               engineMaxSamples,
			Timeout:                  QueryTimeout,
			LookbackDelta:            DefaultLookback,
			EnableAtModifier:         true,
			EnableNegativeOffset:     true,
			NoStepSubqueryIntervalFn: func(int64) int64 { return subqueryStep.Milliseconds() },
		})
	})
	return engine
}

type ErrorType string

// The error types of the Prometheus HTTP API.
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

// StorageError is a failed read of the telemetry store, as opposed to a query
// that cannot be evaluated.
type StorageError struct{ Err error }

func (e *StorageError) Error() string { return e.Err.Error() }
func (e *StorageError) Unwrap() error { return e.Err }

type Request struct {
	ProjectId uuid.UUID
	Query     string
	Start     time.Time
	End       time.Time
	// Step is the evaluation interval of a range query. Zero asks for an instant
	// query at End.
	Step time.Duration
	// Expr, when set, is evaluated instead of parsing Query, which then only places
	// the positions of warnings. ParseDashboardQueryAt makes one.
	Expr parser.Expr
	// TagFilters are added to every selector of the query as equality matchers.
	TagFilters map[string]string
	// Counters names the metrics registered as monotonic counters.
	Counters map[string]bool
	// RequireDistinctCounters prevents a read-relative merged counter from
	// influencing a value persisted across overlapping query windows.
	RequireDistinctCounters bool
	// LookbackDelta, when set, replaces the five minutes an instant selector looks
	// back for a sample; a read of coarse rollups still looks back two of them.
	LookbackDelta time.Duration
	// Store defaults to DefaultStore.
	Store Store
}

type Result struct {
	Value    parser.Value
	Warnings []string
	Infos    []string
	// Step is the resolution the samples were read at, zero when as stored.
	Step time.Duration
}

// Run evaluates a query and hands the result to consume, which must not keep it:
// the engine reuses the memory of a result once Run returns.
func Run(ctx context.Context, req Request, consume func(Result) error) error {
	expr := req.Expr
	if expr == nil {
		var err error
		if expr, err = ParseExpr(req.Query); err != nil {
			return &Error{ErrorBadData, err}
		}
	}
	// A filter on __name__ would become the query's metric name matcher instead of
	// restricting the series by a stored tag.
	if _, ok := req.TagFilters[model.MetricNameLabel]; ok {
		return &Error{ErrorBadData, fmt.Errorf("a tag filter cannot be named %s", model.MetricNameLabel)}
	}
	if len(req.TagFilters) > 0 {
		injectFilters(expr, req.TagFilters)
	}
	expr = rewriteNegatedExtremes(expr)
	store := req.Store
	if store == nil {
		store = DefaultStore
	}
	if req.Step == 0 {
		req.Start = req.End
	}
	baseLookback := DefaultLookback
	if req.LookbackDelta > 0 {
		baseLookback = req.LookbackDelta
	}
	step, lookback, notes := readPlan(store, expr, req.Start, req.End, req.Step, baseLookback)
	q := &queryable{store: store, projectId: req.ProjectId, step: step, counters: req.Counters, requireDistinctCounters: req.RequireDistinctCounters, refs: referencedNames(expr)}
	opts := promql.NewPrometheusQueryOpts(false, lookback, nil)

	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	var qry promql.Query
	var err error
	if req.Step == 0 {
		qry, err = getEngine().NewInstantQuery(ctx, q, opts, expr.String(), req.End)
	} else {
		qry, err = getEngine().NewRangeQuery(ctx, q, opts, expr.String(), req.Start, req.End, req.Step)
	}
	if err != nil {
		return &Error{ErrorBadData, err}
	}
	defer qry.Close()
	res := qry.Exec(ctx)
	if res.Err != nil {
		return classify(ctx, res.Err)
	}
	warnings, infos := res.Warnings.AsStrings(req.Query, 10, 10)
	return consume(Result{
		Value:    res.Value,
		Warnings: append(notes, warnings...),
		Infos:    infos,
		Step:     time.Duration(step) * time.Second,
	})
}

func classify(ctx context.Context, err error) error {
	var limit *LimitError
	var storageErr *StorageError
	var timeout promql.ErrQueryTimeout
	var canceled promql.ErrQueryCanceled
	var samples promql.ErrTooManySamples
	var runtimeErr runtime.Error
	switch {
	case errors.As(err, &limit), errors.As(err, &samples):
		return &Error{ErrorExecution, err}
	case errors.As(err, &timeout), errors.Is(err, context.DeadlineExceeded), errors.Is(ctx.Err(), context.DeadlineExceeded):
		return &Error{ErrorTimeout, fmt.Errorf("the query timed out after %s; shorten the range or add label matchers", QueryTimeout)}
	case errors.As(err, &canceled), errors.Is(err, context.Canceled):
		return &Error{ErrorCanceled, err}
	case errors.As(err, &storageErr), errors.As(err, &runtimeErr):
		return &Error{ErrorInternal, err}
	}
	return &Error{ErrorExecution, err}
}

// injectFilters ANDs equality matchers into every selector of the query.
func injectFilters(expr parser.Expr, filters map[string]string) {
	keys := make([]string, 0, len(filters))
	for k := range filters {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	parser.Inspect(expr, func(node parser.Node, _ []parser.Node) error {
		if vs, ok := node.(*parser.VectorSelector); ok {
			for _, k := range keys {
				vs.LabelMatchers = append(vs.LabelMatchers, labels.MustNewMatcher(labels.MatchEqual, k, filters[k]))
			}
		}
		return nil
	})
}

// rewriteNegatedExtremes rewrites max_over_time((-e)[r:s]) as
// -min_over_time(e[r:s]), and min_over_time the other way, which is the same
// result. The engine names the function a selector is read for by walking up past
// a unary minus, so without the rewrite Select reads the bucket maxima of e where
// the query needs its minima.
func rewriteNegatedExtremes(expr parser.Expr) parser.Expr {
	switch n := expr.(type) {
	case *parser.AggregateExpr:
		n.Expr = rewriteNegatedExtremes(n.Expr)
		if n.Param != nil {
			n.Param = rewriteNegatedExtremes(n.Param)
		}
	case *parser.BinaryExpr:
		n.LHS = rewriteNegatedExtremes(n.LHS)
		n.RHS = rewriteNegatedExtremes(n.RHS)
	case *parser.ParenExpr:
		n.Expr = rewriteNegatedExtremes(n.Expr)
	case *parser.UnaryExpr:
		n.Expr = rewriteNegatedExtremes(n.Expr)
	case *parser.SubqueryExpr:
		n.Expr = rewriteNegatedExtremes(n.Expr)
	case *parser.StepInvariantExpr:
		n.Expr = rewriteNegatedExtremes(n.Expr)
	case *parser.Call:
		for i := range n.Args {
			n.Args[i] = rewriteNegatedExtremes(n.Args[i])
		}
		opposite := map[string]string{"max_over_time": "min_over_time", "min_over_time": "max_over_time"}[n.Func.Name]
		if opposite == "" || len(n.Args) != 1 {
			return n
		}
		sq, ok := n.Args[0].(*parser.SubqueryExpr)
		if !ok {
			return n
		}
		inner := sq.Expr
		for {
			p, ok := inner.(*parser.ParenExpr)
			if !ok {
				break
			}
			inner = p.Expr
		}
		neg, ok := inner.(*parser.UnaryExpr)
		if !ok || neg.Op != parser.SUB {
			return n
		}
		sq.Expr = neg.Expr
		n.Func = parser.Functions[opposite]
		// The flipped call may hold another negation, as in max_over_time((- -x)[1h:]).
		return &parser.UnaryExpr{Op: parser.SUB, Expr: rewriteNegatedExtremes(n), StartPos: neg.StartPos}
	}
	return expr
}

var coarseSteps = []int{shared.SeriesStepDay, shared.SeriesStepHour, shared.SeriesStepMinute}

// sampleCountingFuncs answer from every sample in their range, so a rollup's one
// sample per bucket would change their result, not just its resolution.
var sampleCountingFuncs = map[string]bool{
	"count_over_time": true, "sum_over_time": true, "changes": true, "resets": true,
	"quantile_over_time": true, "stddev_over_time": true, "stdvar_over_time": true,
	"mad_over_time": true, "present_over_time": true, "absent_over_time": true,
}

// instantSamplesPerRange is how many rollup samples a range selector of an instant
// query must still hold before it is read from a rollup: one evaluation of a short
// range is cheap to read as stored and is then exactly what Prometheus returns.
const instantSamplesPerRange = 60

// readPlan picks the resolution the query's samples are read at: the coarsest one
// that is no longer than the step and leaves enough samples in every range
// selector, then the finest one the store still holds for the oldest sample the
// query reaches. The lookback, baseLookback at the finest resolution, widens with
// it so that an instant selector finds the rollup's last bucket.
func readPlan(store Store, expr parser.Expr, start, end time.Time, step, baseLookback time.Duration) (int, time.Duration, []string) {
	var minRange time.Duration
	limit := step
	exact := false
	parser.Inspect(expr, func(node parser.Node, path []parser.Node) error {
		switch n := node.(type) {
		case *parser.MatrixSelector:
			if minRange == 0 || n.Range < minRange {
				minRange = n.Range
			}
			for i := len(path) - 1; i >= 0; i-- {
				if _, ok := path[i].(*parser.ParenExpr); ok {
					continue
				}
				if call, ok := path[i].(*parser.Call); ok && sampleCountingFuncs[call.Func.Name] {
					exact = true
				}
				break
			}
		case *parser.SubqueryExpr:
			s := n.Step
			if s == 0 {
				s = subqueryStep
			}
			if limit == 0 || s < limit {
				limit = s
			}
		}
		return nil
	})

	perRange := 4
	if step == 0 {
		perRange = instantSamplesPerRange
	}
	want := shared.SeriesStepRaw
	if !exact && (limit > 0 || minRange > 0) {
		for _, s := range coarseSteps {
			d := time.Duration(s) * time.Second
			if (limit == 0 || d <= limit) && (minRange == 0 || time.Duration(perRange)*d <= minRange) {
				want = s
				break
			}
		}
	}
	// The engine looks back max(baseLookback, 2*resolution); the resolution read
	// is at least want, so the read reaches at least that far back.
	got := store.SeriesResolution(earliestRead(expr, start, end, step, max(baseLookback, 2*time.Duration(want)*time.Second)), want)
	resolution := time.Duration(got) * time.Second
	lookback := max(baseLookback, 2*resolution)

	var notes []string
	if got > want {
		note := fmt.Sprintf("Samples this old are only kept at %s resolution.", resolution)
		if minRange > 0 && minRange < 2*resolution {
			note += fmt.Sprintf(" Range selectors shorter than %s find too few samples; widen them.", 2*resolution)
		}
		notes = append(notes, note)
	}
	return got, lookback, notes
}

// earliestRead is the oldest time any selector of the query reads, with offsets,
// @ modifiers and subqueries applied the way the engine applies them.
func earliestRead(expr parser.Expr, start, end time.Time, step, lookback time.Duration) time.Time {
	plan, err := promParser.ParseExpr(expr.String())
	if err != nil {
		return start.Add(-lookback)
	}
	if plan, err = promql.PreprocessExpr(plan, start, end, step); err != nil {
		return start.Add(-lookback)
	}
	mint, _ := promql.FindMinMaxTime(&parser.EvalStmt{Expr: plan, Start: start, End: end, Interval: step, LookbackDelta: lookback})
	if mint == 0 {
		return start.Add(-lookback)
	}
	return time.UnixMilli(mint)
}

// MaxMatchSelectors bounds the match[] selectors of one metadata request. Each is
// a read of its own; Prometheus sets no bound, and Grafana sends one.
const MaxMatchSelectors = 100

// SeriesRequest asks which series, label names or label values exist in a range,
// for the metadata endpoints of the Prometheus API.
type SeriesRequest struct {
	ProjectId uuid.UUID
	// Matchers holds one selector per match[] parameter; series matching any of
	// them are returned. Empty means every series.
	Matchers [][]*labels.Matcher
	Start    time.Time
	End      time.Time
	Store    Store
}

// Series returns the label sets of the matching series, sorted, and warnings
// such as an answer cut short.
func Series(ctx context.Context, req SeriesRequest) ([]labels.Labels, []string, error) {
	return readSeries(ctx, req)
}

// readSeries reads the matching series. A label named in asked is shown under that
// spelling, as a query that writes it would show it.
func readSeries(ctx context.Context, req SeriesRequest, asked ...string) ([]labels.Labels, []string, error) {
	store := req.Store
	if store == nil {
		store = DefaultStore
	}
	refs := names{metrics: map[string]bool{}, labels: map[string]bool{}}
	for _, ms := range req.Matchers {
		refs.addMatchers(ms)
	}
	for _, name := range asked {
		refs.labels[name] = true
	}
	q := &querier{
		queryable: &queryable{store: store, projectId: req.ProjectId, step: shared.SeriesStepDay, refs: refs},
		mint:      req.Start.UnixMilli(),
		maxt:      req.End.UnixMilli(),
		budget:    maxSamplesRead,
	}
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()

	sets := req.Matchers
	if len(sets) == 0 {
		sets = [][]*labels.Matcher{nil}
	}
	if len(sets) > MaxMatchSelectors {
		return nil, nil, &Error{ErrorBadData, fmt.Errorf("%d match[] selectors were sent; send at most %d", len(sets), MaxMatchSelectors)}
	}
	seen := map[string]bool{}
	var out []labels.Labels
	var warnings annotations.Annotations
	cut := false
	for _, ms := range sets {
		set, err := q.labelSeries(ctx, ms)
		if err != nil {
			return nil, nil, classify(ctx, err)
		}
		warnings.Merge(set.warnings)
		for _, s := range set.series {
			key := s.lset.String()
			if !seen[key] {
				seen[key] = true
				out = append(out, s.lset)
			}
		}
		// The cap holds for the union of the selectors. Each selector's answer is its
		// first series in label order, so the first of the union are among them.
		sort.Slice(out, func(i, j int) bool { return labels.Compare(out[i], out[j]) < 0 })
		if len(out) > maxMetadataSeries {
			out = out[:maxMetadataSeries]
			cut = true
		}
	}
	if cut {
		warnings.Add(fmt.Errorf("%w: more than %d series match; the answer covers the first %d", annotations.PromQLWarning, maxMetadataSeries, maxMetadataSeries))
	}
	warningText, _ := warnings.AsStrings("", 10, 0)
	return out, warningText, nil
}

// LabelNames returns the label names of the matching series, sorted, and warnings.
func LabelNames(ctx context.Context, req SeriesRequest) ([]string, []string, error) {
	series, warnings, err := Series(ctx, req)
	if err != nil {
		return nil, nil, err
	}
	seen := map[string]bool{}
	for _, s := range series {
		s.Range(func(l labels.Label) { seen[l.Name] = true })
	}
	return limitSorted(seen, nil), warnings, nil
}

// LabelValues returns the values of one label over the matching series, sorted,
// and warnings.
func LabelValues(ctx context.Context, req SeriesRequest, name string) ([]string, []string, error) {
	series, warnings, err := readSeries(ctx, req, name)
	if err != nil {
		return nil, nil, err
	}
	seen := map[string]bool{}
	for _, s := range series {
		if v := s.Get(name); v != "" {
			seen[v] = true
		}
	}
	return limitSorted(seen, nil), warnings, nil
}

// ParseMatchers parses one match[] selector.
func ParseMatchers(selector string) ([]*labels.Matcher, error) {
	if len(selector) > MaxQueryLength {
		return nil, &Error{ErrorBadData, fmt.Errorf("the selector is %d bytes long; a selector may be at most %d", len(selector), MaxQueryLength)}
	}
	ms, err := promParser.ParseMetricSelector(selector)
	if err != nil {
		return nil, &Error{ErrorBadData, err}
	}
	return ms, nil
}
