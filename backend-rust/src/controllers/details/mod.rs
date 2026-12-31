//! Endpoint requests and task runs one by one, each with the spans and exceptions under it.

mod chart;
mod distributed;

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use chrono::{DateTime, Utc};
use percent_encoding::percent_decode_str;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::{
    app::App,
    controllers::filters::suggestions,
    db::telemetry,
    error::{Result, err, validation},
    middleware::{
        endpoint::{Role, allow},
        extract::{Body, Query, Raw, json},
    },
    models::{
        attribute_filter::AttributeFilter,
        filter::{Listing, Suggest},
        page::{Page, Paginated},
        project::Project,
        run::{Kind, Run, RunStats},
        span::Graph,
        trace_node::{Entity, TraceException},
    },
    monitoring,
    repositories::telemetry::{
        runs, scope::Scope, span_graph::Graphs, suggestions::Source, trace_exceptions,
    },
    time::date,
};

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
    attribute_filters: Vec<AttributeFilter>,
    pagination: Page,
    /// Only for the requests of one endpoint.
    suggest: Option<Suggest>,
}

/// The runs of one name, with statistics of all of them, whatever the list is filtered by.
#[derive(Serialize)]
struct Runs {
    #[serde(flatten)]
    page: Paginated<Run>,
    stats: RunStats,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Detail {
    #[serde(flatten)]
    entity: Entity,
    #[serde(flatten)]
    graph: Graph,
    has_spans: bool,
    messages: Vec<TraceException>,
    #[serde(skip_serializing_if = "Option::is_none")]
    exception: Option<TraceException>,
}

fn endpoints(
    State(app): State<Arc<App>>,
    project: Project,
    Body(list): Body<List>,
) -> Result<Json<Paginated<Run>>> {
    let _loading = monitoring::span("loading endpoints");
    list.every(&app, &project, Kind::Endpoint)
}

fn tasks(
    State(app): State<Arc<App>>,
    project: Project,
    Body(list): Body<List>,
) -> Result<Json<Paginated<Run>>> {
    let _loading = monitoring::span("loading tasks");
    list.every(&app, &project, Kind::Task)
}

fn endpoint_requests(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    Body(list): Body<List>,
) -> Result<Json<Listing<Runs>>> {
    let name = name(&query, "endpoint")?;
    if let Some(suggest) = &list.suggest {
        list.pagination.check()?;
        let scope = list.named_scope(&project, Kind::Endpoint, &name);
        let source = Source {
            from: scope.from,
            args: scope.args,
            fields: &[],
            attributes: &[(runs::ATTRIBUTES, "")],
        };
        let suggestions = suggestions(&app, suggest, (list.from_date, list.to_date), source)?;
        return Ok(Json(Listing::Suggestions(suggestions)));
    }
    let loading = monitoring::span("loading endpoint instances");
    let page = list.named(&app, &project, Kind::Endpoint, &name)?;
    drop(loading);
    let stats = monitoring::spanned("loading endpoint stats", &[], || {
        list.stats(&app, &project, Kind::Endpoint, &name)
    })?;
    Ok(Json(Listing::Rows(Runs { page, stats })))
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
    /// Every run in the range, newest or largest first whatever else is asked.
    fn every(mut self, app: &App, project: &Project, kind: Kind) -> Result<Json<Paginated<Run>>> {
        self.sort_direction.clear();
        let scope = Scope::new(kind.table(), &project.id, self.from_date, self.to_date);
        self.read(app, &scope, kind).map(Json)
    }

    fn named(
        &self,
        app: &App,
        project: &Project,
        kind: Kind,
        name: &str,
    ) -> Result<Paginated<Run>> {
        self.read(app, &self.named_scope(project, kind, name), kind)
    }

    /// The runs of one name that pass the filters.
    fn named_scope(&self, project: &Project, kind: Kind, name: &str) -> Scope {
        let mut scope = runs::named(kind, name, &project.id, self.from_date, self.to_date);
        runs::filter(&mut scope, &self.search, &self.attribute_filters);
        scope
    }

    fn stats(&self, app: &App, project: &Project, kind: Kind, name: &str) -> Result<RunStats> {
        let scope = runs::named(kind, name, &project.id, self.from_date, self.to_date);
        let minutes = (self.to_date - self.from_date).num_milliseconds() as f64 / 60_000.;
        runs::stats(&*app.view(None)?, &scope, kind, minutes)
    }

    fn read(&self, app: &App, scope: &Scope, kind: Kind) -> Result<Paginated<Run>> {
        let page = self.pagination.check()?;
        let ascending = self.sort_direction == "asc";
        let db = app.view(None)?;
        let (data, total) = runs::list(&db, kind, scope, &self.order_by, ascending, page)?;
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
        runs::find(&db, Kind::Endpoint, &project.id, id, recorded_at(&body))?
            .ok_or_else(|| err(404, "Endpoint not found"))?
    };
    Detail::read(&db, run, Entity::Endpoint).map(Json)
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
        runs::find(&db, Kind::Task, &project.id, id, recorded_at(&body))?
            .ok_or_else(|| err(404, "Task not found"))?
    };
    Detail::read(&db, run, Entity::Task).map(Json)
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

impl Detail {
    fn read(db: &telemetry::Connection, run: Run, entity: fn(Run) -> Entity) -> Result<Self> {
        let at = date(&run.recorded_at)?;
        let graph = monitoring::spanned("loading spans", &[], || {
            Graphs::new(db).read(&run.project_id, &run.trace_id, &run.span_id, at)
        })?;
        let _loading = monitoring::span("loading exceptions");
        let mut subtree = HashSet::from([run.span_id.as_str()]);
        subtree.extend(graph.spans.iter().map(|span| span.span_id.as_str()));
        let (messages, exception) = if run.trace_id.is_empty() {
            (vec![], None)
        } else {
            trace_exceptions::on_spans(db, &run.project_id, &run.trace_id, at, &subtree)?
        };
        Ok(Self {
            has_spans: !graph.spans.is_empty(),
            entity: entity(run),
            graph,
            messages,
            exception,
        })
    }
}
