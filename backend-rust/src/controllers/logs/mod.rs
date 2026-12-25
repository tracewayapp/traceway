//! Log records: the list, and charts of how many there are and of the numbers they carry.

mod charts;
mod selection;

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::post};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::{
    app::App,
    controllers::filters::suggestions,
    db::telemetry::{self, params_from_iter},
    error::Result,
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        filter::{Listing, Suggest, Suggestions},
        page::{Page, Paginated},
        project::Project,
    },
    monitoring,
    repositories::telemetry::suggestions::Source,
    time::display_date,
};
pub use charts::{Histogram, HistogramRequest};
use selection::Selection;

const MAX_PAGE_SIZE: u32 = 500;

/// The level the dashboard's badge shows: the severity text when it names one, else the number's range.
pub const LEVEL_SQL: &str = "CASE WHEN UPPER(severity_text) IN ('FATAL','CRITICAL') THEN 6 WHEN UPPER(severity_text)='ERROR' THEN 5 WHEN UPPER(severity_text) IN ('WARN','WARNING') THEN 4 WHEN UPPER(severity_text)='INFO' THEN 3 WHEN UPPER(severity_text)='DEBUG' THEN 2 WHEN UPPER(severity_text)='TRACE' THEN 1 WHEN severity_number>=21 THEN 6 WHEN severity_number>=17 THEN 5 WHEN severity_number>=13 THEN 4 WHEN severity_number>=9 THEN 3 WHEN severity_number>=5 THEN 2 WHEN severity_number>=1 THEN 1 ELSE 0 END";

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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Record {
    id: String,
    project_id: String,
    timestamp: String,
    trace_id: String,
    span_id: String,
    trace_flags: u8,
    severity_text: String,
    severity_number: u8,
    service_name: String,
    body: String,
    resource_schema_url: String,
    resource_attributes: Value,
    scope_schema_url: String,
    scope_name: String,
    scope_version: String,
    scope_attributes: Value,
    log_attributes: Value,
}

impl Record {
    fn read(row: &telemetry::Row) -> telemetry::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            timestamp: display_date(row.get("timestamp")?),
            trace_id: row.get("trace_id")?,
            span_id: row.get("span_id")?,
            trace_flags: row.get("trace_flags")?,
            severity_text: row.get("severity_text")?,
            severity_number: row.get("severity_number")?,
            service_name: row.get("service_name")?,
            body: row.get("body")?,
            resource_schema_url: row.get("resource_schema_url")?,
            resource_attributes: row.get("resource_attributes")?,
            scope_schema_url: row.get("scope_schema_url")?,
            scope_name: row.get("scope_name")?,
            scope_version: row.get("scope_version")?,
            scope_attributes: row.get("scope_attributes")?,
            log_attributes: row.get("log_attributes")?,
        })
    }
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(request): Body<ListRequest>,
) -> Result<Json<Listing<Paginated<Record>>>> {
    let selection = &request.selection;
    let page = request.pagination.check_up_to(MAX_PAGE_SIZE)?;
    let (sql, args) = selection.records(&app, &project)?;
    if let Some(suggest) = &request.suggest {
        let suggestions = request.suggestions(&app, suggest, &sql, args)?;
        return Ok(Json(Listing::Suggestions(suggestions)));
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
    let (data, count) = request.read(&db, &sql, args)?;
    Ok(Json(Listing::Rows(Paginated {
        data,
        pagination: page.of(count),
    })))
}

impl ListRequest {
    /// What `suggest` finds in the records that pass the test `sql`.
    pub fn suggestions(
        &self,
        app: &App,
        suggest: &Suggest,
        sql: &str,
        args: Vec<String>,
    ) -> Result<Suggestions> {
        let source = Source {
            from: format!("FROM log_records WHERE {sql}"),
            args,
            fields: &[
                ("serviceName", "service_name"),
                ("scopeName", "scope_name"),
                ("traceId", "trace_id"),
                ("spanId", "span_id"),
            ],
            attributes: &[
                ("log_attributes", "log."),
                ("resource_attributes", "resource."),
                ("scope_attributes", "scope."),
            ],
        };
        let range = (self.selection.from_date, self.selection.to_date);
        suggestions(app, suggest, range, source)
    }

    /// The page of the records that pass the test `sql`, and how many do in all.
    pub fn read(
        &self,
        db: &telemetry::Connection,
        sql: &str,
        args: Vec<String>,
    ) -> Result<(Vec<Record>, usize)> {
        let counting = monitoring::span("counting logs");
        let count = db.query_row(
            &format!("SELECT count(*) FROM log_records WHERE {sql}"),
            params_from_iter(&args),
            |row| row.get(0),
        )?;
        drop(counting);
        if count == 0 {
            return Ok((vec![], 0));
        }
        let _fetching = monitoring::span("fetching logs");
        let order = match self.order_by.as_str() {
            "severity_number" => "severity_number",
            "service_name" => "service_name",
            _ => "timestamp",
        };
        let direction = if self.sort_direction.eq_ignore_ascii_case("asc") {
            "ASC"
        } else {
            "DESC"
        };
        let page = self.pagination;
        let records = db
            .prepare_cached(&format!(
                "SELECT * FROM log_records WHERE {sql} ORDER BY {order} {direction},id LIMIT ? OFFSET ?"
            ))?
            .query_map(
                params_from_iter(
                    args.into_iter()
                        .chain([page.size().to_string(), page.offset().to_string()]),
                ),
                Record::read,
            )?
            .collect::<telemetry::Result<_>>()?;
        Ok((records, count))
    }
}
