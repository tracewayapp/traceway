//! The telemetry store: what applications sent. `store` is the folder of the database this build
//! uses. It holds what only that database understands, and every folder has the same names in it.

#[cfg(feature = "pgch")]
#[path = "clickhouse/mod.rs"]
mod store;
#[cfg(feature = "duckdb")]
#[path = "duckdb/mod.rs"]
mod store;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
#[path = "sqlite/mod.rs"]
mod store;

#[cfg(not(feature = "pgch"))]
mod embedded;

pub mod activity;
pub mod ai_conversations;
pub mod ai_traces;
pub mod ai_users;
pub mod attributes;
pub mod charts;
pub mod check_results;
pub mod endpoint_chart;
pub mod endpoints;
pub mod expiry;
pub mod fields;
pub mod fired_notifications;
pub mod grouped;
pub mod issue_owners;
pub mod issues;
pub mod legacy_traces;
pub mod log_level;
pub mod log_record_logql;
pub mod logs;
pub mod metric_exemplars;
pub mod metric_histogram_hours;
pub mod metric_histograms;
pub mod metric_names;
pub mod metric_points;
pub mod metric_rollup_repair;
pub mod metric_samples;
pub mod metric_series;
pub mod otel_span_traceql;
pub mod profiles;
pub mod project_snapshots;
pub mod quantiles;
pub mod run_groups;
#[cfg(any(feature = "duckdb", feature = "pgch"))]
mod run_groups_query;
pub mod runs;
pub mod scope;
pub mod servers;
pub mod service_map;
pub mod session_recording_reasons;
pub mod session_recordings;
pub mod session_timeline;
pub mod sessions;
pub mod slo_buckets;
pub mod slo_counts;
pub mod slow_endpoints;
pub mod span_graph;
pub mod span_scope;
pub mod span_search;
pub mod spans;
pub mod suggestions;
pub mod tasks;
pub mod trace_exceptions;
pub mod trace_nodes;
pub mod traces;
pub mod visitor_paths;
pub mod volume;
