//! The request, task run or AI call an exception happened in.

use std::collections::HashMap;

use chrono::TimeDelta;

use crate::{
    controllers::details::graph::{Lookup, parents},
    db::telemetry::{self, params_from_iter},
    error::Result,
    models::issue::Owner,
    time::{date, display_date},
};

/// How many parents up from the exception's span an owner is looked for.
const MAX_DEPTH: usize = 10_000;

/// Where owners are stored. Of several on one span the last counts, so an endpoint comes before a
/// task and that before an AI call.
const TABLES: [(&str, &str, &str, &str); 3] = [
    ("ai_trace", "ai_traces_v2", "trace_name", "0"),
    ("task", "tasks_v2", "task_name", "0"),
    ("endpoint", "endpoints_v2", "endpoint", "status_code"),
];

/// What `span` is, or the nearest span above it that is one of those.
pub fn find(
    db: &telemetry::Connection,
    project: &str,
    trace: &str,
    span: &str,
    recorded_at: &str,
) -> Result<Option<Owner>> {
    let lookup = Lookup::around(project, trace, date(recorded_at)?, TimeDelta::hours(24))?;
    let mut owners = HashMap::new();
    for (trace_type, table, name, status) in TABLES {
        let mut statement = db.prepare(&format!(
            "SELECT span_id,id,{name},duration,recorded_at,{status} FROM {table} WHERE {} ORDER BY {table}.recorded_at",
            Lookup::TEST
        ))?;
        let mut rows = statement.query(params_from_iter(lookup.args()))?;
        while let Some(row) = rows.next()? {
            let owner = Owner {
                trace_type,
                id: row.get(1)?,
                name: row.get(2)?,
                duration: row.get(3)?,
                recorded_at: display_date(row.get(4)?),
                status_code: row.get(5)?,
                trace_id: trace.to_owned(),
            };
            owners.insert(row.get::<_, String>(0)?, owner);
        }
    }
    if owners.is_empty() || owners.contains_key(span) {
        return Ok(owners.remove(span));
    }
    let parents = parents(db, &lookup)?;
    let above = std::iter::successors(parents.get(span), |span| parents.get(*span));
    Ok(above.take(MAX_DEPTH).find_map(|span| owners.remove(span)))
}
