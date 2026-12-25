//! Log records as LogQL reads them, line by line or counted.

use std::{collections::BTreeMap, ops::ControlFlow};

use chrono::DateTime;

use super::store::log_record_logql::{BYTES, PRECISION, attribute, bucket, level_text};
use crate::{
    db::telemetry::{self, Connection, params_from_iter},
    error::{Result, internal},
    models::logql::{
        Condition, Count, Field, Filter, Group, LEVELS, Order, Record, Scan, UNKNOWN_SERVICE,
    },
    repositories::telemetry::log_level::LEVEL_SQL,
    time::{date, display_date, stamp},
};

/// The most groups a count answers with.
pub const MAX_GROUPS: usize = 100_000;
/// The longest value of a group. A longer one could make the groups take too much memory.
const MAX_VALUE: usize = 256;

/// Hands the records to `each` one at a time, until it breaks off. `check_time` can end a read that
/// takes too long.
pub fn scan(
    db: &Connection,
    project: &str,
    scan: &Scan<'_>,
    check_time: impl Fn() -> Result<()>,
    mut each: impl FnMut(Record) -> Result<ControlFlow<()>>,
) -> Result<()> {
    let mut args = vec![];
    let sql = scan_sql(scan, project, &mut args);
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut read = 0usize;
    while let Some(row) = rows.next()? {
        read += 1;
        if read.is_multiple_of(1024) {
            check_time()?;
        }
        if each(record(row)?)?.is_break() {
            break;
        }
    }
    check_time()
}

/// The groups, or none when there are too many or their values have more than `max_bytes`.
pub fn count(
    db: &Connection,
    project: &str,
    count: &Count<'_>,
    max_bytes: usize,
) -> Result<Option<Vec<Group>>> {
    let mut args = vec![];
    let sql = count_sql(count, project, &mut args);
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut groups = vec![];
    let mut left = max_bytes;
    while let Some(row) = rows.next()? {
        let mut values = vec![];
        for (i, field) in count.by.iter().enumerate() {
            let value: String = row.get(1 + i)?;
            let rest = left.checked_sub(value.len() + 16);
            let (true, Some(rest)) = (value.len() <= MAX_VALUE, rest) else {
                return Ok(None);
            };
            left = rest;
            values.push(label(field, value));
        }
        if groups.len() == MAX_GROUPS {
            return Ok(None);
        }
        let bucket: i64 = row.get(0)?;
        let number = |column| row.get::<_, i64>(column).map(|n| n as usize);
        groups.push(Group {
            at: count.origin + bucket * count.width,
            lines: number(values.len() + 1)?,
            bytes: number(values.len() + 2)?,
            values,
        });
    }
    Ok(Some(groups))
}

fn record(row: &telemetry::Row) -> Result<Record> {
    let at = date(&display_date(row.get(0)?))?.timestamp_nanos_opt();
    Ok(Record {
        at: at.ok_or_else(|| internal("a log record is outside the nanosecond range"))?,
        service: row.get(1)?,
        body: row.get(2)?,
        trace_id: row.get(3)?,
        span_id: row.get(4)?,
        scope_name: row.get(5)?,
        severity_text: row.get(6)?,
        severity_number: row.get(7)?,
        resource: attributes(&row.get::<_, String>(8)?)?,
        log: attributes(&row.get::<_, String>(9)?)?,
        scope: attributes(&row.get::<_, String>(10)?)?,
    })
}

fn attributes(json: &str) -> Result<BTreeMap<String, String>> {
    if json.is_empty() {
        return Ok(BTreeMap::new());
    }
    serde_json::from_str(json).map_err(internal)
}

/// The value of a label from what SQL stores for it.
fn label(field: &Field, stored: String) -> String {
    match field {
        Field::Service if stored.is_empty() => UNKNOWN_SERVICE.to_owned(),
        Field::Level => {
            let level = stored.parse().ok().and_then(|code: usize| LEVELS.get(code));
            (*level.unwrap_or(&LEVELS[0])).to_owned()
        }
        _ => stored,
    }
}

