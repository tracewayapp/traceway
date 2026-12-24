//! Endpoint requests and task runs one by one, each with the spans and exceptions under it.

mod chart;
mod distributed;
mod filter;
pub mod graph;
mod legacy;
mod stats;

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use chrono::{DateTime, SecondsFormat, TimeDelta, Utc};
use percent_encoding::percent_decode_str;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;

use crate::{
    account::Project,
    app::App,
    date, display_date,
    error::{Result, err, validation},
    groups::{Kind, Scope},
    http::{
        endpoint::{Role, allow},
        extract::{Body, Query, Raw, json},
        page::{Page, Paginated},
    },
    monitoring, stamp,
    telemetry::{self, params_from_iter},
};
use graph::{Graph, Graphs, Lookup};
use stats::Stats;

pub use filter::{Filter, any_value};
pub use legacy::{FILTERS, INSTANCES, Search, bounds, detail};

const METHODS: [&str; 9] = [
    "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH",
];

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, User};
    Router::new()
        .route(
            "/api/endpoints",
            post(allow(Project, endpoints).agents_read()),
        )
        .route(
            "/api/endpoints/chart",
            post(allow(Project, chart::read).agents_read()),
        )
        .route(
            "/api/endpoints/endpoint",
            post(allow(Project, endpoint_requests).agents_read()),
        )
        .route(
            "/api/endpoints/{endpointId}",
            post(allow(Project, endpoint).agents_read()),
        )
        .route("/api/tasks", post(allow(Project, tasks).agents_read()))
        .route(
            "/api/tasks/task",
            post(allow(Project, task_runs).agents_read()),
        )
        .route(
            "/api/tasks/{taskId}",
            post(allow(Project, task).agents_read()),
        )
        .route(
            "/api/distributed-traces/{traceId}",
            post(allow(User, distributed::read).agents_read()),
        )
}

/// The upper-case form of a filter on the HTTP method, which may be empty.
pub fn method(filter: &str) -> Result<String> {
    let method = filter.to_uppercase();
    if method.is_empty() || METHODS.contains(&method.as_str()) {
        return Ok(method);
    }
    Err(validation(
        "methodFilter must be an HTTP method such as GET or POST",
    ))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct List {
    /// The beginning, when it is left out.
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    #[serde(default)]
    search: String,
    #[serde(default)]
    attribute_filters: Vec<Filter>,
    pagination: Page,
}

/// The runs of one name, with statistics of all of them, whatever the list is filtered by.
#[derive(Serialize)]
struct Runs {
    #[serde(flatten)]
    page: Paginated<Run>,
    stats: Stats,
}

/// A request an endpoint answered, or a run of a task.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Run {
    id: String,
    project_id: String,
    #[serde(flatten)]
    name: Name,
    duration: i64,
    recorded_at: String,
    #[serde(rename = "clientIP")]
    client_ip: String,
    /// `null` when it has none.
    attributes: Option<Value>,
    app_version: String,
    server_name: String,
    trace_id: String,
    span_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    parent_span_id: String,
    is_root: bool,
}

#[derive(Serialize)]
#[serde(untagged, rename_all_fields = "camelCase")]
enum Name {
    Endpoint {
        endpoint: String,
        status_code: i64,
        body_size: i64,
        is_stream: bool,
    },
    Task {
        task_name: String,
    },
}

impl Run {
    fn read(row: &telemetry::Row, kind: Kind) -> telemetry::Result<Self> {
        let attributes: Value = row.get("attributes")?;
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            name: match kind {
                Kind::Endpoint => Name::Endpoint {
                    endpoint: row.get("endpoint")?,
                    status_code: row.get("status_code")?,
                    body_size: row.get("body_size")?,
                    is_stream: row.get("is_stream")?,
                },
                Kind::Task => Name::Task {
                    task_name: row.get("task_name")?,
                },
            },
            duration: row.get("duration")?,
            recorded_at: display_date(row.get("recorded_at")?),
            client_ip: row.get("client_ip")?,
            attributes: Some(attributes).filter(has_members),
            app_version: row.get("app_version")?,
            server_name: row.get("server_name")?,
            trace_id: row.get("trace_id")?,
            span_id: row.get("span_id")?,
            parent_span_id: row.get("parent_span_id")?,
            is_root: row.get("is_root")?,
        })
    }
}

/// Whether `value` is an object with something in it.
pub fn has_members(value: &Value) -> bool {
    value.as_object().is_some_and(|members| !members.is_empty())
}

/// An exception or a message on a span.
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct Occurrence {
    exception_hash: String,
    stack_trace: String,
    /// In whole seconds.
    recorded_at: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    attributes: Option<Value>,
}

impl Occurrence {
    fn read(row: &telemetry::Row) -> telemetry::Result<Self> {
        let at = display_date(row.get("recorded_at")?);
        Ok(Self {
            exception_hash: row.get("exception_hash")?,
            stack_trace: row.get("stack_trace")?,
            recorded_at: date(&at).map_or(at, |at| at.to_rfc3339_opts(SecondsFormat::Secs, true)),
            id: None,
            attributes: None,
        })
    }
}

