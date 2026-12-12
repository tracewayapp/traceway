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

// variableRefRe finds the $name and ${name} references Grafana interpolates. The
// name runs to the end of the word, so $__range_ms_test is one unknown variable,
// never $__range_ms followed by text.
var variableRefRe = regexp.MustCompile(`\$(?:\{(\w+)\}|(\w+))`)

// ExpandVariables replaces the Grafana variables a dashboard query may use with
// the dashboard's interval and range, as Grafana does before it sends a query.
// Any other reference is left as written.
func ExpandVariables(query string, interval, rng time.Duration) string {
	rateInterval := max(interval+scrapeInterval, 4*scrapeInterval)
	ms := func(d time.Duration) string { return strconv.FormatInt(d.Milliseconds(), 10) }
	values := map[string]string{
		"__rate_interval_ms": ms(rateInterval),
		"__rate_interval":    promDuration(rateInterval),
		"__interval_ms":      ms(interval),
		"__interval":         promDuration(interval),
		"__range_ms":         ms(rng),
		"__range_s":          strconv.FormatInt(int64(rng.Seconds()), 10),
		"__range":            promDuration(rng),
	}
	return variableRefRe.ReplaceAllStringFunc(query, func(ref string) string {
		if v, ok := values[strings.Trim(ref, "${}")]; ok {
			return v
		}
		return ref
	})
}

func promDuration(d time.Duration) string {
	return model.Duration(max(d.Truncate(time.Millisecond), time.Millisecond)).String()
}

var variableRe = regexp.MustCompile(`\$\{?[A-Za-z_]\w*|\[\[[A-Za-z_]\w*`)

func variableError(ref string) error {
	return fmt.Errorf("$%s is not a variable a dashboard has; use $__interval, $__rate_interval or $__range", strings.TrimLeft(ref, "${["))
}

// ParseDashboardQuery parses a dashboard query with its variables expanded, to
// check it before it is saved.
func ParseDashboardQuery(query string) (parser.Expr, error) {
	return ParseDashboardQueryAt(query, time.Minute, time.Hour)
}

// ParseDashboardQueryAt parses a dashboard query with its variables expanded for
// an interval and range. A variable Traceway does not have, such as a Grafana
// template variable, is an error, except in the replacement of label_replace,
// where $1 and ${name} name the regular expression's groups.
//
// The length limit applies to the query as written: an expansion only puts
// numbers and durations where the variables were, which adds no nesting, and a
// long range ($__range of 400d1h1m1s) may take more room than its name.
func ParseDashboardQueryAt(query string, interval, rng time.Duration) (parser.Expr, error) {
	if len(query) > MaxQueryLength {
		return nil, fmt.Errorf("the query is %d bytes long; a query may be at most %d", len(query), MaxQueryLength)
	}
	expanded := ExpandVariables(query, interval, rng)
	expr, err := promParser.ParseExpr(expanded)
	if err != nil {
		if v := variableRe.FindString(expanded); v != "" {
			return nil, variableError(v)
		}
		return nil, err
	}
	if v := variableInExpr(expr); v != "" {
		return nil, variableError(v)
	}
	return expr, nil
}

// variableInExpr returns the first variable reference left in a parsed query's
// strings: label matchers and string arguments, the only places a $ can parse.
func variableInExpr(expr parser.Expr) string {
	var found string
	parser.Inspect(expr, func(node parser.Node, path []parser.Node) error {
		if found != "" {
			return nil
		}
		switch n := node.(type) {
		case *parser.VectorSelector:
			for _, m := range n.LabelMatchers {
				if v := variableRe.FindString(m.Name + " " + m.Value); v != "" {
					found = v
					return nil
				}
			}
		case *parser.StringLiteral:
			if len(path) > 0 {
				if call, ok := path[len(path)-1].(*parser.Call); ok && call.Func.Name == "label_replace" && len(call.Args) > 2 && call.Args[2] == parser.Expr(n) {
					return nil
				}
			}
			found = variableRe.FindString(n.Val)
		}
		return nil
	})
	return found
}
