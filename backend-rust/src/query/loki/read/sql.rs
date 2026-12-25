//! The SQL of the reads, in the dialect of the telemetry store.

use chrono::DateTime;

use super::{Count, MAX_VALUE, Order, Scan};
use crate::{
    query::loki::{
        limits::MAX_GROUPS,
        line::{LEVELS, UNKNOWN_SERVICE},
        plan::{Condition, Field, Filter},
    },
    repositories::telemetry::log_level::LEVEL_SQL,
    time::stamp,
};

const CLICKHOUSE: bool = cfg!(feature = "pgch");
const DUCKDB: bool = cfg!(feature = "duckdb");

pub fn scan(scan: &Scan<'_>, project: &str, args: &mut Vec<String>) -> String {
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

pub fn count(count: &Count<'_>, project: &str, args: &mut Vec<String>) -> String {
    let (origin, width) = (count.origin, count.width);
    let bucket = if CLICKHOUSE {
        format!("intDiv(toUnixTimestamp64Nano(timestamp)-({origin})+{width}-1,{width})")
    } else if DUCKDB {
        format!("CAST((epoch_ns(timestamp)-({origin})+{width}-1)//{width} AS BIGINT)")
    } else {
        format!(
            "((CAST(strftime('%s',substr(timestamp,1,19)) AS INTEGER)*1000000000+CAST(substr(timestamp,21,9) AS INTEGER))-({origin})+{width}-1)/{width}"
        )
    };
    let bytes = if CLICKHOUSE {
        "length(body)"
    } else if DUCKDB {
        "strlen(body)"
    } else {
        "length(CAST(body AS BLOB))"
    };
    let mut keys = vec!["bucket".to_owned()];
    let mut columns = vec![
        format!("{bucket} AS bucket"),
        format!("{bytes} AS line_bytes"),
    ];
    for (i, field) in count.by.iter().enumerate() {
        let read = expression(field);
        let value = match field {
            Field::Level if CLICKHOUSE => format!("toString({read})"),
            Field::Level => format!("CAST({read} AS VARCHAR)"),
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

/// A time as the store compares it. DuckDB keeps microseconds.
fn bound(nanoseconds: i64) -> String {
    let precision = if DUCKDB { 1000 } else { 1 };
    let kept = nanoseconds.div_euclid(precision) * precision;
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
        Field::Attribute(key) if CLICKHOUSE => format!(
            "multiIf(resource_attributes['{key}']!='',resource_attributes['{key}'],log_attributes['{key}']!='',log_attributes['{key}'],scope_attributes['{key}'])"
        ),
        Field::Attribute(key) => {
            let function = if DUCKDB {
                "json_extract_string"
            } else {
                "json_extract"
            };
            let read = |column| format!("NULLIF({function}({column}_attributes,'$.\"{key}\"'),'')");
            format!(
                "COALESCE({},{},{},'')",
                read("resource"),
                read("log"),
                read("scope")
            )
        }
    }
}
