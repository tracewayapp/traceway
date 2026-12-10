package promquery

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/prometheus/common/model"
	"github.com/prometheus/prometheus/promql/parser"
)

// scrapeInterval stands in for Prometheus' scrape interval in $__rate_interval:
// OpenTelemetry SDKs export metrics every 60 seconds by default.
const scrapeInterval = time.Minute

// ExpandVariables replaces the Grafana variables a dashboard query may use with
// the dashboard's interval and range, as Grafana does before it sends a query.
func ExpandVariables(query string, interval, rng time.Duration) string {
	rateInterval := max(interval+scrapeInterval, 4*scrapeInterval)
	ms := func(d time.Duration) string { return strconv.FormatInt(d.Milliseconds(), 10) }
	// The longer names go first: a replacer matches at the earliest position, then
	// the first pattern listed.
	return strings.NewReplacer(
		"${__rate_interval_ms}", ms(rateInterval),
		"$__rate_interval_ms", ms(rateInterval),
		"${__rate_interval}", promDuration(rateInterval),
		"$__rate_interval", promDuration(rateInterval),
		"${__interval_ms}", ms(interval),
		"$__interval_ms", ms(interval),
		"${__interval}", promDuration(interval),
		"$__interval", promDuration(interval),
		"${__range_ms}", ms(rng),
		"$__range_ms", ms(rng),
		"${__range_s}", strconv.FormatInt(int64(rng.Seconds()), 10),
		"$__range_s", strconv.FormatInt(int64(rng.Seconds()), 10),
		"${__range}", promDuration(rng),
		"$__range", promDuration(rng),
	).Replace(query)
}

func promDuration(d time.Duration) string {
	return model.Duration(max(d.Round(time.Second), time.Second)).String()
}

var variableRe = regexp.MustCompile(`\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*`)

// ParseDashboardQuery parses a dashboard query with its variables expanded. A
// query that still holds a $ uses a variable Traceway does not have, such as a
// Grafana template variable.
func ParseDashboardQuery(query string) (parser.Expr, error) {
	if len(query) > MaxQueryLength {
		return nil, fmt.Errorf("the query is %d bytes long; a query may be at most %d", len(query), MaxQueryLength)
	}
	expanded := ExpandVariables(query, time.Minute, time.Hour)
	if v := variableRe.FindString(expanded); v != "" {
		return nil, fmt.Errorf("$%s is not a variable a dashboard has; use $__interval, $__rate_interval or $__range", strings.TrimLeft(v, "${["))
	}
	return ParseExpr(expanded)
}
