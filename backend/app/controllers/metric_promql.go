package controllers

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"math"
	"net/http"
	"sort"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	"github.com/prometheus/prometheus/promql/parser"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/promquery"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// MetricSourcePromQL is the source type of a widget source that holds a PromQL
// query instead of a metric name and aggregation.
const MetricSourcePromQL = "promql"

// loadMetricRegistry reads the registry within ctx's deadline: the read changes
// nothing, so a query that timed out or was abandoned need not wait for the main
// DB's connection.
func loadMetricRegistry(ctx context.Context, projectId uuid.UUID) ([]*models.MetricRegistry, error) {
	return db.ExecuteCancellableTransaction(ctx, func(tx *sql.Tx) ([]*models.MetricRegistry, error) {
		return transactional.MetricRegistryRepository.FindByProject(tx, projectId)
	})
}

func registryCounters(registry []*models.MetricRegistry) map[string]bool {
	counters := make(map[string]bool)
	for _, r := range registry {
		if r.MetricType == models.MetricTypeCounter {
			counters[r.Name] = true
		}
	}
	return counters
}

// promSeriesKey names a series of a PromQL result in a widget's legend.
func promSeriesKey(lset labels.Labels) string {
	if lset.IsEmpty() {
		return "__all__"
	}
	return lset.String()
}

// queryPromQLSeries evaluates a widget's PromQL source over the request's range,
// one point per interval, or once at the end of the range for wholeRange. It
// reports a problem to show the user, or an error. A NaN or infinite value has
// no JSON number, so such a point is left out, and a series left with none.
func queryPromQLSeries(ctx context.Context, projectId uuid.UUID, q MetricQueryItem, req MetricQueryRequest, counters map[string]bool) (map[string][]models.TimeSeriesPoint, bool, int, string, error) {
	interval := time.Duration(req.IntervalMinutes) * time.Minute
	rng := req.To.Sub(req.From)
	expr, err := promquery.ParseDashboardQueryAt(q.Query, interval, rng)
	if err != nil {
		return nil, false, http.StatusUnprocessableEntity, "PromQL: " + err.Error(), nil
	}
	preq := promquery.Request{ProjectId: projectId, Query: promquery.ExpandVariables(q.Query, interval, rng), Expr: expr, TagFilters: q.TagFilters, Counters: counters, Start: req.To, End: req.To}
	if !req.WholeRange {
		preq.Step = interval
		preq.Start = truncateUnix(req.From, interval)
		preq.End = truncateUnix(req.To, interval)
		if preq.End.Before(preq.Start) {
			preq.End = preq.Start
		}
	}

	var series map[string][]models.TimeSeriesPoint
	var seriesLabels map[string]labels.Labels
	var problem string
	err = promquery.Run(ctx, preq, func(res promquery.Result) error {
		series, seriesLabels, problem = widgetSeries(res.Value, req.WholeRange)
		return nil
	})
	if err != nil {
		var perr *promquery.Error
		if !errors.As(err, &perr) {
			return nil, false, http.StatusInternalServerError, "", err
		}
		switch perr.Type {
		case promquery.ErrorBadData, promquery.ErrorExecution:
			return nil, false, http.StatusUnprocessableEntity, "PromQL: " + perr.Error(), nil
		case promquery.ErrorTimeout:
			return nil, false, http.StatusGatewayTimeout, perr.Error(), nil
		case promquery.ErrorCanceled:
			return nil, false, statusClientClosedRequest, "the request was canceled", nil
		default:
			return nil, false, http.StatusInternalServerError, "", perr
		}
	}
	if problem != "" {
		return nil, false, http.StatusUnprocessableEntity, problem, nil
	}

	series, truncated := limitWidgetSeries(series, seriesLabels, req.hideQueryText)
	return series, truncated, 0, "", nil
}

