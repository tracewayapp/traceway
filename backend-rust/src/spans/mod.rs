//! Spans: how uploads store them, and the span explorer.

mod classify;
mod columns;
mod ingest;
mod list;
mod row;
mod scope;
mod search;
mod service_map;
mod trace;

use std::{sync::Arc, time::Instant};

use axum::{
    Router,
    routing::{get, post},
};

use crate::{
    app::App,
    details::graph::over_limit,
    error::{Error, validation},
    http::endpoint::{Role, allow},
    monitoring,
};

pub use classify::has_exception;
pub use ingest::{export, spans, storable_time};
pub use list::{Trace, Traces};
pub use row::{START, SpanRow, started, winning};
pub use service_map::{ServiceMap, Source};

/// What one read may hold in ClickHouse's memory.
pub const SETTINGS: &str = if cfg!(feature = "pgch") {
    " SETTINGS max_memory_usage=1073741824"
} else {
    ""
};

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/spans/search",
            post(allow(Project, search::list).agents_read()),
        )
        .route("/api/spans/series", post(allow(Project, search::series)))
        .route(
            "/api/spans/distribution",
            post(allow(Project, search::distribution)),
        )
        .route(
            "/api/spans/traces/{traceId}",
            get(allow(Project, trace::whole).agents_read()),
        )
        .route(
            "/api/spans/traces/{traceId}/service-map",
            get(allow(Project, service_map::of_trace)),
        )
        .route(
            "/api/spans/traces/{traceId}/spans/{spanId}/attributes",
            get(allow(Project, trace::span_attributes).agents_read()),
        )
        .route(
            "/api/otel/spans/{traceId}/{spanId}",
            get(allow(Project, trace::raw).agents_read()),
        )
}

/// Refuses with `message` what the store gave up on, instead of failing.
pub fn unread(error: impl Into<Error>, until: Instant, message: &str) -> Error {
    let error = error.into();
    let stopped = error.status() == 504 || over_limit(&error.to_string());
    let slow = stopped || Instant::now() >= until;
    monitoring::attr("spans.read_limit_hit", &slow.to_string());
    if slow { validation(message) } else { error }
}

/// The ID of a trace in the spelling it is stored in.
pub fn stored_trace(id: &str) -> String {
    id.trim().replace('-', "").to_lowercase()
}

pub fn valid_trace(id: &str) -> bool {
    id.len() == 32 && valid_span(id) && !id.trim_matches('0').is_empty()
}

/// Natively sent spans have IDs as long as a trace's.
fn valid_span(id: &str) -> bool {
    matches!(id.len(), 16 | 32) && id.bytes().all(|byte| byte.is_ascii_hexdigit())
}