fn scan_sql(scan: &Scan<'_>, project: &str, args: &mut Vec<String>) -> String {
    let condition = condition(scan.filter, project, scan.after, scan.until, args);
    let order = match scan.order {
        Order::Any => "",
        Order::OldestFirst => " ORDER BY timestamp,id",
        Order::NewestFirst => " ORDER BY timestamp DESC,id DESC",
    };
    let limit = scan.limit.map(|limit| format!(" LIMIT {limit}"));
    format!(
        "SELECT timestamp,service_name,body,trace_id,span_id,scope_name,severity_text,severity_number,resource_attributes,log_attributes,scope_attributes FROM log_records WHERE {condition}{order}{}",
        limit.unwrap_or_default()
    )
}

fn count_sql(count: &Count<'_>, project: &str, args: &mut Vec<String>) -> String {
    let (origin, width) = (count.origin, count.width);
    let bucket = bucket(origin, width);
    let mut keys = vec!["bucket".to_owned()];
    let mut columns = vec![
        format!("{bucket} AS bucket"),
        format!("{BYTES} AS line_bytes"),
    ];
    for (i, field) in count.by.iter().enumerate() {
        let read = expression(field);
        let value = match field {
            Field::Level => level_text(&read),
            // One character more than allowed shows that a value is too long.
            _ => format!("coalesce(substr({read},1,{}),'')", MAX_VALUE + 1),
        };
        columns.push(format!("{value} AS g{i}"));
        keys.push(format!("g{i}"));
    }
    let condition = condition(count.filter, project, origin, count.until, args);
    let keys = keys.join(",");
    format!(
        "SELECT {keys},CAST(count(*) AS BIGINT),CAST(sum(line_bytes) AS BIGINT) FROM (SELECT {} FROM log_records WHERE {condition} LIMIT {}) AS matched GROUP BY {keys} LIMIT {}",
        columns.join(","),
        count.limit,
        MAX_GROUPS + 1
    )
}

fn condition(
    filter: &Filter,
    project: &str,
    after: i64,
    until: i64,
    args: &mut Vec<String>,
) -> String {
    args.extend([project.to_owned(), bound(after), bound(until)]);
    let mut clauses = vec!["project_id=? AND timestamp>? AND timestamp<=?".to_owned()];
    if !filter.conditions.is_empty() {
        clauses.push(every(&filter.conditions, args));
    }
    if !filter.any.is_empty() {
        let any = filter.any.iter().map(|conditions| every(conditions, args));
        clauses.push(format!("({})", any.collect::<Vec<_>>().join(" OR ")));
    }
    for (texts, test) in [(&filter.contains, ">0"), (&filter.excludes, "=0")] {
        clauses.extend(texts.iter().map(|_| format!("instr(body,?){test}")));
        args.extend(texts.iter().cloned());
    }
    clauses.join(" AND ")
}

/// A time as the store compares it.
fn bound(nanoseconds: i64) -> String {
    let kept = nanoseconds.div_euclid(PRECISION) * PRECISION;
    stamp(DateTime::from_timestamp_nanos(kept))
}

fn every(conditions: &[Condition], args: &mut Vec<String>) -> String {
    let clauses: Vec<String> = conditions.iter().map(|c| clause(c, args)).collect();
    if clauses.is_empty() {
        "1=1".into()
    } else {
        clauses.join(" AND ")
    }
}

fn clause(condition: &Condition, args: &mut Vec<String>) -> String {
    let values = condition.values.iter();
    let list: Vec<String> = match condition.field {
        Field::Level => {
            let code = |value| LEVELS.iter().position(|level| level == value);
            values.filter_map(code).map(|c| c.to_string()).collect()
        }
        _ => {
            let before = args.len();
            for value in values {
                match (&condition.field, value.as_str()) {
                    // Every line has a service: the one of a record without any is unknown.
                    (Field::Service, "") => {}
                    (Field::Service, UNKNOWN_SERVICE) => {
                        args.extend([String::new(), value.clone()]);
                    }
                    _ => args.push(value.clone()),
                }
            }
            vec!["?".to_owned(); args.len() - before]
        }
    };
    match (list.is_empty(), condition.negate) {
        (true, true) => "1=1".into(),
        (true, false) => "1=0".into(),
        (false, negate) => format!(
            "{} {} ({})",
            expression(&condition.field),
            if negate { "NOT IN" } else { "IN" },
            list.join(",")
        ),
    }
}

fn expression(field: &Field) -> String {
    match field {
        Field::Service => "service_name".into(),
        Field::Level => format!("({LEVEL_SQL})"),
        Field::Attribute(key) => attribute(key),
    }
}