/// What a span is stored as besides a span.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
enum Entity {
    Endpoint(Run),
    Task(Run),
    AiTrace(Value),
    Exception(Occurrence),
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Detail {
    #[serde(flatten)]
    entity: Entity,
    #[serde(flatten)]
    graph: Graph,
    has_spans: bool,
    messages: Vec<Occurrence>,
    #[serde(skip_serializing_if = "Option::is_none")]
    exception: Option<Occurrence>,
}

fn endpoints(
    State(app): State<Arc<App>>,
    project: Project,
    Body(list): Body<List>,
) -> Result<Json<Paginated<Run>>> {
    let _failing = monitoring::error_context("error loading endpoints");
    let _loading = monitoring::span("loading endpoints");
    list.every(&app, &project, Kind::Endpoint)
}

fn tasks(
    State(app): State<Arc<App>>,
    project: Project,
    Body(list): Body<List>,
) -> Result<Json<Paginated<Run>>> {
    let _failing = monitoring::error_context("error loading tasks");
    let _loading = monitoring::span("loading tasks");
    list.every(&app, &project, Kind::Task)
}

fn endpoint_requests(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    Body(list): Body<List>,
) -> Result<Json<Runs>> {
    let name = name(&query, "endpoint")?;
    let _failing = monitoring::error_context("error loading endpoints");
    let loading = monitoring::span("loading endpoint instances");
    let page = list.named(&app, &project, Kind::Endpoint, &name)?;
    drop(loading);
    let stats = monitoring::spanned("loading endpoint stats", &[], || {
        list.stats(&app, &project, Kind::Endpoint, &name)
    })?;
    Ok(Json(Runs { page, stats }))
}

fn task_runs(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    Body(mut list): Body<List>,
) -> Result<Json<Runs>> {
    let name = name(&query, "task")?;
    list.search.clear();
    list.attribute_filters.clear();
    let _failing = monitoring::error_context("error loading tasks by name");
    let loading = monitoring::span("loading task instances");
    let page = list.named(&app, &project, Kind::Task, &name)?;
    drop(loading);
    let stats = monitoring::spanned("loading task stats", &[], || {
        list.stats(&app, &project, Kind::Task, &name)
    })?;
    Ok(Json(Runs { page, stats }))
}

/// The name in the query. The dashboard's own links may carry it encoded twice.
fn name(query: &Query, key: &str) -> Result<String> {
    match query.text(key) {
        "" => Err(err(400, &format!("{key} is required"))),
        name => Ok(percent_decode_str(name).decode_utf8_lossy().into_owned()),
    }
}

impl List {
    fn scope(&self, project: &Project, kind: Kind) -> Scope {
        Scope::new(kind.table(), &project.id, self.from_date, self.to_date)
    }

    /// Every run in the range, newest or largest first whatever else is asked.
    fn every(mut self, app: &App, project: &Project, kind: Kind) -> Result<Json<Paginated<Run>>> {
        self.sort_direction.clear();
        self.read(app, &self.scope(project, kind), kind).map(Json)
    }

    fn named(
        &self,
        app: &App,
        project: &Project,
        kind: Kind,
        name: &str,
    ) -> Result<Paginated<Run>> {
        let attributes = if cfg!(feature = "pgch") {
            "JSONExtract(e.attributes,'Map(String, String)')"
        } else {
            "e.attributes"
        };
        let mut scope = self.scope(project, kind);
        scope.and(&format!("{}=?", kind.column()), [name.into()]);
        let search = self.search.trim();
        if !search.is_empty() {
            scope.and(&any_value(attributes), [search.into()]);
        }
        for filter in &self.attribute_filters {
            if !filter.key.is_empty() {
                let (test, args) = filter.test(attributes);
                scope.and(&test, args);
            }
        }
        self.read(app, &scope, kind)
    }

    fn stats(&self, app: &App, project: &Project, kind: Kind, name: &str) -> Result<Stats> {
        let mut scope = self.scope(project, kind);
        scope.and(&format!("{}=?", kind.column()), [name.into()]);
        let minutes = (self.to_date - self.from_date).num_milliseconds() as f64 / 60_000.;
        Stats::read(&*app.view(None)?, &scope, kind, minutes)
    }

