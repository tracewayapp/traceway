//! Log records: the list, and charts of how many there are and of the numbers they carry.

mod charts;
mod selection;

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    http::header,
    response::{IntoResponse, Response},
    routing::post,
};
use serde::Deserialize;

use crate::{
    app::App,
    controllers::filters::suggestions,
    db::telemetry,
    error::Result,
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        filter::{Suggest, Suggestions},
        log::{Record, Selection},
        page::{Page, Pagination, Written},
        project::Project,
    },
    monitoring,
    repositories::telemetry::logs::{self, Records},
};
pub use charts::HistogramRequest;

const MAX_PAGE_SIZE: u32 = 500;

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route("/api/logs", post(allow(Project, list).agents_read()))
        .route(
            "/api/logs/histogram",
            post(allow(Project, charts::histogram)),
        )
        .route(
            "/api/logs/attribute-series",
            post(allow(Project, charts::series)),
        )
        .route(
            "/api/logs/attribute-distribution",
            post(allow(Project, charts::distribution)),
        )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ListRequest {
    #[serde(flatten)]
    pub selection: Selection,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    pub pagination: Page,
    pub suggest: Option<Suggest>,
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<ListRequest>,
) -> Result<Response> {
    let selection = &request.selection;
    let page = request.pagination.check_up_to(MAX_PAGE_SIZE)?;
    let records = selection.records(&app, &project)?;
    if let Some(suggest) = &request.suggest {
        let suggestions = request.suggestions(&app, suggest, records)?;
        return Ok(Json(suggestions).into_response());
    }
    let db = app.view(None)?;
    let _loading = monitoring::span("loading logs");
    for (key, value) in [
        ("logs.range_seconds", selection.range_seconds()),
        ("logs.trace_filter", selection.has_trace().to_string()),
        ("logs.body_search", selection.searches_body().to_string()),
        ("logs.attribute_filter_count", selection.filter_count()),
        ("logs.page", page.number().to_string()),
        ("logs.page_size", page.size().to_string()),
    ] {
        monitoring::attr(key, &value);
    }
    let (records, count) = request.read(&db, records)?;
    written(records, page.of(count))
}

/// Answers with a list whose rows are written.
pub fn written(rows: Written, pagination: Pagination) -> Result<Response> {
    let json = [(header::CONTENT_TYPE, "application/json")];
    Ok((json, rows.end(pagination)?).into_response())
}

impl ListRequest {
    /// What `suggest` finds in the records.
    pub fn suggestions(
        &self,
        app: &App,
        suggest: &Suggest,
        records: Records,
    ) -> Result<Suggestions> {
        let range = (self.selection.from_date, self.selection.to_date);
        suggestions(app, suggest, range, logs::source(records))
    }

    /// The page of the records, and how many there are in all.
    pub fn read(&self, db: &telemetry::Connection, records: Records) -> Result<(Written, usize)> {
        let counting = monitoring::span("counting logs");
        let count = logs::count(db, &records)?;
        drop(counting);
        if count == 0 {
            return Ok(Default::default());
        }
        let _fetching = monitoring::span("fetching logs");
        let (order, direction) = (&self.order_by, &self.sort_direction);
        let mut written = Written::default();
        let add = |record: Record| written.add(&record);
        logs::list(db, records, order, direction, self.pagination, add)?;
        Ok((written, count))
    }
}
