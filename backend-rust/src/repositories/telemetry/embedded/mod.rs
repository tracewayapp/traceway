//! What SQLite and DuckDB both understand and ClickHouse does not.

pub mod ai_conversations;
pub mod attributes;
pub mod charts;
pub mod grouped;
pub mod issues;
pub mod log_record_logql;
pub mod logs;
pub mod metric_exemplars;
pub mod metric_histograms;
pub mod metric_names;
pub mod metric_points;
pub mod metric_rollup_repair;
pub mod metric_series;
pub mod otel_span_traceql;
pub mod profiles;
pub mod run_groups;
pub mod runs;
pub mod session_recording_reasons;
pub mod sessions;
pub mod slo_buckets;
pub mod span_graph;
pub mod suggestions;
