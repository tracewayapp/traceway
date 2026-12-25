//! The logs, traces and service map of an organization: what the pages of a project show, read
//! across all of its projects or those a request names.

use std::{
    collections::BTreeMap,
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::check_range;
use crate::{
    app::App,
    controllers::{logs, spans::unread},
    db::telemetry::{self, params_from_iter},
    error::{Result, validation},
    json::or_default,
    middleware::extract::Body,
    models::{
        filter::{Listing, Suggestions},
        page::{Page, Paginated},
        service_map::{ServiceMap, Source},
        span::valid_trace,
        trace::{Trace, TraceFilter},
    },
    monitoring,
    repositories::{
        telemetry::{service_map, traces},
        transactional::projects,
    },
};

const PATIENCE: Duration = Duration::from_secs(25);
/// Rows that can be paged through: a page is found by sorting everything before it.
const MAX_LISTED: usize = 10_000;
const MAX_RANGE: TimeDelta = TimeDelta::minutes(31 * 24 * 60 + 5);

const RANGE_REQUIRED: &str = "A time range is required.";
const UNKNOWN_PROJECT: &str = "One of the projects does not belong to this organization.";
const TOO_SLOW: &str = "This took too long to read. Narrow the time range or add a filter.";

/// The projects a request names, or none for all of them.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Projects {
    #[serde(default, deserialize_with = "or_default")]
    project_ids: Vec<Uuid>,
}

impl Projects {
    fn read(&self, app: &App, organization: i64) -> Result<Vec<String>> {
        let all = all_projects(app, organization)?;
        self.among(&all)
    }

    /// The ones of `all` that are named, which have to be there.
    fn among(&self, all: &[String]) -> Result<Vec<String>> {
        if self.project_ids.is_empty() {
            return Ok(all.to_vec());
        }
        let named: Vec<_> = self.project_ids.iter().map(Uuid::to_string).collect();
        if named.iter().any(|id| !all.contains(id)) {
            return Err(validation(UNKNOWN_PROJECT));
        }
        let selected = all.iter().filter(|id| named.contains(id));
        Ok(selected.cloned().collect())
    }
}

fn all_projects(app: &App, organization: i64) -> Result<Vec<String>> {
    let projects = projects::names(&*app.read()?, organization)?;
    Ok(projects.into_iter().map(|(id, _)| id).collect())
}

/// Reads telemetry for as long as someone waits for a page.
fn read<T>(
    app: &App,
    name: &str,
    read: impl FnOnce(&telemetry::Connection) -> Result<T>,
) -> Result<T> {
    let until = Instant::now() + PATIENCE;
    let db = app.view(Some(until))?;
    let _reading = monitoring::span(name);
    read(&db).map_err(|error| unread(error, until, TOO_SLOW))
}

fn check_page(page: Page) -> Result<Page> {
    let page = page.check()?;
    if page.offset() + page.size() > MAX_LISTED {
        return Err(validation(&format!(
            "Only the first {MAX_LISTED} rows can be paged; narrow the time range or add a filter"
        )));
    }
    Ok(page)
}

fn paginated<T>(data: Vec<T>, page: Page, total: usize) -> Paginated<T> {
    let mut pagination = page.of(total);
    // The last page that can be asked for is the last one there is.
    pagination.total_pages = pagination.total_pages.min(MAX_LISTED / page.size());
    Paginated { data, pagination }
}

#[derive(Deserialize)]
pub(super) struct LogsRequest {
    #[serde(flatten)]
    projects: Projects,
    #[serde(flatten)]
    list: logs::ListRequest,
}

pub(super) fn logs(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(request): Body<LogsRequest>,
) -> Result<Json<Listing<Paginated<logs::Record>>>> {
    let page = check_page(request.list.pagination)?;
    let selection = &request.list.selection;
    check_log_range(selection.from_date, selection.to_date)?;
    let projects = request.projects.read(&app, organization)?;
    if projects.is_empty() {
        return Ok(Json(match request.list.suggest {
            Some(_) => Listing::Suggestions(Suggestions::default()),
            None => Listing::Rows(paginated(vec![], page, 0)),
        }));
    }
    let (sql, args) = selection.records_of(projects)?;
    if let Some(suggest) = &request.list.suggest {
        let suggestions = request.list.suggestions(&app, suggest, &sql, args)?;
        return Ok(Json(Listing::Suggestions(suggestions)));
    }
    let (records, total) = read(&app, "searching organization logs", |db| {
        request.list.read(db, &sql, args)
    })?;
    Ok(Json(Listing::Rows(paginated(records, page, total))))
}

/// Logs have no start when a request leaves it out, which is too much to read of every project.
fn check_log_range(from: DateTime<Utc>, to: DateTime<Utc>) -> Result<()> {
    if from == DateTime::<Utc>::default() {
        return Err(validation(RANGE_REQUIRED));
    }
    check_range(from, to)
}

