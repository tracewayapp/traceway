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

use crate::{
    app::App,
    error::{Result, err},
    middleware::{
        auth::Identity,
        extract::{Raw, json as parse},
    },
    models::{
        span::{Graph, valid_trace},
        trace_node::{Entity, Node},
    },
    repositories::{
        telemetry::{
            span_graph::{self, Graphs},
            spans::Lookup,
            trace_nodes,
        },
        transactional::projects,
    },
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
    let projects = projects::names_for_user(&*app.read()?, user.id)?;
    let db = app.view(None)?;

    let (mut nodes, exceptions) = trace_nodes::find(&db, &projects, &trace, at)?;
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
