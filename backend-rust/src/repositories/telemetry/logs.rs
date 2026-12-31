//! Log records: storing them, a page of them, and how many there are.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde_json::json;
use uuid::Uuid;

use super::{
    charts::{Chart, Measure},
    fields,
    log_level::LEVEL_SQL,
    store::logs::{contains, ordered},
    suggestions::Source,
};
use crate::{
    db::telemetry::{self, Common, Field, Map, Shared, params_from_iter},
    error::{Error, Result},
    models::{
        log::{AttributeFilter, Bucket, Condition, Histogram, Record, Selection},
        page::Page,
    },
    time::{display_date, stamp},
};

/// The column with the attributes of `scope`, unless there is no such scope.
pub fn attributes(scope: &str) -> Option<&'static str> {
    match scope {
        "resource" => Some("resource_attributes"),
        "scope" => Some("scope_attributes"),
        "log" => Some("log_attributes"),
        _ => None,
    }
}

/// The records a request selects: the test of `log_records` and what it binds.
pub struct Records {
    sql: String,
    args: Vec<String>,
}

impl Records {
    /// Those of `projects` that `selection` is about, whose built-in fields pass `conditions`.
    pub fn new(selection: &Selection, conditions: Vec<Condition>, projects: Vec<String>) -> Self {
        let marks = vec!["?"; projects.len()].join(",");
        let mut args = projects;
        let mut sql = format!("project_id IN ({marks}) AND timestamp>=? AND timestamp<=?");
        args.extend([stamp(selection.from_date), stamp(selection.to_date)]);
        if selection.min_severity > 0 {
            sql += " AND severity_number>=?";
            args.push(selection.min_severity.to_string());
        }
        for condition in conditions {
            sql += &format!(
                " AND {}",
                fields::test(condition.column, condition.operator)
            );
            args.push(condition.value);
        }
        for filter in &selection.attribute_filters {
            add(filter, &mut sql, &mut args);
        }
        let one_trace = selection.has_trace() && selection.trace_id_op.is_exact();
        if !selection.search.is_empty() && !(selection.search_type == "trace" && one_trace) {
            let (test, search) = search(selection);
            sql += &test;
            args.push(search);
        }
        Self { sql, args }
    }
}

fn add(filter: &AttributeFilter, sql: &mut String, args: &mut Vec<String>) {
    let Some(column) = attributes(&filter.scope).filter(|_| !filter.key.is_empty()) else {
        return;
    };
    args.push(format!("$.{}", json!(filter.key)));
    if filter.exists {
        let not = if filter.exclude { "NOT " } else { "" };
        *sql += &format!(" AND {not}{}", telemetry::json_has(column));
        return;
    }
    args.push(filter.value.clone());
    let value = telemetry::json_value(column);
    let position = format!("instr(lower(coalesce({value},'')),lower(?))");
    *sql += &match (filter.contains, filter.exclude) {
        (true, false) => format!(" AND {position}>0"),
        (true, true) => format!(" AND {position}=0"),
        (false, false) => format!(" AND {value}=?"),
        (false, true) => format!(" AND coalesce({value},'')<>?"),
    };
}

fn search(selection: &Selection) -> (String, String) {
    let search = selection.search.clone();
    let column = match selection.search_type.as_str() {
        "trace" => return (" AND trace_id=?".into(), search),
        "service" => "service_name",
        _ => "body",
    };
    contains(column, search)
}

fn read<'a>(row: &'a telemetry::Row) -> telemetry::Result<Record<'a>> {
    let text = |column| telemetry::text(row, column);
    let json = |column| telemetry::json(row, column);
    Ok(Record {
        id: text("id")?,
        project_id: text("project_id")?,
        timestamp: display_date(row.get("timestamp")?),
        trace_id: text("trace_id")?,
        span_id: text("span_id")?,
        trace_flags: row.get("trace_flags")?,
        severity_text: text("severity_text")?,
        severity_number: row.get("severity_number")?,
        service_name: text("service_name")?,
        body: text("body")?,
        resource_schema_url: text("resource_schema_url")?,
        resource_attributes: json("resource_attributes")?,
        scope_schema_url: text("scope_schema_url")?,
        scope_name: text("scope_name")?,
        scope_version: text("scope_version")?,
        scope_attributes: json("scope_attributes")?,
        log_attributes: json("log_attributes")?,
    })
}

pub fn count(db: &telemetry::Connection, records: &Records) -> Result<usize> {
    let Records { sql, args } = records;
    let count = db.query_row(
        &format!("SELECT count(*) FROM log_records WHERE {sql}"),
        params_from_iter(args),
        |row| row.get(0),
    )?;
    Ok(count)
}

/// Shows a page of the records to `see` in the order a request names, by time unless it does.
pub fn list(
    db: &telemetry::Connection,
    records: Records,
    order_by: &str,
    direction: &str,
    page: Page,
    mut see: impl FnMut(Record) -> Result<()>,
) -> Result<()> {
    let Records { sql, args } = records;
    let order = match order_by {
        "severity_number" => "severity_number",
        "service_name" => "service_name",
        _ => "timestamp",
    };
    let direction = if direction.eq_ignore_ascii_case("asc") {
        "ASC"
    } else {
        "DESC"
    };
    let (sql, args) = ordered(&sql, args, &format!("{order} {direction},id"), page);
    let mut statement = db.prepare_cached(&sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    while let Some(row) = rows.next()? {
        see(read(row)?)?;
    }
    Ok(())
}

/// What the records have to filter by.
pub fn source(records: Records) -> Source<'static> {
    let Records { sql, args } = records;
    Source {
        from: format!("FROM log_records WHERE {sql}"),
        args,
        fields: &[
            ("serviceName", "service_name"),
            ("scopeName", "scope_name"),
            ("traceId", "trace_id"),
            ("spanId", "span_id"),
        ],
        attributes: &[
            ("log_attributes", "log."),
            ("resource_attributes", "resource."),
            ("scope_attributes", "scope."),
        ],
    }
}

