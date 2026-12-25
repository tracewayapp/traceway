//! One trace across every project its reader can see: what each service did, and under which other.

use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};

use super::{Entity, Occurrence, Run};
use crate::{
    app::App,
    controllers::ai,
    db::telemetry::{self, params_from_iter},
    error::{Result, err},
    middleware::{
        auth::Identity,
        extract::{Raw, json as parse},
    },
    models::{
        run::Kind,
        span::{Graph, Span, Status, valid_trace},
    },
    repositories::telemetry::{
        span_graph::{self, Graphs},
        spans::Lookup,
    },
    time::{date, display_date},
};

/// How many parents up from a span the service that owns it is looked for.
const MAX_DEPTH: usize = 10_000;

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    /// Now, when it is left out.
    recorded_at: Option<DateTime<Utc>>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Trace {
    trace_id: String,
    nodes: Vec<Node>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Node {
    project_id: String,
    project_name: String,
    trace_type: &'static str,
    trace_id: String,
    span_id: String,
    #[serde(flatten)]
    entity: Entity,
    #[serde(skip_serializing_if = "Option::is_none")]
    parent_entity_span_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    exception: Option<Occurrence>,
    #[serde(skip_serializing_if = "Option::is_none")]
    span_graph_status: Option<Status>,
    spans: Vec<Span>,
    #[serde(skip)]
    at: DateTime<Utc>,
}

/// The tables whose rows are nodes of a trace.
#[derive(Clone, Copy, PartialEq, Eq, Hash)]
enum Source {
    Endpoints,
    Tasks,
    AiTraces,
    Exceptions,
}

impl Source {
    const ALL: [Self; 4] = [
        Self::Endpoints,
        Self::Tasks,
        Self::AiTraces,
        Self::Exceptions,
    ];

    fn rows(self) -> &'static str {
        match self {
            Self::Endpoints => "endpoints_v2 WHERE",
            Self::Tasks => "tasks_v2 WHERE",
            Self::AiTraces => "ai_traces_v2 WHERE",
            Self::Exceptions => "exceptions_v2 WHERE is_message=0 AND",
        }
    }

    fn trace_type(self) -> &'static str {
        match self {
            Self::Endpoints => "endpoint",
            Self::Tasks => "task",
            Self::AiTraces => "ai_trace",
            Self::Exceptions => "exception",
        }
    }

    fn read(self, row: &telemetry::Row) -> Result<Entity> {
        Ok(match self {
            Self::Endpoints => Entity::Endpoint(Run::read(row, Kind::Endpoint)?),
            Self::Tasks => Entity::Task(Run::read(row, Kind::Task)?),
            Self::AiTraces => Entity::AiTrace(ai::Call::read(row)?.into()),
            Self::Exceptions => Entity::Exception(Occurrence::read(row)?),
        })
    }
}

