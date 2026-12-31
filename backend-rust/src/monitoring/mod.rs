//! Self-monitoring: with `MONITORING_TRACEWAY_URL` set, the server reports its requests, background tasks,
//! statements, errors, log and metrics to a Traceway instance, over OTLP. Without it all of this does
//! nothing but write the log.

#[cfg(feature = "duckdb")]
pub mod duck;
mod exception;
mod export;
mod gauges;
pub mod health;
mod ingest;
mod log;
mod metrics;
#[cfg(not(feature = "pgch"))]
mod pool;
mod request;
#[cfg(not(test))]
pub mod runner;
mod runtime;
mod settings;
mod span;
pub mod sql;
mod task;
mod wire;

pub use exception::{Exception, capture, capture_error, step};
pub use export::{enabled, flush, stop};
pub use gauges::start;
pub use ingest::{
    ingest_batch, ingest_outcome, ingesting, logs_accepted, logs_dropped, logs_received,
};
#[cfg(feature = "pgch")]
pub use log::log_fields;
pub use log::{fatal, log, log_local};
pub use metrics::{count, max};
#[cfg(not(feature = "pgch"))]
pub use pool::MAIN_POOL;
#[cfg(all(test, not(feature = "pgch")))]
pub use pool::Pool;
#[cfg(not(feature = "pgch"))]
pub use pool::{TELEMETRY_POOL, telemetry_reads};
pub use request::Reporter;
pub use span::{
    ClientSpan, Ctx, SpanGuard, attr, blocking, carried, current, request_attr, scoped, span,
    spanned, start_span,
};
pub use task::task;
#[cfg(not(feature = "pgch"))]
pub use wire::now;
pub use wire::string;

/// Uploads of telemetry, by route.
pub use ingest::ROUTES as INGEST_ROUTES;

#[cfg(test)]
mod tests;
