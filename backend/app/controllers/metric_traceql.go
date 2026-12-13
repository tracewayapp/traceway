package controllers

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
)

// MetricSourceTraceQL is the source type of a widget source that holds a TraceQL
// metrics query, which counts or measures spans.
const MetricSourceTraceQL = "traceql"

func validTraceQLSource(query string) string {
	if strings.TrimSpace(query) == "" {
		return "a TraceQL source needs a query"
	}
	q, err := tracequery.Parse(query)
	if err != nil {
		return "TraceQL: " + err.Error()
	}
	if q.Metrics == nil {
		return "TraceQL: a widget needs a metrics query, such as { } | rate() by (resource.service.name)"
	}
	return ""
}

// queryTraceQLSeries evaluates a widget's TraceQL source as queryLogQLSeries
// does a LogQL one. The tag filters, the dashboard's instance filter and a
// shared dashboard's signed filters, are added to every spanset filter.
func queryTraceQLSeries(ctx context.Context, projectId uuid.UUID, q MetricQueryItem, req MetricQueryRequest) (map[string][]models.TimeSeriesPoint, bool, int, string, error) {
	interval := time.Duration(req.IntervalMinutes) * time.Minute
	rng := req.To.Sub(req.From)
	if rng > tracequery.MaxRange {
		return nil, false, http.StatusUnprocessableEntity, "TraceQL: the query range exceeds 721 hours", nil
	}
	if problem := validTraceQLSource(q.Query); problem != "" {
		return nil, false, http.StatusUnprocessableEntity, problem, nil
	}
	parsed, _ := tracequery.Parse(q.Query)
	treq := tracequery.MetricsRequest{ProjectId: projectId, Query: parsed.WithTagFilters(q.TagFilters), Start: req.From, End: req.To}
	if !req.WholeRange {
		treq.Step = interval
		// Samples look backwards, as LogQL's do: end at the requested time so the
		// latest spans appear before the next aligned chart tick.
		treq.Start = req.To.Add(-rng.Truncate(interval))
	}
	result, err := tracequery.Metrics(ctx, treq)
	if err != nil {
		var qerr *tracequery.Error
		if !errors.As(err, &qerr) {
			return nil, false, http.StatusInternalServerError, "", err
		}
		switch qerr.Type {
		case tracequery.ErrorBadData, tracequery.ErrorExecution:
			return nil, false, http.StatusUnprocessableEntity, "TraceQL: " + qerr.Error(), nil
		case tracequery.ErrorTimeout:
			return nil, false, http.StatusGatewayTimeout, qerr.Error(), nil
		case tracequery.ErrorCanceled:
			return nil, false, statusClientClosedRequest, "the request was canceled", nil
		default:
			return nil, false, http.StatusInternalServerError, "", qerr
		}
	}
	var series map[string][]models.TimeSeriesPoint
	var seriesLabels map[string]labels.Labels
	var problem string
	series, seriesLabels, problem = widgetSeries(result.PromValue(), req.WholeRange)
	if problem != "" {
		return nil, false, http.StatusUnprocessableEntity, problem, nil
	}
	if !req.WholeRange {
		for _, points := range series {
			for i := range points {
				points[i].Timestamp = truncateUnix(points[i].Timestamp, interval)
			}
		}
	}
	series, truncated := limitWidgetSeries(series, seriesLabels, req.hideQueryText)
	return series, truncated, 0, "", nil
}
