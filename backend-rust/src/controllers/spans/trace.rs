//! One trace across the projects of an organization, and its spans as they were sent.

use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Path, State},
    http::header::CONTENT_TYPE,
    response::IntoResponse,
};
use chrono::{DateTime, TimeDelta, Utc};
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use opentelemetry_proto::tonic::{
    collector::trace::v1::ExportTraceServiceRequest, trace::v1::ResourceSpans,
};
use prost::Message;
#[cfg(not(feature = "duckdb"))]
use rusqlite::OptionalExtension;
use serde::Serialize;
use serde_json::value::RawValue;

use super::{
    row::{PREVIEW, SpanRow, winning},
    valid_span, valid_trace,
};
use crate::{
    app::App,
    controllers::{
        account::Project,
        details::graph::{
            BUDGET, Graph, LIMIT, Lookup, MAX_ROWS, Reason, SETTINGS, Status, attributes, clock,
            limited,
        },
    },
    db::telemetry::{self, params_from_iter},
    error::{Result, err, internal},
    middleware::extract::Query,
    monitoring,
    time::date,
};

const TIME_REQUIRED: &str =
    "An RFC 3339 `at` time is required: span reads are held to 24 hours either side of it";
const TRACE_REQUIRED: &str =
    "A trace needs a 32 character hexadecimal ID and an RFC 3339 `at` time.";
const SPAN_REQUIRED: &str = "Span attributes need a 32 character trace ID, a 16 or 32 character span ID and an RFC 3339 `at` time.";

#[derive(Serialize)]
pub struct Trace {
    #[serde(flatten)]
    graph: Graph,
    /// The projects that have spans of it.
    projects: Vec<Named>,
}

#[derive(Serialize)]
pub(super) struct Named {
    pub id: String,
    name: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Attributes {
    attributes: Box<RawValue>,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    attributes_omitted: bool,
}

/// The spans of `trace` stored in `project` around the time in the query.
fn lookup<'a>(
    project: &'a str,
    trace: &'a str,
    query: &Query,
    required: &str,
) -> Result<Lookup<'a>> {
    let at: Result<DateTime<Utc>> = date(query.text("at"));
    at.and_then(|at| Lookup::around(project, trace, at, TimeDelta::hours(24)))
        .map_err(|_| err(400, required))
}

/// The trace a request for all of one is about.
pub(super) fn requested<'a>(
    project: &'a Project,
    trace: &'a str,
    query: &Query,
) -> Result<Lookup<'a>> {
    if !valid_trace(trace) {
        return Err(err(400, TRACE_REQUIRED));
    }
    lookup(&project.id, trace, query, TRACE_REQUIRED)
}

/// The projects of the organization, all of which a trace can pass through.
pub(super) fn projects(app: &App, project: &Project) -> Result<Vec<Named>> {
    let db = app.read()?;
    let mut statement =
        db.prepare("SELECT id,name FROM projects WHERE organization_id=? ORDER BY created_at")?;
    let projects = statement.query_map([project.org], |row| {
        Ok(Named {
            id: row.get(0)?,
            name: row.get(1)?,
        })
    })?;
    Ok(projects.collect::<rusqlite::Result<_>>()?)
}

pub fn whole(
    State(app): State<Arc<App>>,
    project: Project,
    Path(trace): Path<String>,
    query: Query,
) -> Result<Json<Trace>> {
    let trace = trace.to_ascii_lowercase();
    let lookup = requested(&project, &trace, &query)?;
    let projects = projects(&app, &project)?;
    let read = {
        let db = app.view(None)?;
        let _clock = clock(&db);
        let _loading = monitoring::span("loading trace spans");
        match most_important(&db, &projects, &lookup) {
            Err(error) if limited(&error) => None,
            read => Some(read?),
        }
    };
    let (mut spans, status) = match read {
        None => (vec![], Status::unavailable()),
        Some(spans) if spans.is_empty() => return Err(err(404, "Trace not found")),
        Some(spans) if spans.len() > MAX_ROWS => (
            spans,
            Status::of(vec![Reason::RowLimit, Reason::MostImportant]),
        ),
        Some(spans) => (spans, Status::of(vec![])),
    };
    spans.truncate(MAX_ROWS);
    spans.sort_by(|a, b| {
        let key = |span: &SpanRow| span.start_time;
        key(a).cmp(&key(b)).then_with(|| a.span_id.cmp(&b.span_id))
    });
    let present: HashSet<_> = spans.iter().map(|span| span.project_id.as_str()).collect();
    let projects = projects
        .into_iter()
        .filter(|project| present.contains(project.id.as_str()))
        .collect();
    Ok(Json(Trace {
        graph: Graph { status, spans },
        projects,
    }))
}

