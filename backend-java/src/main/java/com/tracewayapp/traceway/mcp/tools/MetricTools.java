package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Metrics. */
final class MetricTools {
    static final List<Tool> READ = List.of(
            Tool.of("query_metrics", Effect.READ, """
                    Query time-bucketed metric series (aggregations: avg, sum, count, min, max, rate, last; a \
                    distribution metric, such as a browser web vital or an OTLP histogram, also takes p50, p75, \
                    p90, p95, p99 and good_ratio, and whole_range gives one value for the window, as an alert \
                    over it computes). Request latency percentiles of endpoints come from list_endpoints. Host \
                    metrics from the Traceway OTel Agent live under system.* names and are split by tags: \
                    system.cpu.utilization and system.memory.utilization have one series per state, so filter \
                    with tag_filters {state: idle} (busy CPU is 1 minus idle) or {state: used}, or group by \
                    state; never read them unfiltered. Runtime metrics use the OpenTelemetry names of the \
                    language (jvm.*, go.*, v8js.*, process.runtime.*). An OTLP histogram is a distribution under \
                    its own name; an explicit-bound one also keeps <name>.avg and <name>.count. An unknown name \
                    returns an empty series cleanly, so probing names is safe. A grouped query is cut to the \
                    first 200 groups (alphabetical) and that result carries truncatedGroups: true, while the \
                    top-level intervalMinutes is the bucket size actually used after the server widens it so no \
                    series exceeds 2000 points.""",
                    QueryMetrics.class, QueryMetricsResponse.class, MetricTools::query),
            Tool.passThrough("discover_metrics", Effect.READ, """
                    Discover recorded metric names, types, units and tag keys. Supply both name and key to \
                    discover exact tag values. Empty results mean no observations in this project/time range.""",
                    DiscoverMetrics.class, MetricTools::discover));

    /** The percentiles and {@code good_ratio} read distributions; the API refuses them for a point metric. */
    static final List<String> AGGREGATIONS =
            List.of("avg", "sum", "count", "min", "max", "rate", "last", "p50", "p75", "p90", "p95", "p99", "good_ratio");

    private MetricTools() {}

    @ToolInput
    @GoStruct("mcpserver.queryMetricsIn")
    record QueryMetrics(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Description("""
                    Bucket size in minutes. Default 0 lets the server pick. The server may widen it so no series \
                    exceeds 2000 points; the effective value is returned as intervalMinutes. Read down the \
                    buckets for the step where a value jumps.""")
            long intervalMinutes,
            @Description("One or more metric queries to run over the same window.")
            @Required List<MetricQuery> queries,
            @Description("""
                    Return one value per series for the whole window instead of a time series. Use it for a \
                    percentile over the window (what an alert over that window computes): a window's percentile \
                    cannot be put together from its buckets' percentiles.""")
            boolean wholeRange) {}

    @ToolInput
    @GoStruct("mcpserver.metricQueryIn")
    record MetricQuery(
            @Description("""
                    A PromQL query to evaluate instead of name and aggregation, as a dashboard's PromQL source \
                    does, e.g. sum by (host_name) (rate(http_server_requests[5m])). Names work dotted in quotes \
                    or with underscores. Pass promql or name, not both; aggregation, group_by and threshold do \
                    not apply.""")
            String promql,
            @Description("""
                    Metric name, e.g. system.cpu.utilization, system.memory.utilization, jvm.memory.used, \
                    go.memory.used, browser.web_vital.inp. An OTLP histogram is stored under its own name as a \
                    distribution; an explicit-bound one also keeps <name>.avg and <name>.count.""")
            String name,
            @Description("""
                    avg (default), sum, count, min, max, rate or last. A distribution metric (browser web \
                    vitals, app.* metrics, OTLP histograms) also takes p50, p75, p90, p95, p99 and good_ratio, \
                    and not last; the server answers 422 when the metric does not fit the aggregation. Request \
                    latency percentiles of endpoints still come from list_endpoints.""")
            String aggregation,
            @Description("Exact-match tag filters, e.g. {host: web-1}.") Map<String, String> tagFilters,
            @Description("Tag key to split the series by; without it the series key is __all__.") String groupBy,
            @Description("""
                    good_ratio only: the result is the fraction (0..1) of observations at or under this value. \
                    Rated web vitals have a default.""")
            @Nullable Double threshold) {}