// widgetSeries turns the result of a widget's query into its series, keyed by
// their labels, or reports why a widget cannot show it.
func widgetSeries(value parser.Value, wholeRange bool) (map[string][]models.TimeSeriesPoint, map[string]labels.Labels, string) {
	series := make(map[string][]models.TimeSeriesPoint)
	seriesLabels := make(map[string]labels.Labels)
	switch v := value.(type) {
	case promql.Matrix:
		if wholeRange {
			return nil, nil, rangeVectorProblem
		}
		for _, s := range v {
			if len(s.Histograms) > 0 {
				return nil, nil, histogramResultProblem
			}
			points := make([]models.TimeSeriesPoint, 0, len(s.Floats))
			for _, p := range s.Floats {
				if finite(p.F) {
					points = append(points, models.TimeSeriesPoint{Timestamp: time.UnixMilli(p.T).UTC(), Value: p.F})
				}
			}
			if len(points) == 0 {
				continue
			}
			key := promSeriesKey(s.Metric)
			series[key] = points
			seriesLabels[key] = s.Metric.Copy()
		}
	case promql.Vector:
		for _, s := range v {
			if s.H != nil {
				return nil, nil, histogramResultProblem
			}
			if !finite(s.F) {
				continue
			}
			key := promSeriesKey(s.Metric)
			series[key] = []models.TimeSeriesPoint{{Timestamp: time.UnixMilli(s.T).UTC(), Value: s.F}}
			seriesLabels[key] = s.Metric.Copy()
		}
	case promql.Scalar:
		if finite(v.V) {
			series["__all__"] = []models.TimeSeriesPoint{{Timestamp: time.UnixMilli(v.T).UTC(), Value: v.V}}
		}
	default:
		return nil, nil, fmt.Sprintf("the query returns a %s; a widget needs a number per series", value.Type())
	}
	return series, seriesLabels, ""
}

// limitWidgetSeries keeps the first metricQueryMaxGroups series, and for a viewer
// who must not see the query, names them by the labels that tell them apart.
func limitWidgetSeries(series map[string][]models.TimeSeriesPoint, seriesLabels map[string]labels.Labels, hideQueryText bool) (map[string][]models.TimeSeriesPoint, bool) {
	truncated := false
	if len(series) > metricQueryMaxGroups {
		keys := make([]string, 0, len(series))
		for k := range series {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys[metricQueryMaxGroups:] {
			delete(series, k)
		}
		truncated = true
	}
	if hideQueryText {
		series = keyByVaryingLabels(series, seriesLabels)
	}
	return series, truncated
}

func finite(f float64) bool {
	return !math.IsNaN(f) && !math.IsInf(f, 0)
}

// keyByVaryingLabels names each series by the labels whose values differ between
// the series, for a viewer who must not see the query: a label every series
// shares is one the query's matchers pinned, such as account="acme", and naming
// it would show the saved filter. A metric source shows only its group-by values
// for the same reason.
func keyByVaryingLabels(series map[string][]models.TimeSeriesPoint, lsets map[string]labels.Labels) map[string][]models.TimeSeriesPoint {
	if len(series) == 0 {
		return series
	}
	values := map[string]map[string]bool{}
	for key := range series {
		lsets[key].Range(func(l labels.Label) {
			if values[l.Name] == nil {
				values[l.Name] = map[string]bool{}
			}
			values[l.Name][l.Value] = true
		})
	}
	varying := map[string]bool{}
	for name, vals := range values {
		// A label missing from some series varies too.
		present := 0
		for key := range series {
			if lsets[key].Has(name) {
				present++
			}
		}
		if len(vals) > 1 || present < len(series) {
			varying[name] = true
		}
	}
	out := make(map[string][]models.TimeSeriesPoint, len(series))
	for key, points := range series {
		b := labels.NewBuilder(lsets[key])
		lsets[key].Range(func(l labels.Label) {
			if !varying[l.Name] {
				b.Del(l.Name)
			}
		})
		out[promSeriesKey(b.Labels())] = points
	}
	return out
}

// truncateUnix aligns a time to the interval counted from the Unix epoch, as the
// metric queries bucket their charts.
func truncateUnix(t time.Time, interval time.Duration) time.Time {
	ms := interval.Milliseconds()
	return time.UnixMilli(t.UnixMilli() / ms * ms).UTC()
}

// statusClientClosedRequest is the status Prometheus and nginx answer a request
// whose client went away with.
const statusClientClosedRequest = 499

const rangeVectorProblem = "the query returns a range vector; a widget needs a number per series, for example rate(metric[5m]) instead of metric[5m]"

const histogramResultProblem = "the query returns native histograms; reduce them to numbers, for example with histogram_quantile(0.95, sum(rate(metric[$__rate_interval])))"

// validPromQLSource reports why a widget's PromQL source cannot be saved.
func validPromQLSource(query string) string {
	if strings.TrimSpace(query) == "" {
		return "a PromQL source needs a query"
	}
	expr, err := promquery.ParseDashboardQuery(query)
	if err != nil {
		return "PromQL: " + err.Error()
	}
	if t := expr.Type(); t != parser.ValueTypeVector && t != parser.ValueTypeScalar {
		if t == parser.ValueTypeMatrix {
			return "PromQL: " + rangeVectorProblem
		}
		return fmt.Sprintf("PromQL: the query returns a %s; a widget needs a number per series", t)
	}
	return ""
}
