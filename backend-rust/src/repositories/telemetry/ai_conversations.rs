//! Conversations: the calls that share an id, each of them a turn.

use std::collections::BTreeSet;

use super::{
    ai_traces::{names, scope},
    grouped::{Grouped, distinct, number, whole_sum},
    scope::Scope,
    store::ai_conversations::page,
};
use crate::{
    db::telemetry::{self, contains},
    error::Result,
    models::ai_trace::{Conversation, ConversationSearch, Facets, Search, Thresholds},
};

/// The conversations `search` asks for, how many there are, and what sets one of them apart.
pub fn list(
    db: &telemetry::Connection,
    project: &str,
    search: &ConversationSearch,
) -> Result<(Vec<Conversation>, usize, Thresholds)> {
    page(db, &groups(project, search), &search.base)
}

fn groups(project: &str, search: &ConversationSearch) -> Grouped<Conversation> {
    let mut scope = scope(&search.base, project);
    scope.and("e.conversation_id!=''", []);
    filter(search, &mut scope);
    let having = if search.flagged_only {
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
        read,
    }
}

/// Keeps the conversations of which one turn meets every filter, with all of their turns.
fn filter(search: &ConversationSearch, scope: &mut Scope) {
    let mut tests = Vec::new();
    let mut args = scope.args.clone();
    if !search.base.search.is_empty() {
        let columns = [
            "conversation_id",
            "user_id",
            "model",
            "tool_names",
            "flagged_terms",
        ];
        tests.push(format!("({})", columns.map(contains).join(" OR ")));
        args.extend(columns.map(|_| search.base.search.clone()));
    }
    for (value, test) in [
        (&search.user_id, "user_id=?"),
        (&search.model, "model=?"),
        (
            &search.tool_name,
            "instr(','||tool_names||',',','||?||',')>0",
        ),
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

fn read(row: &telemetry::Row) -> Result<Conversation> {
    let set = |column: &str| -> Result<_> {
        Ok(names(&row.get::<_, String>(column)?).collect::<BTreeSet<_>>())
    };
    Ok(Conversation {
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

/// What the conversations in the range can be filtered by.
pub fn facets(db: &telemetry::Connection, project: &str, search: &Search) -> Result<Facets> {
    let scope = scope(search, project);
    let values = |column: &str, tail: &str| -> Result<Vec<String>> {
        let sql = format!(
            "SELECT DISTINCT e.{column} {} AND e.{column}!='' {tail}",
            scope.from
        );
        telemetry::collect(db, &sql, &scope.args, |row| Ok(row.get(0)?))
    };
    Ok(Facets {
        models: values("model", "ORDER BY e.model LIMIT 200")?,
        tools: values("tool_names", "LIMIT 500")?
            .iter()
            .flat_map(|column| names(column))
            .collect(),
    })
}