/// The spans of a trace, failed ones first, then those at the edges of services and the longest.
fn most_important(
    db: &telemetry::Connection,
    projects: &[Named],
    lookup: &Lookup,
) -> telemetry::Result<Vec<SpanRow>> {
    let marks = vec!["?"; projects.len()].join(",");
    let scope = winning(&format!(
        "project_id IN ({marks}) AND trace_id=? AND recorded_at BETWEEN ? AND ?"
    ));
    let [_, trace, from, to] = lookup.args();
    let ids = projects.iter().map(|project| project.id.as_str());
    db.prepare(&format!(
        "SELECT {},{PREVIEW} FROM {scope}
        ORDER BY (status_code=2) DESC,(parent_span_id='' OR span_kind IN (2,5)) DESC,duration DESC,span_id LIMIT {LIMIT}{SETTINGS}",
        SpanRow::COLUMNS
    ))?
    .query_map(
        params_from_iter(ids.chain([trace, from, to])),
        SpanRow::read_with_preview,
    )?
    .collect()
}

/// The attributes of one span, for those a whole trace has no room for.
pub fn span_attributes(
    State(app): State<Arc<App>>,
    project: Project,
    Path((trace, span)): Path<(String, String)>,
    query: Query,
) -> Result<Json<Attributes>> {
    let (trace, span) = (trace.to_ascii_lowercase(), span.to_ascii_lowercase());
    if !valid_trace(&trace) || !valid_span(&span) {
        return Err(err(400, SPAN_REQUIRED));
    }
    let lookup = lookup(&project.id, &trace, &query, SPAN_REQUIRED)?;
    let db = app.view(None)?;
    let _clock = clock(&db);
    let found = match attributes(&db, &lookup, [span.as_str()].into_iter(), BUDGET) {
        Err(error) if limited(&error) => None,
        read => {
            let mut read: HashMap<_, _> = read?;
            let attributes = read.remove(&span);
            attributes.ok_or_else(|| err(404, "Span not found"))?.json
        }
    };
    Ok(Json(Attributes {
        attributes_omitted: found.is_none(),
        attributes: RawValue::from_string(found.unwrap_or_else(|| "{}".into()))
            .map_err(internal)?,
    }))
}

/// The span with its resource and scope, as OTLP.
pub fn raw(
    State(app): State<Arc<App>>,
    project: Project,
    Path((trace, span)): Path<(String, String)>,
    query: Query,
) -> Result<impl IntoResponse> {
    if !valid_trace(&trace) || !valid_span(&span) {
        return Err(err(400, "Invalid OTLP trace/span ID"));
    }
    let (trace, span) = (trace.to_ascii_lowercase(), span.to_ascii_lowercase());
    let lookup = lookup(&project.id, &trace, &query, TIME_REQUIRED)?;
    let scope = winning(&format!("{} AND span_id=?", Lookup::TEST));
    let payload: Vec<u8> = app
        .view(Some(Instant::now() + Duration::from_secs(10)))?
        .query_row(
            &format!("SELECT otlp FROM {scope}"),
            params_from_iter(lookup.args().into_iter().chain([span.as_str()])),
            |row| row.get(0),
        )
        .optional()?
        .filter(|payload: &Vec<u8>| !payload.is_empty())
        .ok_or_else(|| err(404, "Span not found"))?;
    let resource = ResourceSpans::decode(payload.as_slice()).map_err(internal)?;
    let message = ExportTraceServiceRequest {
        resource_spans: vec![resource],
    };
    let protobuf = [(CONTENT_TYPE, "application/x-protobuf")];
    Ok((protobuf, message.encode_to_vec()))
}
