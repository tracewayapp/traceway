//! Sessions of browsers and apps: what a user did, the recording of it, and the errors on the way.

mod detail;
mod list;
mod timeline;
mod visitor;

use std::sync::Arc;

use axum::{
    Router,
    routing::{get, post},
};
use chrono::{DateTime, Utc};

use crate::{
    app::App,
    error::{Result, err},
    middleware::{
        endpoint::{Role::Project, allow},
        extract::Query,
    },
};

type Time = DateTime<Utc>;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/sessions",
            post(allow(Project, list::read).agents_read()),
        )
        .route(
            "/api/sessions/{sessionId}",
            post(allow(Project, detail::read).agents_read()),
        )
        .route(
            "/api/sessions/{sessionId}/recording",
            get(allow(Project, detail::recording)),
        )
        .route(
            "/api/sessions/{sessionId}/timeline",
            get(allow(Project, timeline::read)),
        )
        .route(
            "/api/sessions/recording-reasons",
            get(allow(Project, detail::recording_reasons)),
        )
        .route("/api/visitor-paths", get(allow(Project, visitor::read)))
}

/// The `from` and `to` of a query string.
fn window(query: &Query) -> Result<(Time, Time)> {
    match (query.text("from").parse(), query.text("to").parse()) {
        (Ok(from), Ok(to)) if from <= to => Ok((from, to)),
        _ => Err(err(
            400,
            "from and to must be RFC 3339 times, from before to",
        )),
    }
}
