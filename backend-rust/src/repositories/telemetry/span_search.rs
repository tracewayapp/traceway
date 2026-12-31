//! The spans a search of the explorer finds.

use serde_json::json;

use super::{
    fields,
    spans::{self, SETTINGS, START, winning},
};
use crate::{
    db::telemetry::{self, params_from_iter},
    models::{
        page::Page,
        span::Span,
        span_filter::{Condition, Field, SpanAttribute, SpanFilter},
    },
    time::stamp,
};

const MAX_SERVICES: usize = 100;

/// The spans a filter selects, as the end of a SELECT and what it binds.
pub struct Found {
    pub sql: String,
    /// The project and the range come first.
    pub args: Vec<String>,
}

pub fn select(filter: &SpanFilter) -> Found {
    let mut scope = "project_id=? AND recorded_at BETWEEN ? AND ?".to_owned();
    let mut args = vec![filter.project.clone(), stamp(filter.from), stamp(filter.to)];
    // All rows of a span have its trace, so the ones of others need no comparing.
    let (traces, others): (Vec<_>, Vec<_>) = filter
        .conditions
        .iter()
        .partition(|condition| condition.field == Field::Trace);
    for condition in traces {
        add(condition, &mut scope, &mut args);
    }
    let mut sql = winning(&scope);
    for condition in others {
        add(condition, &mut sql, &mut args);
    }
    if !filter.name.is_empty() {
        sql += " AND instr(lower(name),lower(?))>0";
        args.push(filter.name.clone());
    }
    for (compared, limit) in [(">=", filter.shortest), ("<=", filter.longest)] {
        if limit > 0. {
            sql += &format!(" AND duration{compared}?");
            args.push(((limit * 1e6) as i64).to_string());
        }
    }
    for attribute in &filter.attributes {
        test(attribute, &mut sql, &mut args);
    }
    Found { sql, args }
}

fn add(condition: &Condition, sql: &mut String, args: &mut Vec<String>) {
    let column = match condition.field {
        Field::Service => "service_name",
        Field::Trace => "trace_id",
        Field::Kind => "span_kind",
        Field::Status => "status_code",
    };
    *sql += &format!(" AND {}", fields::test(column, condition.operator));
    args.push(condition.value.clone());
}

fn test(attribute: &SpanAttribute, sql: &mut String, args: &mut Vec<String>) {
    const COLUMN: &str = "span_attributes";
    args.push(format!("$.{}", json!(attribute.key)));
    let value = telemetry::json_value(COLUMN);
    let test = if attribute.exists {
        telemetry::json_has(COLUMN)
    } else {
        args.push(attribute.value.clone());
        if attribute.contains {
            format!("instr(lower(coalesce({value},'')),lower(?))>0")
        } else {
            format!("coalesce({value},'')=?")
        }
    };
    let not = if attribute.exclude { "NOT " } else { "" };
    *sql += &format!(" AND {not}({test})");
}

pub fn count(db: &telemetry::Connection, found: &Found) -> telemetry::Result<usize> {
    let Found { sql, args } = found;
    db.query_row(
        &format!("SELECT count(*) FROM {sql}{SETTINGS}"),
        params_from_iter(args),
        |row| row.get(0),
    )
}

pub fn list(
    db: &telemetry::Connection,
    found: &Found,
    order_by: &str,
    page: Page,
) -> telemetry::Result<Vec<Span>> {
    let Found { sql, args } = found;
    let order = match order_by {
        "duration desc" => format!("duration DESC,{START} DESC"),
        "duration asc" => format!("duration,{START} DESC"),
        "start_time asc" => format!("{START},span_id"),
        _ => format!("{START} DESC,span_id DESC"),
    };
    db.prepare_cached(&format!(
        "SELECT * FROM {sql} ORDER BY {order},trace_id,span_id LIMIT {} OFFSET {}{SETTINGS}",
        page.size(),
        page.offset()
    ))?
    .query_map(params_from_iter(args), spans::read)?
    .collect()
}

/// The services with the most spans, whatever the spans are filtered by.
pub fn services(db: &telemetry::Connection, found: &Found) -> telemetry::Result<Vec<String>> {
    db.prepare_cached(&format!(
        "SELECT service_name FROM spans_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ?
        AND service_name<>'' GROUP BY service_name ORDER BY count(*) DESC LIMIT {MAX_SERVICES}"
    ))?
    .query_map(params_from_iter(&found.args[..3]), |row| row.get(0))?
    .collect()
}