/// Counts the records by level in intervals of `step` seconds.
pub fn histogram(
    db: &telemetry::Connection,
    records: &Records,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    step: i64,
) -> Result<Histogram> {
    let Records { sql, args } = records;
    let first = from.timestamp().div_euclid(step);
    let last = to.timestamp().div_euclid(step);
    let mut buckets: Vec<_> = (first..=last)
        .map(|slot| Bucket {
            start: DateTime::from_timestamp(slot * step, 0),
            ..Bucket::default()
        })
        .collect();
    let slot = telemetry::bucket_of("timestamp", step);
    let mut statement = db.prepare_cached(&format!(
        "SELECT {slot} AS slot,{LEVEL_SQL} AS level,count(*) FROM log_records WHERE {sql} GROUP BY slot,level"
    ))?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut total = 0;
    while let Some(row) = rows.next()? {
        let slot = row.get::<_, i64>(0)?.div_euclid(step) - first;
        let bucket = usize::try_from(slot)
            .ok()
            .and_then(|at| buckets.get_mut(at));
        if let Some(bucket) = bucket {
            let count = row.get(2)?;
            *bucket.level(row.get(1)?) = count;
            total += count;
        }
    }
    Ok(Histogram {
        interval_seconds: step,
        total,
        buckets,
    })
}

/// How many of the records each project has.
pub fn count_by_project(
    db: &telemetry::Connection,
    records: &Records,
) -> Result<BTreeMap<String, i64>> {
    let Records { sql, args } = records;
    let counts = db
        .prepare_cached(&format!(
            "SELECT project_id,count(*) FROM log_records WHERE {sql} GROUP BY project_id"
        ))?
        .query_map(params_from_iter(args), |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<telemetry::Result<_>>()?;
    Ok(counts)
}

/// A chart of a number the records carry. `failed` is what a failed read is to the client.
pub fn chart<'a>(
    db: &'a telemetry::Connection,
    records: Records,
    measure: Measure,
    failed: &'a dyn Fn(telemetry::Error) -> Error,
) -> Chart<'a> {
    let Records { sql, args } = records;
    Chart {
        db,
        source: format!("log_records WHERE {sql}"),
        args,
        time: "timestamp",
        measure,
        settings: "",
        failed,
    }
}

/// Where records come from: a program, and the library in it that logged them.
pub struct Logger<'a> {
    pub project: &'a str,
    pub service: &'a str,
    pub resource_schema_url: &'a str,
    pub resource: &'a Shared<'a>,
    pub scope_schema_url: &'a str,
    pub scope_name: &'a str,
    pub scope_version: &'a str,
    pub scope: &'a Shared<'a>,
}

impl<'a> From<Logger<'a>> for Common<'a> {
    fn from(logger: Logger<'a>) -> Self {
        Self::new(vec![
            Field::Text(logger.project),
            Field::Text(logger.service),
            Field::Text(logger.resource_schema_url),
            Field::Shared(logger.resource),
            Field::Text(logger.scope_schema_url),
            Field::Text(logger.scope_name),
            Field::Text(logger.scope_version),
            Field::Shared(logger.scope),
        ])
    }
}

/// A record to store.
pub struct NewRecord<'a> {
    pub id: Uuid,
    /// In nanoseconds since 1970.
    pub at: i64,
    pub trace: &'a [u8],
    pub span: &'a [u8],
    pub trace_flags: u8,
    pub severity_text: &'a str,
    pub severity: u8,
    pub body: &'a str,
    pub attributes: &'a Map<'a>,
}

/// Stores records.
pub struct Writer<'a>(telemetry::Inserter<'a>);

impl<'a> Writer<'a> {
    pub fn new(target: impl Into<telemetry::Target<'a>>) -> Self {
        let columns = "project_id,service_name,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,body,log_attributes";
        Self(telemetry::Inserter::new(target, "log_records", columns))
    }

    /// `logger` is made of a [`Logger`].
    pub fn add(&mut self, logger: &Common, record: NewRecord) -> telemetry::Result<()> {
        let own = [
            Field::Id(record.id),
            Field::Time(record.at),
            Field::Hex(record.trace),
            Field::Hex(record.span),
            Field::Integer(record.trace_flags.into()),
            Field::Text(record.severity_text),
            Field::Integer(record.severity.into()),
            Field::Text(record.body),
            Field::Map(record.attributes),
        ];
        self.0.add_among(logger, &own)
    }

    pub fn finish(self) -> telemetry::Result<()> {
        self.0.finish()
    }
}

/// Deletes the oldest records past the newest `rows`, and tells how many those were. Those of one
/// instant stay together.
pub fn cap(db: &telemetry::Connection, rows: i64) -> telemetry::Result<usize> {
    const SQL: &str = "DELETE FROM log_records WHERE timestamp <
        (SELECT timestamp FROM log_records ORDER BY timestamp DESC LIMIT 1 OFFSET ?)";
    db.execute(SQL, [rows - 1])
}