#[derive(Deserialize)]
pub(super) struct HistogramRequest {
    #[serde(flatten)]
    projects: Projects,
    #[serde(flatten)]
    histogram: logs::HistogramRequest,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Histogram {
    #[serde(flatten)]
    histogram: logs::Histogram,
    /// The records of every project, selected or not: they label the buttons that select one.
    project_counts: BTreeMap<String, i64>,
}

pub(super) fn logs_histogram(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(request): Body<HistogramRequest>,
) -> Result<Json<Histogram>> {
    let selection = &request.histogram.selection;
    check_log_range(selection.from_date, selection.to_date)?;
    let all = all_projects(&app, organization)?;
    let (selected, args) = selection.records_of(request.projects.among(&all)?)?;
    let (every, all_args) = selection.records_of(all)?;
    let histogram = read(&app, "charting organization logs", |db| {
        let counts = format!(
            "SELECT project_id,count(*) FROM log_records WHERE {every} GROUP BY project_id"
        );
        Ok(Histogram {
            histogram: request.histogram.read(db, &selected, &args)?,
            project_counts: db
                .prepare(&counts)?
                .query_map(params_from_iter(&all_args), |row| {
                    Ok((row.get(0)?, row.get(1)?))
                })?
                .collect::<telemetry::Result<_>>()?,
        })
    })?;
    Ok(Json(histogram))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Range {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
}

impl Range {
    fn check(&self) -> Result<(DateTime<Utc>, DateTime<Utc>)> {
        let range = self.from_date.zip(self.to_date);
        let (from, to) = range.ok_or_else(|| validation(RANGE_REQUIRED))?;
        check_range(from, to)?;
        if to - from > MAX_RANGE {
            return Err(validation("The time range covers at most 31 days."));
        }
        Ok((from, to))
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct TracesRequest {
    #[serde(flatten)]
    projects: Projects,
    #[serde(flatten)]
    range: Range,
    /// `across` for the traces of at least two projects, which is the default, or `all`.
    #[serde(default)]
    scope: String,
    through_project_id: Option<Uuid>,
    #[serde(default)]
    search: String,
    #[serde(default)]
    service_name: String,
    #[serde(default)]
    trace_id: String,
    #[serde(default)]
    status: String,
    #[serde(default)]
    min_duration_ms: f64,
    #[serde(default)]
    max_duration_ms: f64,
    #[serde(default)]
    order_by: String,
    pagination: Page,
}

impl TracesRequest {
    /// The traces it asks for among those of `projects`.
    fn traces(self, projects: Vec<String>) -> Result<TraceFilter> {
        let (from, to) = self.range.check()?;
        let across = match self.scope.as_str() {
            "" | "across" => true,
            "all" => false,
            _ => return Err(validation("Unknown scope.")),
        };
        let failed = match self.status.as_str() {
            "" => None,
            "ok" => Some(false),
            "error" => Some(true),
            _ => return Err(validation("Unknown status.")),
        };
        let slowest_first = match self.order_by.as_str() {
            "" | "started" => false,
            "duration" => true,
            _ => return Err(validation("Unknown order.")),
        };
        let trace = self.trace_id.trim().replace('-', "").to_lowercase();
        if !trace.is_empty() && !valid_trace(&trace) {
            return Err(validation("A trace ID is 32 hexadecimal characters."));
        }
        let [shortest, longest] = [self.min_duration_ms, self.max_duration_ms].map(|millis| {
            let nanos = millis * 1e6;
            (0. ..i64::MAX as f64)
                .contains(&nanos)
                .then_some(nanos as i64)
        });
        let Some((shortest, longest)) = shortest.zip(longest) else {
            return Err(validation(
                "Duration limits must be non-negative and fit within 292 years.",
            ));
        };
        if longest > 0 && shortest > longest {
            return Err(validation(
                "The maximum duration must be at least the minimum duration.",
            ));
        }
        let through = self.through_project_id.map(|id| id.to_string());
        if through.as_ref().is_some_and(|id| !projects.contains(id)) {
            return Err(validation(UNKNOWN_PROJECT));
        }
        Ok(TraceFilter {
            projects,
            from,
            to,
            across,
            through,
            search: self.search,
            service: self.service_name,
            trace,
            failed,
            shortest,
            longest,
            slowest_first,
        })
    }
}

pub(super) fn traces(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(request): Body<TracesRequest>,
) -> Result<Json<Paginated<Trace>>> {
    let page = check_page(request.pagination)?;
    let projects = request.projects.read(&app, organization)?;
    let filter = request.traces(projects)?;
    let (found, total) = read(&app, "listing organization traces", |db| {
        Ok(traces::list(db, &filter, page)?)
    })?;
    Ok(Json(paginated(found, page, total)))
}

#[derive(Deserialize)]
pub(super) struct ServiceMapRequest {
    #[serde(flatten)]
    projects: Projects,
    #[serde(flatten)]
    range: Range,
}

pub(super) fn service_map(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(request): Body<ServiceMapRequest>,
) -> Result<Json<ServiceMap>> {
    let (from, to) = request.range.check()?;
    let projects = request.projects.read(&app, organization)?;
    let map = read(&app, "drawing organization service map", |db| {
        let range = Source::Range(from, to);
        Ok(service_map::read(db, &projects, &range)?)
    })?;
    Ok(Json(map))
}
