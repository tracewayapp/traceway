//! Spans: how uploads store them, and the span explorer.

mod classify;
mod columns;
mod ingest;
mod row;
mod search;
mod trace;

use std::sync::Arc;

use axum::{
    Router,
    routing::{get, post},
};

use crate::{
    app::App,
    http::endpoint::{Role, allow},
};

pub use classify::has_exception;
pub use ingest::{export, spans, storable_time};
pub use row::{START, SpanRow, started, winning};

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
            "/api/spans/traces/{traceId}/spans/{spanId}/attributes",
            get(allow(Project, trace::span_attributes).agents_read()),
        )
        .route(
            "/api/otel/spans/{traceId}/{spanId}",
            get(allow(Project, trace::raw).agents_read()),
        )
}

pub fn valid_trace(id: &str) -> bool {
    id.len() == 32 && valid_span(id) && !id.trim_matches('0').is_empty()
}

/// Natively sent spans have IDs as long as a trace's.
fn valid_span(id: &str) -> bool {
    matches!(id.len(), 16 | 32) && id.bytes().all(|byte| byte.is_ascii_hexdigit())
}