pub fn read(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(trace): Path<String>,
    Raw(body): Raw,
) -> Result<Json<Trace>> {
    let trace = trace.trim().replace('-', "").to_lowercase();
    if !valid_trace(&trace) {
        return Err(err(400, "Invalid traceId"));
    }
    let request = if body.trim_ascii().is_empty() {
        Request::default()
    } else {
        parse(&body).map_err(|_| err(400, "Invalid distributed trace request"))?
    };
    let at = request.recorded_at.unwrap_or_else(Utc::now);
    let projects = app
        .read()?
        .prepare(
            "SELECT p.id,p.name FROM projects p
            JOIN organization_users m ON m.organization_id=p.organization_id WHERE m.user_id=?",
        )?
        .query_map([user.id], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(String, String)>>>()?;
    let db = app.view(None)?;

    let (mut nodes, exceptions) = find_nodes(&db, &projects, &trace, at)?;
    let owners = Owners::new(&nodes);
    let mut parents = HashMap::new();
    if let Some(first) = nodes.iter().chain(&exceptions).map(|node| node.at).min() {
        // A service between promoted spans may have no promoted entities of its own.
        for (project, _) in &projects {
            let lookup = Lookup::around(project, &trace, first, TimeDelta::hours(24))?;
            parents.extend(span_graph::parents(&db, &lookup)?);
        }
    }
    let linked: Vec<_> = nodes
        .iter()
        .enumerate()
        .map(|(at, node)| {
            let parent = parents.get(&node.span_id)?;
            let owner = owners.nearest(&parents, &node.project_id, parent)?;
            (owner != at).then(|| nodes[owner].span_id.clone())
        })
        .collect();
    for (node, parent) in nodes.iter_mut().zip(linked) {
        node.parent_entity_span_id = parent;
    }
    for exception in exceptions {
        let owner = owners.nearest(&parents, &exception.project_id, &exception.span_id);
        match (owner, exception.entity) {
            (Some(owner), Entity::Exception(occurrence)) => {
                nodes[owner].exception.get_or_insert(occurrence);
            }
            (_, entity) => nodes.push(Node {
                entity,
                ..exception
            }),
        }
    }
    let mut graphs = Graphs::new(&db);
    for node in &mut nodes {
        if !node.span_id.is_empty() {
            let Graph { status, spans } =
                graphs.read(&node.project_id, &trace, &node.span_id, node.at)?;
            node.span_graph_status = Some(status);
            node.spans = spans;
        }
    }
    Ok(Json(Trace {
        trace_id: trace,
        nodes,
    }))
}

/// What the trace is made of, and the exceptions in it, each by kind and time.
fn find_nodes(
    db: &telemetry::Connection,
    projects: &[(String, String)],
    trace: &str,
    at: DateTime<Utc>,
) -> Result<(Vec<Node>, Vec<Node>)> {
    let mut nodes = vec![];
    let mut exceptions = vec![];
    // A retried upload can store a row twice.
    let mut seen = HashSet::new();
    for source in Source::ALL {
        let mut statement = db.prepare(&format!(
            "SELECT * FROM {} {} ORDER BY recorded_at",
            source.rows(),
            Lookup::TEST
        ))?;
        let mut found = vec![];
        for (project, name) in projects {
            let lookup = Lookup::around(project, trace, at, TimeDelta::hours(48))?;
            let mut rows = statement.query(params_from_iter(lookup.args()))?;
            while let Some(row) = rows.next()? {
                let span: String = row.get("span_id")?;
                if !seen.insert((project, source, row.get::<_, String>("id")?, span.clone())) {
                    continue;
                }
                found.push(Node {
                    project_id: project.clone(),
                    project_name: name.clone(),
                    trace_type: source.trace_type(),
                    trace_id: trace.into(),
                    span_id: span,
                    entity: source.read(row)?,
                    parent_entity_span_id: None,
                    exception: None,
                    span_graph_status: None,
                    spans: vec![],
                    at: date(&display_date(row.get("recorded_at")?))?,
                });
            }
        }
        found.sort_by_key(|node| node.at);
        if source == Source::Exceptions {
            exceptions = found;
        } else {
            nodes.extend(found);
        }
    }
    Ok((nodes, exceptions))
}

/// Which nodes stand for a span. Two services may report the same one.
struct Owners(HashMap<String, Vec<(String, usize)>>);

impl Owners {
    fn new(nodes: &[Node]) -> Self {
        let mut owners = HashMap::<_, Vec<_>>::new();
        for (at, node) in nodes.iter().enumerate() {
            let same = owners.entry(node.span_id.clone()).or_default();
            same.push((node.project_id.clone(), at));
        }
        Self(owners)
    }

    /// The node of `span` or of the closest span above it, preferably in `project`.
    fn nearest(
        &self,
        parents: &HashMap<String, String>,
        project: &str,
        span: &str,
    ) -> Option<usize> {
        let mut visited = HashSet::new();
        let mut current = span;
        for _ in 0..MAX_DEPTH {
            if current.is_empty() || !visited.insert(current) {
                return None;
            }
            if let Some(nodes) = self.0.get(current) {
                let own = nodes.iter().find(|(owner, _)| owner == project);
                return own.or(nodes.first()).map(|(_, at)| *at);
            }
            current = parents.get(current)?;
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_span_belongs_to_the_closest_node_above_it() {
        let node = |project: &str, at| (project.to_owned(), at);
        let owners = Owners(HashMap::from([
            ("a".into(), vec![node("web", 0)]),
            ("b".into(), vec![node("web", 1), node("api", 2)]),
        ]));
        let parents = [("c", "b"), ("d", "c"), ("x", "y"), ("y", "x"), ("e", "")];
        let parents = HashMap::from(parents.map(|(span, parent)| (span.into(), parent.into())));
        let nearest = |project, span| owners.nearest(&parents, project, span);
        assert_eq!(nearest("api", "d"), Some(2));
        assert_eq!(nearest("other", "d"), Some(1));
        assert_eq!(nearest("web", "a"), Some(0));
        assert_eq!(nearest("web", "x"), None);
        assert_eq!(nearest("web", "e"), None);
        assert_eq!(nearest("web", "unknown"), None);
    }
}
