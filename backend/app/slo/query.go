package slo

import (
	"context"
	"errors"
	"fmt"
	"math"
	"time"

	"github.com/prometheus/prometheus/promql"
	"github.com/prometheus/prometheus/promql/parser"
	"github.com/tracewayapp/traceway/backend/v2/app/logquery"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/promquery"
	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
)

// QueryProblem can be shown in a preview. Storage failures stay internal.
type QueryProblem struct{ error }

// A worker recomputes overlapping chunks of different lengths. Macros must
// depend on the slice alone, and selectors must not refer to chunk boundaries.
func ValidateQuery(cfg *models.MetricSLIConfig, step time.Duration) error {
	switch cfg.Type {
	case "logql":
		q, err := logquery.ParseDashboardQuery(cfg.Query, step, step)
		if err != nil {
			return fmt.Errorf("LogQL: %w", err)
		}
		for _, a := range q.Aggs {
			if a.Offset < 0 {
				return errors.New("SLO queries cannot look ahead with a negative offset")
			}
		}
	case "traceql":
		q, err := tracequery.Parse(cfg.Query)
		if err != nil {
			return fmt.Errorf("TraceQL: %w", err)
		}
		if q.Metrics == nil {
			return errors.New("TraceQL: an SLO needs a metrics query, such as { status = error } | count_over_time()")
		}
	case "promql":
		expr, err := promquery.ParseDashboardQueryAt(cfg.Query, step, step)
		if err != nil {
			return fmt.Errorf("PromQL: %w", err)
		}
		if expr.Type() != parser.ValueTypeVector && expr.Type() != parser.ValueTypeScalar {
			return errors.New("an SLO needs a number per slice")
		}
		parser.Inspect(expr, func(node parser.Node, _ []parser.Node) error {
			var relative bool
			switch n := node.(type) {
			case *parser.VectorSelector:
				relative = n.StartOrEnd != 0 || n.OriginalOffset < 0
			case *parser.SubqueryExpr:
				relative = n.StartOrEnd != 0 || n.OriginalOffset < 0
			}
			if relative {
				err = errors.New("SLO queries cannot use @ start(), @ end() or a negative offset")
			}
			return err
		})
		return err
	default:
		return fmt.Errorf("unknown SLO source %q", cfg.Type)
	}
	return nil
}

func querySlices(ctx context.Context, s *models.SLO, cfg *models.MetricSLIConfig, from, to time.Time, values map[int64]float64) error {
	step := s.BucketDuration()
	if !from.Before(to) {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, promquery.QueryTimeout)
	defer cancel()
	// Every engine evaluates at the right edge. SLO buckets are keyed by their start.
	consume := func(value parser.Value) error {
		matrix, ok := value.(promql.Matrix)
		if !ok {
			return &QueryProblem{errors.New("expected a range query result")}
		}
		for _, series := range matrix {
			if len(series.Histograms) > 0 {
				return &QueryProblem{errors.New("reduce histograms to numbers with histogram_quantile or histogram_avg")}
			}
			for _, p := range series.Floats {
				key := time.UnixMilli(p.T).Add(-step).Unix()
				if _, ok := values[key]; ok {
					if cfg.Type == "traceql" {
						return &QueryProblem{errors.New("the TraceQL query returned multiple values in one slice. Omit by() and use a function that returns one value, such as count_over_time() or quantile_over_time(duration, .95)")}
					}
					return &QueryProblem{errors.New("the query returned multiple values in one slice; aggregate to one value with sum, avg, min or max")}
				}
				values[key] = p.F
			}
		}
		for t, v := range values {
			if math.IsNaN(v) || math.IsInf(v, 0) {
				delete(values, t)
			}
		}
		return nil
	}
	switch cfg.Type {
	case "logql":
		q, err := logquery.ParseDashboardQuery(cfg.Query, step, step)
		if err != nil {
			return err
		}
		req := logquery.MetricRequest{ProjectId: s.ProjectId, Query: q, Text: cfg.Query, Start: from.Add(step), End: to, Step: step}
		err = logquery.RunMetric(ctx, req, func(r logquery.MetricResult) error { return consume(r.Value) })
		var e *logquery.Error
		if errors.As(err, &e) {
			switch e.Type {
			case logquery.ErrorBadData, logquery.ErrorExecution:
				return &QueryProblem{e}
			case logquery.ErrorTimeout:
				return context.DeadlineExceeded
			}
		}
		return err
	case "traceql":
		q, err := tracequery.Parse(cfg.Query)
		if err != nil {
			return err
		}
		result, err := tracequery.Metrics(ctx, tracequery.MetricsRequest{Sparse: true, ProjectId: s.ProjectId, Query: q, Start: from.Add(step), End: to, Step: step})
		var e *tracequery.Error
		if errors.As(err, &e) {
			switch e.Type {
			case tracequery.ErrorBadData, tracequery.ErrorExecution:
				return &QueryProblem{e}
			case tracequery.ErrorTimeout:
				return context.DeadlineExceeded
			}
		}
		if err != nil {
			return err
		}
		return consume(result.PromValue())
	case "promql":
		expr, err := promquery.ParseDashboardQueryAt(cfg.Query, step, step)
		if err != nil {
			return err
		}
		registry, err := promquery.LoadRegistry(ctx, s.ProjectId)
		if err != nil {
			if ctx.Err() != nil {
				return fmt.Errorf("load SLO metric registry: %w", errors.Join(ctx.Err(), err))
			}
			return fmt.Errorf("load SLO metric registry: %w", err)
		}
		req := promquery.Request{ProjectId: s.ProjectId, Expr: expr, Query: promquery.ExpandVariables(cfg.Query, step, step), RequireDistinctCounters: true, Counters: promquery.Counters(registry), Start: from.Add(step), End: to, Step: step}
		err = promquery.Run(ctx, req, func(r promquery.Result) error { return consume(r.Value) })
		var e *promquery.Error
		if errors.As(err, &e) {
			switch e.Type {
			case promquery.ErrorBadData, promquery.ErrorExecution:
				return &QueryProblem{e}
			case promquery.ErrorTimeout:
				return context.DeadlineExceeded
			}
		}
		return err
	default:
		return fmt.Errorf("unknown SLO source %q", cfg.Type)
	}
}
