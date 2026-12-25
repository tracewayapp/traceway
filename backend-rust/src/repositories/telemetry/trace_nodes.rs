//! What a trace is made of besides its spans: requests, task runs, AI calls and exceptions.

use std::collections::HashSet;

use chrono::{DateTime, TimeDelta, Utc};

use super::{ai_traces, runs, spans::Lookup, trace_exceptions};
use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
    models::{
        run::Kind,
        trace_node::{Entity, Node},
    },
    time::{date, display_date},
};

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
            Self::Endpoints => Entity::Endpoint(runs::read(row, Kind::Endpoint)?),
            Self::Tasks => Entity::Task(runs::read(row, Kind::Task)?),
            Self::AiTraces => Entity::AiTrace(ai_traces::read(row)?.into()),
            Self::Exceptions => Entity::Exception(trace_exceptions::read(row)?),
        })
    }
}

/// What the trace is made of, and the exceptions in it, each by kind and time.
pub fn find(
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