    record QueryMetricsResponse(
            List<MetricQueryResult> results,
            @OmitEmpty long intervalMinutes) {}

    record MetricQueryResult(
            String name,
            String unit,
            Map<String, List<TimeSeriesPoint>> series,
            @OmitEmpty boolean truncatedGroups) {}

    record TimeSeriesPoint(
            OffsetDateTime timestamp,
            double value) {}

    private static QueryMetricsResponse query(ToolCall call, QueryMetrics in) throws ToolException, ApiException {
        String path = in.project.path("/api/metrics/query");
        TimeRangeIn.Window window = in.range.resolve();
        if (in.queries == null || in.queries.isEmpty()) {
            throw ToolException.usage("queries must contain at least one metric query");
        }
        if (in.intervalMinutes < 0) {
            throw ToolException.usage("interval_minutes must be 0 (server default) or positive");
        }
        List<Fields> queries = new ArrayList<>();
        for (MetricQuery query : in.queries) {
            queries.add(query.promql.isEmpty() ? named(query) : promql(query));
        }
        Fields body = new Fields().set("from", window.from()).set("to", window.to())
                .setUnlessEmpty("intervalMinutes", in.intervalMinutes)
                .set("queries", queries)
                .setUnlessEmpty("wholeRange", in.wholeRange);
        return call.api().post(path, body, QueryMetricsResponse.class);
    }

    private static Fields promql(MetricQuery query) throws ToolException {
        if (!query.name.isEmpty() || !query.aggregation.isEmpty() || !query.groupBy.isEmpty() || query.threshold != null) {
            throw ToolException.usage("queries[].promql replaces name, aggregation, group_by and threshold; write them in the query");
        }
        return new Fields().set("type", "promql").set("query", query.promql).set("name", "")
                .setUnlessEmpty("tagFilters", query.tagFilters);
    }

    private static Fields named(MetricQuery query) throws ToolException {
        if (query.name.isEmpty()) {
            throw ToolException.usage("queries[].name or queries[].promql is required");
        }
        String aggregation = ToolCall.oneOf("aggregation", query.aggregation, "avg", AGGREGATIONS);
        if (query.threshold != null && !aggregation.equals("good_ratio")) {
            throw ToolException.usage("threshold only applies to aggregation good_ratio");
        }
        return new Fields().set("name", query.name).set("aggregation", aggregation)
                .setUnlessEmpty("tagFilters", query.tagFilters)
                .setUnlessEmpty("groupBy", query.groupBy)
                .setUnlessEmpty("threshold", query.threshold);
    }

    @ToolInput
    @GoStruct("mcpserver.discoverMetricsIn")
    record DiscoverMetrics(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Description("Metric name for tag-value discovery; requires key.") String name,
            @Description("Tag key for tag-value discovery; requires name.") String key) {}

    private static Map<String, Object> discover(ToolCall call, DiscoverMetrics in) throws ToolException, ApiException {
        String project = in.project.id();
        if (in.name.isEmpty() != in.key.isEmpty()) {
            throw ToolException.usage("supply both name and key for tag-value discovery");
        }
        TimeRangeIn.Window window = in.range.resolve();
        String range = "&from=" + ToolCall.escape(GoJson.formatTime(window.from()))
                + "&to=" + ToolCall.escape(GoJson.formatTime(window.to()));
        if (in.name.isEmpty()) {
            return call.rawGet(ToolCall.in(project, "/api/metrics/discover") + range);
        }
        return call.rawGet(ToolCall.in(project, "/api/metrics/discover/tags") + range
                + "&name=" + ToolCall.escape(in.name) + "&key=" + ToolCall.escape(in.key));
    }
}
