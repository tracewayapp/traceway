package controllers

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/logquery"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// MetricSourceLogQL is the source type of a widget source that holds a LogQL
// metric query, which counts or measures log lines.
const MetricSourceLogQL = "logql"

// isQuerySource reports whether a widget source holds a query, PromQL, LogQL
// or TraceQL, instead of a metric name and aggregation.
func isQuerySource(sourceType string) bool {
	return sourceType == MetricSourcePromQL || sourceType == MetricSourceLogQL || sourceType == MetricSourceTraceQL
}

// validQuerySource reports why a widget's query source cannot be saved.
func validQuerySource(sourceType, query string) string {
	switch sourceType {
	case MetricSourceLogQL:
		return validLogQLSource(query)
	case MetricSourceTraceQL:
		return validTraceQLSource(query)
	}
	return validPromQLSource(query)
}

func validLogQLSource(query string) string {
	if strings.TrimSpace(query) == "" {
		return "a LogQL source needs a query"
	}
	if _, err := logquery.ParseDashboardQuery(query, time.Minute, time.Hour); err != nil {
		return "LogQL: " + err.Error()
	}
	return ""
}

// queryLogQLSeries evaluates a widget's LogQL source as queryPromQLSeries does
// a PromQL one. The source's tag filters, the dashboard's instance filter and a
// shared dashboard's signed filters, are added to every stream selector.
func queryLogQLSeries(ctx context.Context, projectId uuid.UUID, q MetricQueryItem, req MetricQueryRequest) (map[string][]models.TimeSeriesPoint, bool, int, string, error) {
	interval := time.Duration(req.IntervalMinutes) * time.Minute
	rng := req.To.Sub(req.From)
	if rng > logquery.MaxRange {
		return nil, false, http.StatusUnprocessableEntity, "LogQL: the query range exceeds 721 hours", nil
	}
	if req.WholeRange {
		interval = rng
	}
	mq, err := logquery.ParseDashboardQuery(q.Query, interval, rng)
	if err != nil {
		return nil, false, http.StatusUnprocessableEntity, "LogQL: " + err.Error(), nil
	}
	lreq := logquery.MetricRequest{TagFilters: q.TagFilters, ProjectId: projectId, Query: mq, Text: q.Query, Start: req.To, End: req.To}
	if !req.WholeRange {
		lreq.Step = interval
		// LogQL samples look backwards. End at the requested time so the
		// latest logs appear even before the next aligned chart tick.
		lreq.Start = req.To.Add(-rng.Truncate(interval))
	}

	var series map[string][]models.TimeSeriesPoint
	var seriesLabels map[string]labels.Labels
	var problem string
	err = logquery.RunMetric(ctx, lreq, func(res logquery.MetricResult) error {
		series, seriesLabels, problem = widgetSeries(res.Value, req.WholeRange)
		// Evaluate through To, but label each bucket on the same grid as
		// PromQL and metric sources so mixed widgets stack by timestamp.
		if !req.WholeRange {
			for _, points := range series {
				for i := range points {
					points[i].Timestamp = truncateUnix(points[i].Timestamp, interval)
				}
			}
		}
		return nil
	})
	if err != nil {
		var qerr *logquery.Error
		if !errors.As(err, &qerr) {
			return nil, false, http.StatusInternalServerError, "", err
		}
		switch qerr.Type {
		case logquery.ErrorBadData, logquery.ErrorExecution:
			return nil, false, http.StatusUnprocessableEntity, "LogQL: " + qerr.Error(), nil
		case logquery.ErrorTimeout:
			return nil, false, http.StatusGatewayTimeout, qerr.Error(), nil
		case logquery.ErrorCanceled:
			return nil, false, statusClientClosedRequest, "the request was canceled", nil
		default:
			return nil, false, http.StatusInternalServerError, "", qerr
		}
	}
	if problem != "" {
		return nil, false, http.StatusUnprocessableEntity, problem, nil
	}
	series, truncated := limitWidgetSeries(series, seriesLabels, req.hideQueryText)
	return series, truncated, 0, "", nil
}
