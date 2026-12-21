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

// The server's crate::unwind, as far as the exporter needs it.
mod unwind {
    use std::sync::{Mutex, MutexGuard};
    pub fn tick<T>(f: impl FnOnce() -> T) -> Option<T> {
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).ok()
    }
    pub trait Lock<T> {
        fn guard(&self) -> MutexGuard<'_, T>;
    }
    impl<T> Lock<T> for Mutex<T> {
        fn guard(&self) -> MutexGuard<'_, T> {
            self.lock().unwrap_or_else(|poisoned| {
                self.clear_poison();
                poisoned.into_inner()
            })
        }
    }
}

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
