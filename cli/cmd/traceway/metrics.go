package main

import (
	"fmt"
	"sort"
	"strings"

	"github.com/spf13/cobra"

	"github.com/tracewayapp/traceway/cli/v2/internal/appdir"
	"github.com/tracewayapp/traceway/cli/v2/internal/output"
	"github.com/tracewayapp/traceway/cli/v2/pkg/client"
)

func newMetricsCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "metrics",
		Short: "Query metric time series",
	}
	cmd.AddCommand(newMetricsQueryCmd(), newMetricsDiscoverCmd())
	return cmd
}

func newMetricsQueryCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "query",
		Short: "Query a single metric over time",
		RunE:  runMetricsQuery,
	}
	addTimeRangeFlags(cmd)
	cmd.Flags().String("name", "", "Metric name (this or --promql is required)")
	cmd.Flags().String("promql", "", "A PromQL query to evaluate instead of a metric and aggregation, as a dashboard's PromQL source does")
	cmd.Flags().String("aggregation", "avg", "Aggregation: "+strings.Join(client.MetricAggregations, ", ")+". Use percentiles and good_ratio with distribution metrics. Use last with point metrics.")
	cmd.Flags().Float64("threshold", 0, "good_ratio only: the share of observations at or under this value (rated web vitals have a default)")
	cmd.Flags().Bool("whole-range", false, "One value per series for the whole range, as an alert over that window computes it, instead of a time series")
	cmd.Flags().StringSlice("tag", nil, "Tag filter as key=value (repeatable)")
	cmd.Flags().String("group-by", "", "Tag to group series by")
	cmd.Flags().Int("interval-minutes", 0, "Time bucket size in minutes (0 = auto)")
	return cmd
}

func runMetricsQuery(cmd *cobra.Command, _ []string) error {
	ctx := cmd.Context()
	mode := output.ResolveMode(flagOutput, output.StdoutIsTerminal())

	sess, err := loadSession()
	if err != nil {
		return renderSessionError(cmd.ErrOrStderr(), mode, err)
	}
	tr, err := resolveTimeRange(cmd)
	if err != nil {
		return renderTimeRangeError(cmd.ErrOrStderr(), mode, err)
	}

	name, _ := cmd.Flags().GetString("name")
	promql, _ := cmd.Flags().GetString("promql")
	promql = strings.TrimSpace(promql)
	if (name == "") == (promql == "") {
		return renderUsageError(cmd.ErrOrStderr(), mode, "pass --name or --promql",
			appdir.Binary+" metrics query --name <metric-name>  or  "+appdir.Binary+" metrics query --promql '<query>'")
	}
	if promql != "" {
		for _, flag := range []string{"aggregation", "threshold", "group-by"} {
			if cmd.Flags().Changed(flag) {
				return renderUsageError(cmd.ErrOrStderr(), mode, "--"+flag+" does not apply to --promql: write it in the query",
					appdir.Binary+" metrics query --promql 'sum by (host_name) (rate(http_server_requests[5m]))'")
			}
		}
	}
	agg, _ := cmd.Flags().GetString("aggregation")
	if err := validateEnumFlag("--aggregation", agg, client.MetricAggregations); err != nil {
		return renderUsageError(cmd.ErrOrStderr(), mode, err.Error(),
			enumFlagHint(appdir.Binary+" metrics query", "--aggregation", client.MetricAggregations))
	}
	var threshold *float64
	if cmd.Flags().Changed("threshold") {
		if agg != "good_ratio" {
			return renderUsageError(cmd.ErrOrStderr(), mode, "--threshold only applies to --aggregation good_ratio",
				appdir.Binary+" metrics query --name <metric> --aggregation good_ratio --threshold <value>")
		}
		v, _ := cmd.Flags().GetFloat64("threshold")
		threshold = &v
	}
	wholeRange, _ := cmd.Flags().GetBool("whole-range")
	groupBy, _ := cmd.Flags().GetString("group-by")
	intervalMin, _ := cmd.Flags().GetInt("interval-minutes")
	tags, _ := cmd.Flags().GetStringSlice("tag")

	tagFilters, err := parseTagFilters(tags)
	if err != nil {
		return renderUsageError(cmd.ErrOrStderr(), mode, err.Error(),
			"use --tag key=value (repeatable)")
	}

	c := sess.Client()
	resp, err := c.QueryMetrics(ctx, sess.ProjectID, client.QueryMetricsRequest{
		TimeRange:       tr,
		IntervalMinutes: intervalMin,
		WholeRange:      wholeRange,
		Queries:         []client.MetricQueryItem{metricQueryItem(name, promql, agg, tagFilters, groupBy, threshold)},
	})
	if err != nil {
		return renderAPIError(cmd.ErrOrStderr(), mode, err, false)
	}

	switch mode {
	case output.ModeJSON:
		return output.RenderJSON(cmd.OutOrStdout(), resp, output.ParseFieldsFlag(flagFields))
	case output.ModeYAML:
		return output.RenderYAML(cmd.OutOrStdout(), resp, output.ParseFieldsFlag(flagFields))
	default:
		// Summary table — for actual time-series data, --output json is recommended.
		tw := output.NewTabWriter(cmd.OutOrStdout())
		_, _ = fmt.Fprintln(tw, "METRIC\tUNIT\tGROUP\tPOINTS\tLATEST")
		for _, r := range resp.Results {
			if len(r.Series) == 0 {
				_, _ = fmt.Fprintf(tw, "%s\t%s\t-\t0\t-\n", r.Name, pickStr(r.Unit, "-"))
				continue
			}
			groups := make([]string, 0, len(r.Series))
			for group := range r.Series {
				groups = append(groups, group)
			}
			sort.Strings(groups)
			for _, group := range groups {
				pts := r.Series[group]
				latest := "-"
				if len(pts) > 0 {
					latest = fmt.Sprintf("%g", pts[len(pts)-1].Value)
				}
				_, _ = fmt.Fprintf(tw, "%s\t%s\t%s\t%d\t%s\n", r.Name, pickStr(r.Unit, "-"), group, len(pts), latest)
			}
			if r.TruncatedGroups {
				_, _ = fmt.Fprintf(tw, "%s\t%s\t(more groups not shown)\t-\t-\n", r.Name, pickStr(r.Unit, "-"))
			}
		}
		return tw.Flush()
	}
}

// parseTagFilters parses ["k=v", "x=y"] into {"k":"v","x":"y"}. Returns an
// error if any element is malformed.
func parseTagFilters(in []string) (map[string]string, error) {
	if len(in) == 0 {
		return nil, nil
	}
	out := make(map[string]string, len(in))
	for _, item := range in {
		k, v, ok := strings.Cut(item, "=")
		if !ok || k == "" {
			return nil, fmt.Errorf("invalid --tag %q: expected key=value", item)
		}
		out[k] = v
	}
	return out, nil
}

func metricQueryItem(name, promql, agg string, tagFilters map[string]string, groupBy string, threshold *float64) client.MetricQueryItem {
	if promql != "" {
		return client.MetricQueryItem{Type: "promql", Query: promql, TagFilters: tagFilters}
	}
	return client.MetricQueryItem{Name: name, Aggregation: agg, TagFilters: tagFilters, GroupBy: groupBy, Threshold: threshold}
}
