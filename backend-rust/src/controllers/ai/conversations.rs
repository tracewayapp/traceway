//! Conversations: the calls that share an id, each of them a turn.

use std::{collections::BTreeSet, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use super::{
    Call, Payload, Search,
    grouped::{Grouped, distinct, number, whole_sum},
    names,
};
use crate::{
    app::App,
    controllers::{
        account::Project,
        groups::{self, contains},
    },
    db::telemetry,
    error::{Result, err},
    middleware::extract::Body,
    models::page::Pagination,
    monitoring,
    time::stamp,
};

/// Turns of a conversation that are shown, and those of them that come with what was said.
const MAX_TURNS: usize = 1000;
const MAX_PAYLOADS: usize = 200;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct GroupedSearch {
    #[serde(flatten)]
    base: Search,
    #[serde(default)]
    user_id: String,
    #[serde(default)]
    model: String,
    #[serde(default)]
    tool_name: String,
    #[serde(default)]
    flagged_only: bool,
}

#[derive(Serialize)]
pub(super) struct Conversations {
    data: Vec<Conversation>,
    pagination: Pagination,
    thresholds: Thresholds,
    facets: Facets,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Conversation {
    conversation_id: String,
    user_id: String,
    turns: i64,
    total_tokens: i64,
    total_cost: f64,
    tool_call_count: i64,
    tool_names: BTreeSet<String>,
    models: BTreeSet<String>,
    flagged: bool,
    flagged_terms: BTreeSet<String>,
    first_seen: DateTime<Utc>,
    last_seen: DateTime<Utc>,
}

/// What sets a conversation apart from the others in the range.
#[derive(Serialize)]
struct Thresholds {
    #[serde(rename = "p95Cost")]
    cost: f64,
    #[serde(rename = "p95Turns")]
    turns: f64,
}

/// What the conversations in the range can be filtered by.
#[derive(Serialize)]
struct Facets {
    models: Vec<String>,
    tools: BTreeSet<String>,
}

impl Conversation {
    fn read(row: &telemetry::Row) -> Result<Self> {
        let set = |column: &str| -> Result<_> {
            Ok(names(&row.get::<_, String>(column)?).collect::<BTreeSet<_>>())
        };
        Ok(Self {
            conversation_id: row.get("conversation_id")?,
            user_id: row.get("user_id")?,
            turns: row.get("turns")?,
            total_tokens: row.get("total_tokens")?,
            total_cost: number(row, "total_cost")?,
            tool_call_count: row.get("tool_call_count")?,
            tool_names: set("tool_names")?,
            models: set("models")?,
            flagged: row.get("flagged")?,
            flagged_terms: set("flagged_terms")?,
            first_seen: telemetry::time(row.get("first_seen")?)?,
            last_seen: telemetry::time(row.get("last_seen")?)?,
        })
    }
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<GroupedSearch>,
) -> Result<Json<Conversations>> {
    let page = search.base.pagination.check()?;
    let _loading = monitoring::span("loading ai conversations");
    let db = app.view(None)?;
    let facets = Facets::read(&db, &search.base.scope(&project.id))?;
    let conversations = search.groups(&project.id);
    let (data, count, thresholds) = if cfg!(feature = "pgch") {
        let (count, thresholds) = Thresholds::read(&db, &conversations)?;
        (conversations.page(&db, &search.base)?, count, thresholds)
    } else {
        let all = conversations.all(&db)?;
        let (count, thresholds) = (all.len(), Thresholds::of(&all));
        (conversations.cut(all, &search.base), count, thresholds)
    };
    Ok(Json(Conversations {
        data,
        pagination: page.of(count),
        thresholds,
        facets,
    }))
}

impl GroupedSearch {
    fn groups(&self, project: &str) -> Grouped<Conversation> {
        let mut scope = self.base.scope(project);
        scope.and("e.conversation_id!=''", []);
        self.filter(&mut scope);
        let having = if self.flagged_only {
            " HAVING max(e.flagged)=1"
        } else {
            ""
        };
        Grouped {
            columns: vec![
                ("conversation_id", "e.conversation_id".into()),
                ("user_id", "max(e.user_id)".into()),
                ("turns", "count(*)".into()),
                ("total_tokens", whole_sum("e.total_tokens")),
                ("total_cost", "sum(e.total_cost)".into()),
                ("tool_call_count", whole_sum("e.tool_call_count")),
                ("tool_names", distinct("e.tool_names")),
                ("models", distinct("e.model")),
                ("flagged", "max(e.flagged)".into()),
                ("flagged_terms", distinct("e.flagged_terms")),
                ("first_seen", "min(e.recorded_at)".into()),
                ("last_seen", "max(e.recorded_at)".into()),
            ],
            from: format!("{} GROUP BY e.conversation_id{having}", scope.from),
            args: scope.args,
            orders: &[
                ("last_seen", |a, b| a.last_seen.cmp(&b.last_seen)),
                ("first_seen", |a, b| a.first_seen.cmp(&b.first_seen)),
                ("turns", |a, b| a.turns.cmp(&b.turns)),
                ("total_tokens", |a, b| a.total_tokens.cmp(&b.total_tokens)),
                ("total_cost", |a, b| a.total_cost.total_cmp(&b.total_cost)),
                ("tool_call_count", |a, b| {
                    a.tool_call_count.cmp(&b.tool_call_count)
                }),
                ("user_id", |a, b| a.user_id.cmp(&b.user_id)),
            ],
            read: Conversation::read,
        }
    }

    /// Keeps the conversations of which one turn meets every filter, with all of their turns.
    fn filter(&self, scope: &mut groups::Scope) {
        let mut tests = Vec::new();
        let mut args = scope.args.clone();
        let search = &self.base.search;
        if !search.is_empty() {
            let columns = [
                "conversation_id",
                "user_id",
                "model",
                "tool_names",
                "flagged_terms",
            ];
            tests.push(format!("({})", columns.map(contains).join(" OR ")));
            args.extend(columns.map(|_| search.clone()));
        }
        for (value, test) in [
            (&self.user_id, "user_id=?"),
            (&self.model, "model=?"),
            (&self.tool_name, "instr(','||tool_names||',',','||?||',')>0"),
        ] {
            if !value.is_empty() {
                tests.push(test.to_owned());
                args.push(value.clone());
            }
        }
        if !tests.is_empty() {
            let one_of = format!(
                "e.conversation_id IN (SELECT conversation_id FROM ai_traces_v2
                WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND conversation_id!='' AND {})",
                tests.join(" AND ")
            );
            scope.and(&one_of, args);
        }
    }
}

impl Thresholds {
    fn of(conversations: &[Conversation]) -> Self {
        let costs = conversations.iter().map(|c| c.total_cost);
        let turns = conversations.iter().map(|c| c.turns as f64);
        Self {
            cost: percentile(costs.collect(), 0.95),
            turns: percentile(turns.collect(), 0.95),
        }
    }

    /// The thresholds as ClickHouse computes them, and the number of conversations.
    fn read(
        db: &telemetry::Connection,
        conversations: &Grouped<Conversation>,
    ) -> Result<(usize, Self)> {
        let sql = format!(
            "SELECT count(*) AS conversations,quantile(0.95)(total_cost) AS p95_cost,quantile(0.95)(turns) AS p95_turns FROM ({})",
            conversations.select()
        );
        let found = telemetry::collect(db, &sql, &conversations.args, |row| {
            let thresholds = Self {
                cost: number(row, "p95_cost")?,
                turns: number(row, "p95_turns")?,
            };
            Ok((row.get("conversations")?, thresholds))
        })?;
        found.into_iter().next().ok_or_else(|| err(500, ""))
    }
}

/// The value `q` of the way through `values`, between two of them where it falls there.
fn percentile(mut values: Vec<f64>, q: f64) -> f64 {
    values.sort_unstable_by(f64::total_cmp);
    let Some(last) = values.len().checked_sub(1) else {
        return 0.;
    };
    let position = last as f64 * q;
    let (low, high) = (
        values[position.floor() as usize],
        values[position.ceil() as usize],
    );
    low * (1. - position.fract()) + high * position.fract()
}

impl Facets {
    fn read(db: &telemetry::Connection, scope: &groups::Scope) -> Result<Self> {
        let values = |column: &str, tail: &str| -> Result<Vec<String>> {
            let sql = format!(
                "SELECT DISTINCT e.{column} {} AND e.{column}!='' {tail}",
                scope.from
            );
            telemetry::collect(db, &sql, &scope.args, |row| Ok(row.get(0)?))
        };
        Ok(Self {
            models: values("model", "ORDER BY e.model LIMIT 200")?,
            tools: values("tool_names", "LIMIT 500")?
                .iter()
                .flat_map(|column| names(column))
                .collect(),
        })
    }
}

/// One conversation. Without a bound, that side of the range is open.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Lookup {
    #[serde(default)]
    conversation_id: String,
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
}

