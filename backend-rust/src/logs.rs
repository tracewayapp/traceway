//! Log records: the list, and charts of how many there are and of the numbers they carry.

mod charts;
mod selection;

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::post};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::{
    account::Project,
    app::App,
    display_date,
    error::Result,
    http::{
        endpoint::{Role, allow},
        extract::Body,
        page::{Page, Paginated},
    },
    monitoring,
    telemetry::{self, params_from_iter},
};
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
struct ListRequest {
    #[serde(flatten)]
    selection: Selection,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    pagination: Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Record {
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
) -> Result<Json<Paginated<Record>>> {
    let selection = &request.selection;
    let page = request.pagination.check_up_to(MAX_PAGE_SIZE)?;
    let (sql, args) = selection.records(&app, &project)?;
    let db = app.view(None)?;
    let _loading = monitoring::span("loading logs");
    let _failing = monitoring::error_context("error loading logs");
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
    // The names of the reads on a store say how it does them; DuckDB's share one.
    let own_span = |name| (!cfg!(feature = "duckdb")).then(|| monitoring::span(name));
    let both = cfg!(feature = "duckdb").then(|| monitoring::span("logs.fetch_and_count"));
    let counting = own_span("logs.count");
    let count: usize = db.query_row(
        &format!("SELECT count(*) FROM log_records WHERE {sql}"),
        params_from_iter(&args),
        |row| row.get(0),
    )?;
    drop(counting);
    let order = match request.order_by.as_str() {
        "severity_number" => "severity_number",
        "service_name" => "service_name",
        _ => "timestamp",
    };
    let direction = if request.sort_direction.eq_ignore_ascii_case("asc") {
        "ASC"
    } else {
        "DESC"
    };
    let mut data = vec![];
    if count > 0 {
        let _fetching = own_span("logs.fetch");
        data = db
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
    }
    drop(both);
    // The embedded stores decode rows while they fetch them, so this says that they did, not how
    // long it took.
    if !cfg!(feature = "pgch") && (count > 0 || cfg!(feature = "duckdb")) {
        drop(monitoring::span("logs.decode_rows"));
    }
    Ok(Json(Paginated {
        data,
        pagination: page.of(count),
    }))
}
