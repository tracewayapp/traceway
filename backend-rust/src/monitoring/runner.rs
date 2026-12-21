//! Self-monitoring of the traceway-runner binary (Go's TRACEWAY_RUNNER_MONITORING): the server's
//! exporter, task spans, exceptions and runtime metrics, without the server's reporters.
#![allow(dead_code)]
#[path = "otel.rs"]
mod otel;
#[path = "runtime.rs"]
mod runtime;
#[path = "sql.rs"]
pub mod sql;
pub use otel::{Task, capture_ctx, enabled, stop, task};

/// Starts exporting under the runner's name; an unusable string answers why, as Go's Setup does.
pub fn start(raw: &str, name: &str) -> Result<(), String> {
    let (token, base) = otel::parse(raw)?;
    otel::start(
        format!("{base}/api/otel/v1"),
        format!("Bearer {token}"),
        Some(name),
    );
    otel::install_panic_hook();
    runtime::observe();
    Ok(())
}
