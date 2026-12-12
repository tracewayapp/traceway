package logquery

import (
	"errors"
	"fmt"
	"regexp"
	"strings"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/promquery"
)

var autoVariable = regexp.MustCompile(`\$(__auto\b|\{__auto\})`)
var dashboardVariable = regexp.MustCompile(`\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*`)

// ExpandVariables replaces the Grafana variables a dashboard query may use with
// the dashboard's interval and range: PromQL's, and $__auto, which Grafana's Loki
// data source sets to the interval.
func ExpandVariables(query string, interval, rng time.Duration) string {
	query = autoVariable.ReplaceAllLiteralString(query, "$__interval")
	return promquery.ExpandVariables(query, interval, rng)
}

// ParseDashboardQuery parses a dashboard query with its variables expanded for
// an interval and range. A widget charts numbers, so it must be a metric query.
func ParseDashboardQuery(query string, interval, rng time.Duration) (*MetricQuery, error) {
	if len(query) > MaxQueryLength {
		return nil, badData(errors.New("the query is too long"))
	}
	q, err := Parse(ExpandVariables(query, interval, rng))
	if err != nil {
		if strings.Contains(err.Error(), "variable the client should have replaced") {
			return nil, errors.New("a dashboard query can use $__interval, $__auto, $__rate_interval and $__range, and no other variable")
		}
		return nil, err
	}
	if q.Log != nil {
		return nil, errors.New("a widget charts numbers, so its query must be a metric query, such as sum(count_over_time({service_name=\"api\"}[$__auto]))")
	}
	for _, agg := range q.Metric.Aggs {
		for _, matcher := range agg.Expr.Matchers {
			if v := dashboardVariable.FindString(matcher.Value); v != "" {
				return nil, fmt.Errorf("unknown dashboard variable %s in %s", v, matcher.Name)
			}
		}
		for _, stage := range agg.Expr.Stages {
			if filter, ok := stage.(*LineFilterStage); ok {
				for _, value := range filter.Values {
					if v := dashboardVariable.FindString(value); v != "" {
						return nil, fmt.Errorf("unknown dashboard variable %s in line filter", v)
					}
				}
			}
		}
	}
	return q.Metric, nil
}

// Signed embed filters name original attributes. Escaping a key or choosing
// one scope when two disagree could admit another account's records.
func matchesTags(r *models.LogRecord, filters map[string]string) bool {
	for key, want := range filters {
		if key == "server_name" {
			if r.ServiceName != want {
				return false
			}
			continue
		}
		found := false
		for _, attrs := range []map[string]string{r.ResourceAttributes, r.LogAttributes, r.ScopeAttributes} {
			if value, ok := attrs[key]; ok {
				if value != want {
					return false
				}
				found = true
			}
		}
		if !found {
			return false
		}
	}
	return true
}
