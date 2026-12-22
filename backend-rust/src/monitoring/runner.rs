//! Self-monitoring of the traceway-runner binary (Go's TRACEWAY_RUNNER_MONITORING): the server's
//! exporter, task spans, exceptions and runtime metrics, without the server's reporters.
pub use crate::monitoring::otel::{Task, capture_ctx, enabled, stop, task};

/// Starts exporting under the runner's name; an unusable string answers why, as Go's Setup does.
pub fn start(raw: &str, name: &str) -> Result<(), String> {
    let (token, base) = crate::monitoring::otel::parse(raw)?;
    crate::monitoring::otel::start(
        format!("{base}/api/otel/v1"),
        format!("Bearer {token}"),
        Some(name),
    );
    crate::monitoring::otel::install_panic_hook();
    crate::monitoring::runtime::observe();
    Ok(())
}
