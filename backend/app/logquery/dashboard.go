package logquery

import (
	"errors"
	"sort"
	"strings"
	"time"

	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/promquery"
)

// ExpandVariables replaces the Grafana variables a dashboard query may use with
// the dashboard's interval and range: PromQL's, and $__auto, which Grafana's Loki
// data source sets to the interval.
func ExpandVariables(query string, interval, rng time.Duration) string {
	query = strings.NewReplacer("${__auto}", "$__interval", "$__auto", "$__interval").Replace(query)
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
	return q.Metric, nil
}

// AddFilters adds an equality matcher per filter to every stream selector of the
// query. A dashboard's instance filter names a service as server_name, which is
// the service_name of its logs; any other key is matched as an escaped label.
func (q *MetricQuery) AddFilters(filters map[string]string) {
	keys := make([]string, 0, len(filters))
	for k := range filters {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, agg := range q.Aggs {
		for _, k := range keys {
			name := escapeLabel(k)
			if k == "server_name" {
				name = LabelServiceName
			}
			agg.Expr.Matchers = append(agg.Expr.Matchers, labels.MustNewMatcher(labels.MatchEqual, name, filters[k]))
		}
	}
}