    fn read(&self, app: &App, scope: &Scope, kind: Kind) -> Result<Paginated<Run>> {
        let page = self.pagination.check()?;
        let order = match self.order_by.as_str() {
            "duration" => "duration",
            "status_code" if kind == Kind::Endpoint => "status_code",
            "body_size" if kind == Kind::Endpoint => "body_size",
            _ => "recorded_at",
        };
        let direction = if self.sort_direction == "asc" {
            "ASC"
        } else {
            "DESC"
        };
        let db = app.view(None)?;
        let total = scope.count(&db, "count(*)")?;
        let data = db
            .prepare(&format!(
                "SELECT e.* {} ORDER BY e.{order} {direction} LIMIT {} OFFSET {}",
                scope.from,
                page.size(),
                page.offset()
            ))?
            .query_map(params_from_iter(scope.args.iter()), |row| {
                Run::read(row, kind)
            })?
            .collect::<telemetry::Result<_>>()?;
        Ok(Paginated {
            data,
            pagination: page.of(total),
        })
    }
}

fn endpoint(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<Detail>> {
    let db = app.view(None)?;
    let run = {
        let _loading = monitoring::span("loading endpoint");
        let _failing = monitoring::error_context("error loading endpoint");
        let read = |row: &telemetry::Row| Run::read(row, Kind::Endpoint);
        find(&db, "endpoints_v2", &project.id, id, &body, read)?
            .ok_or_else(|| err(404, "Endpoint not found"))?
    };
    Detail::read(&db, run, Entity::Endpoint, "error loading all exceptions").map(Json)
}

fn task(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<Detail>> {
    let db = app.view(None)?;
    let run = {
        let _loading = monitoring::span("loading task");
        let _failing = monitoring::error_context("error loading task");
        let read = |row: &telemetry::Row| Run::read(row, Kind::Task);
        find(&db, "tasks_v2", &project.id, id, &body, read)?
            .ok_or_else(|| err(404, "Task not found"))?
    };
    Detail::read(&db, run, Entity::Task, "error loading allExceptions").map(Json)
}

/// The record `id` of `table`. The body may name the time the record was made, which spares a look
/// into every day there is.
pub fn find<T>(
    db: &telemetry::Connection,
    table: &str,
    project: &str,
    id: Uuid,
    body: &[u8],
    read: impl Fn(&telemetry::Row) -> telemetry::Result<T>,
) -> telemetry::Result<Option<T>> {
    let mut sql = format!("SELECT * FROM {table} WHERE project_id=? AND id=?");
    let mut args = vec![project.to_owned(), id.to_string()];
    if let Some(bounds) = recorded_at(body).and_then(near) {
        sql += " AND recorded_at BETWEEN ? AND ?";
        args.extend(bounds);
    }
    sql += " ORDER BY recorded_at DESC LIMIT 1";
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    rows.next()?.map(read).transpose()
}

/// The time a request for one record names. It only makes the lookup faster, so a body without one
/// is fine.
pub fn recorded_at(body: &[u8]) -> Option<DateTime<Utc>> {
    #[derive(Deserialize)]
    struct Near {
        #[serde(rename = "recordedAt")]
        at: DateTime<Utc>,
    }
    json::<Near>(body).ok().map(|near| near.at)
}

/// The two days before and after a time that a client may only know roughly.
fn near(at: DateTime<Utc>) -> Option<[String; 2]> {
    let margin = TimeDelta::hours(48);
    let from = at.checked_sub_signed(margin)?;
    let to = at.checked_add_signed(margin)?;
    Some([stamp(from), stamp(to)])
}

impl Detail {
    fn read(
        db: &telemetry::Connection,
        run: Run,
        entity: fn(Run) -> Entity,
        failing: &'static str,
    ) -> Result<Self> {
        let at = date(&run.recorded_at)?;
        let graph = {
            let _failing = monitoring::error_context("error loading spans");
            monitoring::spanned("loading spans", &[], || {
                Graphs::new(db).read(&run.project_id, &run.trace_id, &run.span_id, at)
            })?
        };
        let _loading = monitoring::span("loading exceptions");
        let _failing = monitoring::error_context(failing);
        let mut subtree = HashSet::from([run.span_id.as_str()]);
        subtree.extend(graph.spans.iter().map(|span| span.span_id.as_str()));
        let mut messages = vec![];
        let mut exception = None;
        if !run.trace_id.is_empty() {
            let lookup = Lookup::around(&run.project_id, &run.trace_id, at, TimeDelta::hours(24))?;
            let mut statement = db.prepare(&format!(
                "SELECT * FROM exceptions_v2 WHERE {} ORDER BY recorded_at",
                Lookup::TEST
            ))?;
            let mut rows = statement.query(params_from_iter(lookup.args()))?;
            while let Some(row) = rows.next()? {
                if !subtree.contains(row.get::<_, String>("span_id")?.as_str()) {
                    continue;
                }
                let mut occurrence = Occurrence::read(row)?;
                if row.get("is_message")? {
                    occurrence.id = Some(row.get("id")?);
                    occurrence.attributes = Some(row.get("attributes")?).filter(has_members);
                    messages.push(occurrence);
                } else {
                    exception.get_or_insert(occurrence);
                }
            }
        }
        Ok(Self {
            has_spans: !graph.spans.is_empty(),
            entity: entity(run),
            graph,
            messages,
            exception,
        })
    }
}
