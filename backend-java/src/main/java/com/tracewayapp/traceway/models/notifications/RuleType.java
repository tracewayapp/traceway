package com.tracewayapp.traceway.models.notifications;

/** What an alert rule watches. Ingest and the monitors trigger some of them, the evaluator polls the others. */
public final class RuleType {
    public static final String ERROR_RATE_THRESHOLD = "error_rate_threshold";
    public static final String ENDPOINT_P95_THRESHOLD = "endpoint_p95_threshold";
    public static final String ENDPOINT_P99_THRESHOLD = "endpoint_p99_threshold";
    public static final String APDEX_DROP = "apdex_drop";
    public static final String METRIC_THRESHOLD = "metric_threshold";
    public static final String METRIC_RELEASE_REGRESSION = "metric_release_regression";
    public static final String NO_DATA = "no_data";
    public static final String ERROR_COUNT_THRESHOLD = "error_count_threshold";
    public static final String TASK_DURATION_THRESHOLD = "task_duration_threshold";
    public static final String TASK_FAILURE_RATE = "task_failure_rate";
    public static final String THROUGHPUT_DROP = "throughput_drop";
    public static final String ENDPOINT_ERROR_RATE = "endpoint_error_rate";
    public static final String NEW_ERROR = "new_error";
    public static final String ERROR_REGRESSION = "error_regression";
    public static final String IMPACT_SCORE_CRITICAL = "impact_score_critical";
    public static final String IMPACT_SCORE_HIGH = "impact_score_high";
    public static final String IMPACT_SCORE_MEDIUM = "impact_score_medium";
    public static final String AI_TRACE_COST = "ai_trace_cost";
    public static final String AI_CONVERSATION_COST = "ai_conversation_cost";
    public static final String AI_FLAGGED_CONTENT = "ai_flagged_content";
    public static final String CHECK_DOWN = "check_down";
    public static final String SLO_BURN_RATE = "slo_burn_rate";
    public static final String SLO_BUDGET_CONSUMED = "slo_budget_consumed";

    private RuleType() {}
}