#[derive(Serialize)]
pub(super) struct Turns {
    data: Vec<Turn>,
    stats: Stats,
}

#[derive(Serialize)]
struct Turn {
    #[serde(flatten)]
    call: Call,
    #[serde(flatten)]
    payload: Payload,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Stats {
    turns: usize,
    total_tokens: i64,
    total_cost: f64,
    tool_call_count: i64,
    /// In milliseconds.
    avg_duration: f64,
    models: BTreeSet<String>,
    flagged: bool,
    flagged_terms: BTreeSet<String>,
    user_id: String,
    first_seen: Option<DateTime<Utc>>,
    last_seen: Option<DateTime<Utc>>,
}

impl Stats {
    fn of(calls: &[Call]) -> Self {
        let duration: f64 = calls.iter().map(|call| call.duration as f64).sum();
        let user = calls.iter().rfind(|call| !call.user_id.is_empty());
        let models = calls.iter().map(|call| call.model.clone());
        Self {
            turns: calls.len(),
            total_tokens: calls.iter().map(|call| call.total_tokens).sum(),
            total_cost: calls.iter().map(|call| call.total_cost).sum(),
            tool_call_count: calls.iter().map(|call| call.tool_call_count).sum(),
            avg_duration: duration / calls.len().max(1) as f64 / 1e6,
            models: models.filter(|model| !model.is_empty()).collect(),
            flagged: calls.iter().any(|call| call.flagged),
            flagged_terms: calls
                .iter()
                .flat_map(|call| call.flagged_terms.iter().cloned())
                .collect(),
            user_id: user.map(|call| call.user_id.clone()).unwrap_or_default(),
            first_seen: calls.first().map(|call| call.recorded_at),
            last_seen: calls.last().map(|call| call.recorded_at),
        }
    }
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(lookup): Body<Lookup>,
) -> Result<Json<Turns>> {
    if lookup.conversation_id.is_empty() {
        return Err(err(400, "conversationId is required"));
    }
    let _loading = monitoring::span("loading ai conversation");
    let mut sql = "SELECT * FROM ai_traces_v2 WHERE project_id=? AND conversation_id=?".to_owned();
    let mut args = vec![project.id, lookup.conversation_id];
    for (bound, test) in [
        (lookup.from_date, " AND recorded_at>=?"),
        (lookup.to_date, " AND recorded_at<=?"),
    ] {
        if let Some(at) = bound {
            sql += test;
            args.push(stamp(at));
        }
    }
    sql += &format!(" ORDER BY recorded_at LIMIT {MAX_TURNS}");
    let calls = telemetry::collect(&*app.view(None)?, &sql, args, Call::read)?;
    if calls.is_empty() {
        return Err(err(404, "Conversation not found"));
    }
    let stats = Stats::of(&calls);
    let turn = |(index, call): (usize, Call)| {
        let payload = if index < MAX_PAYLOADS {
            call.payload().unwrap_or_default()
        } else {
            Payload::default()
        };
        Turn { call, payload }
    };
    let data = calls.into_iter().enumerate().map(turn).collect();
    Ok(Json(Turns { data, stats }))
}

#[cfg(test)]
mod tests {
    use super::percentile;

    #[test]
    fn a_percentile_lies_between_two_values() {
        assert_eq!(percentile(vec![], 0.95), 0.);
        assert_eq!(percentile(vec![3., 1.], 0.5), 2.);
        assert_eq!(percentile(vec![7.], 0.95), 7.);
    }
}
