//! The old trace tables, and how their rows are read.

use std::collections::BTreeMap;

use anyhow::Context;
use chrono::{DateTime, NaiveDateTime, Utc};
use serde_json::json;
use uuid::Uuid;

use super::store::legacy_traces::{AI_TRACES_PRECISION, PRECISION, comparable};
use crate::{
    db::telemetry::{
        self, Connection, Inserts, Row, ToSql, as_text, params_from_iter,
        value::{Sql, integer, real, text},
    },
    time::stamp,
};

pub type Attributes = BTreeMap<String, String>;

/// A table of the old layout.
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub enum Table {
    Endpoints,
    Tasks,
    AiTraces,
    Exceptions,
    Spans,
}

/// How a column is read whose values are taken over as they are.
#[derive(Clone, Copy)]
enum Kind {
    Text,
    Nullable,
    Integer,
    Real,
}
use Kind::{Integer, Nullable, Real, Text};

impl Table {
    /// Runs come before the exceptions and spans that belong to them.
    pub const ALL: [Self; 5] = [
        Self::Endpoints,
        Self::Tasks,
        Self::AiTraces,
        Self::Exceptions,
        Self::Spans,
    ];
    /// The tables whose rows own exceptions and spans.
    pub const RUNS: [Self; 3] = [Self::Endpoints, Self::Tasks, Self::AiTraces];

    pub fn name(self) -> &'static str {
        match self {
            Self::Endpoints => "endpoints",
            Self::Tasks => "tasks",
            Self::AiTraces => "ai_traces",
            Self::Exceptions => "exception_stack_traces",
            Self::Spans => "spans",
        }
    }

    /// The table that replaced it.
    fn successor(self) -> &'static str {
        match self {
            Self::Endpoints => "endpoints_v2",
            Self::Tasks => "tasks_v2",
            Self::AiTraces => "ai_traces_v2",
            Self::Exceptions => "exceptions_v2",
            Self::Spans => "spans_v2",
        }
    }

    /// The column with the name of a run.
    pub fn name_column(self) -> &'static str {
        match self {
            Self::Endpoints => "endpoint",
            Self::Tasks => "task_name",
            Self::AiTraces => "trace_name",
            Self::Exceptions | Self::Spans => "name",
        }
    }

    /// The columns whose values are taken over as they are.
    fn carried(self) -> &'static [(&'static str, Kind)] {
        match self {
            Self::Endpoints => &[
                ("status_code", Integer),
                ("body_size", Integer),
                ("client_ip", Text),
                ("app_version", Text),
                ("server_name", Text),
                ("is_stream", Integer),
                ("is_root", Integer),
            ],
            Self::Tasks => &[
                ("client_ip", Text),
                ("app_version", Text),
                ("server_name", Text),
                ("is_root", Integer),
            ],
            Self::AiTraces => &[
                ("status_code", Integer),
                ("model", Text),
                ("response_model", Text),
                ("provider", Text),
                ("operation", Text),
                ("input_tokens", Integer),
                ("output_tokens", Integer),
                ("total_tokens", Integer),
                ("cached_tokens", Integer),
                ("reasoning_tokens", Integer),
                ("input_cost", Real),
                ("output_cost", Real),
                ("total_cost", Real),
                ("user_id", Text),
                ("finish_reason", Text),
                ("server_name", Text),
                ("app_version", Text),
                ("storage_key", Text),
                ("is_root", Integer),
                ("conversation_id", Text),
                ("tool_call_count", Integer),
                ("tool_names", Text),
                ("flagged", Integer),
                ("flagged_terms", Text),
            ],
            Self::Exceptions => &[
                ("exception_hash", Text),
                ("stack_trace", Text),
                ("app_version", Text),
                ("server_name", Text),
                ("is_message", Integer),
                ("session_id", Nullable),
            ],
            Self::Spans => &[],
        }
    }

    /// The columns that are read for more than their value, next to those every table has.
    fn own(self) -> Vec<String> {
        match self {
            Self::Spans => vec![
                "duration".into(),
                self.name_column().into(),
                selected("trace_id", as_text),
                selected("parent_span_id", or_empty),
                selected("start_time", as_text),
            ],
            Self::Exceptions => vec![
                "trace_type".into(),
                selected("trace_id", or_empty),
                selected("distributed_trace_id", or_empty),
            ],
            Self::Endpoints | Self::Tasks => vec![
                "duration".into(),
                self.name_column().into(),
                selected("distributed_trace_id", or_empty),
                selected("span_id", or_empty),
            ],
            Self::AiTraces => vec![
                "duration".into(),
                self.name_column().into(),
                selected("distributed_trace_id", or_empty),
            ],
        }
    }

    /// What `Legacy::read` needs of a row.
    fn selection(self) -> String {
        let mut columns = vec![
            selected("id", as_text),
            selected("project_id", as_text),
            selected("recorded_at", as_text),
            "attributes".into(),
        ];
        columns.extend(self.own());
        columns.extend(self.carried().iter().map(|(column, kind)| match kind {
            Nullable => selected(column, as_text),
            Text | Integer | Real => (*column).into(),
        }));
        columns.join(",")
    }

    /// An order in which no two rows tie unless they are the same: the history does not change, so
    /// pages of it are repeatable.
    fn total_order(self) -> String {
        let columns = match self {
            Self::Endpoints => {
                "id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, distributed_trace_id, span_id, is_stream, is_root"
            }
            Self::Tasks => {
                "id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, distributed_trace_id, span_id, is_root"
            }
            Self::AiTraces => {
                "id, project_id, recorded_at, duration, status_code, model, response_model, provider, operation, input_tokens, output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost, total_cost, trace_name, user_id, finish_reason, server_name, app_version, storage_key, attributes, distributed_trace_id, is_root, conversation_id, tool_call_count, tool_names, flagged, flagged_terms"
            }
            Self::Exceptions => {
                "id, project_id, trace_id, trace_type, exception_hash, stack_trace, recorded_at, attributes, app_version, server_name, is_message, distributed_trace_id, session_id"
            }
            Self::Spans => {
                "project_id, id, trace_id, parent_span_id, name, start_time, duration, recorded_at, attributes"
            }
        };
        comparable(columns)
    }

    /// How exact its successor keeps a time, in nanoseconds.
    pub fn precision(self) -> i64 {
        match self {
            Self::AiTraces => AI_TRACES_PRECISION,
            _ => PRECISION,
        }
    }
}

fn or_empty(column: &str) -> String {
    format!("COALESCE({},'')", as_text(column))
}

/// An expression over a column, under a name of its own: ClickHouse would take the name of the column
/// for the expression in the rest of the statement.
fn selected(column: &str, expression: impl Fn(&str) -> String) -> String {
    format!("{} AS {}", expression(column), alias(column))
}

fn alias(column: &str) -> String {
    format!("{column}_t")
}

/// A row of an old table.
pub struct Legacy {
    pub id: Uuid,
    pub project: Uuid,
    pub at: DateTime<Utc>,
    pub attributes: Attributes,
    pub carried: Vec<(&'static str, Sql)>,
    pub kind: LegacyKind,
}

pub enum LegacyKind {
    Run {
        name: String,
        duration: i64,
        /// Empty for one that did not come from OpenTelemetry.
        span: String,
        distributed: String,
    },
    Exception {
        /// The run it belongs to, if any.
        owner: String,
        trace_type: String,
        distributed: String,
    },
    Span {
        name: String,
        duration: i64,
        owner: Uuid,
        parent: String,
        start: DateTime<Utc>,
    },
}

impl Legacy {
    fn read(table: Table, row: &Row) -> telemetry::Result<Self> {
        let string = |column: &str| -> telemetry::Result<String> {
            Ok(row.get::<_, Option<String>>(column)?.unwrap_or_default())
        };
        let aliased = |column: &str| string(&alias(column));
        let id = |column: &str| aliased(column).map(|id| uuid(&id));
        let time = |column: &str| aliased(column).map(|time| parse_time(&time).unwrap_or_default());
        let duration = || row.get("duration").map(Option::<i64>::unwrap_or_default);
        let name = || string(table.name_column());
        let kind = match table {
            Table::Endpoints | Table::Tasks | Table::AiTraces => LegacyKind::Run {
                name: name()?,
                duration: duration()?,
                span: if table == Table::AiTraces {
                    String::new()
                } else {
                    aliased("span_id")?
                },
                distributed: aliased("distributed_trace_id")?,
            },
            Table::Exceptions => LegacyKind::Exception {
                owner: aliased("trace_id")?,
                trace_type: string("trace_type")?,
                distributed: aliased("distributed_trace_id")?,
            },
            Table::Spans => LegacyKind::Span {
                name: name()?,
                duration: duration()?,
                owner: id("trace_id")?,
                parent: aliased("parent_span_id")?,
                start: time("start_time")?,
            },
        };
        let carried = table.carried().iter().map(|(column, kind)| {
            let value = match kind {
                Text => text(string(column)?),
                Nullable => row
                    .get::<_, Option<String>>(alias(column).as_str())?
                    .map_or(Sql::Null, Sql::Text),
                Integer => integer(row.get::<_, Option<i64>>(*column)?.unwrap_or_default()),
                Real => real(row.get::<_, Option<f64>>(*column)?.unwrap_or_default()),
            };
            Ok((*column, value))
        });
        Ok(Self {
            id: id("id")?,
            project: id("project_id")?,
            at: time("recorded_at")?,
            attributes: serde_json::from_str(&string("attributes")?).unwrap_or_default(),
            carried: carried.collect::<telemetry::Result<_>>()?,
            kind,
        })
    }

    pub fn carried(&self, column: &str) -> Option<&Sql> {
        let (_, value) = self.carried.iter().find(|(name, _)| *name == column)?;
        Some(value)
    }
}

/// A stretch of time, without its end.
pub type Between = [DateTime<Utc>; 2];

fn args(between: Between) -> [Sql; 2] {
    between.map(|time| text(stamp(time)))
}

/// Which rows of a stretch of time are read.
pub enum Page {
    /// Any, but not more than this.
    First(usize),
    /// Those of a page, in an order that is the same every time.
    Ordered { size: usize, offset: usize },
}

/// The rows of an old table.
pub fn list(
    db: &Connection,
    table: Table,
    between: Between,
    page: &Page,
) -> anyhow::Result<Vec<Legacy>> {
    let page = match page {
        Page::First(size) => format!("LIMIT {size}"),
        Page::Ordered { size, offset } => {
            let order = table.total_order();
            format!("ORDER BY {order} LIMIT {size} OFFSET {offset}")
        }
    };
    let sql = format!(
        "SELECT {} FROM {} WHERE recorded_at>=? AND recorded_at<? {page}",
        table.selection(),
        table.name()
    );
    read(db, &sql, args(between).into(), |row| {
        Legacy::read(table, row)
    })
}

/// The rows of an old table with one of these ids.
pub fn find(
    db: &Connection,
    table: Table,
    ids: &[String],
    between: Between,
) -> anyhow::Result<Vec<Legacy>> {
    let sql = format!(
        "SELECT {} FROM {} WHERE {} IN ({}) AND recorded_at>=? AND recorded_at<?",
        table.selection(),
        table.name(),
        as_text("id"),
        placeholders(ids)
    );
    look_up(db, &sql, ids, between, |row| Legacy::read(table, row))
}

/// The first and the last time in an old table, if it has rows.
pub fn bounds(
    db: &Connection,
    table: Table,
) -> telemetry::Result<Option<(DateTime<Utc>, DateTime<Utc>)>> {
    let sql = format!(
        "SELECT count(*), {}, {} FROM {}",
        as_text("min(recorded_at)"),
        as_text("max(recorded_at)"),
        table.name()
    );
    let (count, first, last): (i64, Option<String>, Option<String>) =
        db.query_row(&sql, [], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?;
    let time = |time: Option<String>| time.as_deref().and_then(parse_time);
    Ok(time(first).zip(time(last)).filter(|_| count > 0))
}

/// A row of any V2 table but the one for spans.
pub struct Entity {
    pub table: Table,
    pub id: Uuid,
    pub project: Uuid,
    pub trace: String,
    pub span: String,
    pub at: DateTime<Utc>,
    pub attributes: Attributes,
    /// The columns that only its table has.
    pub own: Vec<(&'static str, Sql)>,
}

impl Entity {
    pub fn insert(&self, rows: &Inserts) -> telemetry::Result<()> {
        let mut columns = vec![
            "id",
            "project_id",
            "trace_id",
            "span_id",
            "recorded_at",
            "attributes",
        ];
        let common = [
            text(self.id.to_string()),
            text(self.project.to_string()),
            text(self.trace.clone()),
            text(self.span.clone()),
            text(stamp(self.at)),
            text(json!(self.attributes).to_string()),
        ];
        columns.extend(self.own.iter().map(|(column, _)| *column));
        let own = self.own.iter().map(|(_, value)| value);
        let row: Vec<_> = common
            .iter()
            .chain(own)
            .map(|value| value as &dyn ToSql)
            .collect();
        rows.add(self.table.successor(), &columns.join(","), &row)
    }
}

/// What tells a row that was moved apart.
pub struct Moved {
    pub project: Uuid,
    pub id: Uuid,
    pub trace: String,
    pub span: String,
    pub at: DateTime<Utc>,
}

/// The rows with one of these ids in the table that replaced an old one.
pub fn moved(
    db: &Connection,
    table: Table,
    ids: &[String],
    between: Between,
) -> anyhow::Result<Vec<Moved>> {
    let sql = format!(
        "SELECT {},{},trace_id,span_id,{} FROM {} WHERE {} IN ({}) AND recorded_at>=? AND recorded_at<?",
        selected("project_id", as_text),
        selected("id", as_text),
        selected("recorded_at", as_text),
        table.successor(),
        as_text("id"),
        placeholders(ids)
    );
    look_up(db, &sql, ids, between, |row| {
        Ok(Moved {
            at: parse_time(&aliased(row, "recorded_at")?).unwrap_or_default(),
            project: uuid(&aliased(row, "project_id")?),
            id: uuid(&aliased(row, "id")?),
            trace: row.get("trace_id")?,
            span: row.get("span_id")?,
        })
    })
}

/// The project, the trace and the id of every V2 span in one of these traces.
pub fn moved_spans(
    db: &Connection,
    traces: &[String],
    between: Between,
) -> anyhow::Result<Vec<(Uuid, String, String)>> {
    let sql = format!(
        "SELECT {},trace_id,span_id FROM spans_v2 WHERE trace_id IN ({}) AND recorded_at>=? AND recorded_at<?",
        selected("project_id", as_text),
        placeholders(traces)
    );
    look_up(db, &sql, traces, between, |row| {
        Ok((
            uuid(&aliased(row, "project_id")?),
            row.get("trace_id")?,
            row.get("span_id")?,
        ))
    })
}

fn placeholders(ids: &[String]) -> String {
    vec!["?"; ids.len()].join(",")
}

/// `read`, for a statement that takes the ids before the time.
fn look_up<T>(
    db: &Connection,
    sql: &str,
    ids: &[String],
    between: Between,
    read_row: impl Fn(&Row) -> telemetry::Result<T>,
) -> anyhow::Result<Vec<T>> {
    let ids = ids.iter().map(|id| text(id.as_str()));
    read(db, sql, ids.chain(args(between)).collect(), read_row)
}

fn read<T>(
    db: &Connection,
    sql: &str,
    args: Vec<Sql>,
    read: impl Fn(&Row) -> telemetry::Result<T>,
) -> anyhow::Result<Vec<T>> {
    let rows = || -> telemetry::Result<Vec<T>> {
        let mut statement = db.prepare(sql)?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut found = vec![];
        while let Some(row) = rows.next()? {
            found.push(read(row)?);
        }
        Ok(found)
    };
    rows().with_context(|| format!("reading {sql}"))
}

fn aliased(row: &Row, column: &str) -> telemetry::Result<String> {
    row.get(alias(column).as_str())
}

/// The nil one for anything that is no UUID.
fn uuid(id: &str) -> Uuid {
    Uuid::parse_str(id).unwrap_or_default()
}

/// A time as any of the stores writes it.
fn parse_time(time: &str) -> Option<DateTime<Utc>> {
    let time = time.trim().trim_end_matches(" +0000 UTC");
    if let Ok(time) = DateTime::parse_from_rfc3339(time) {
        return Some(time.with_timezone(&Utc));
    }
    ["%Y-%m-%d %H:%M:%S%.f", "%Y-%m-%dT%H:%M:%S%.f"]
        .iter()
        .find_map(|format| NaiveDateTime::parse_from_str(time, format).ok())
        .map(|time| time.and_utc())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn times_of_every_store_are_read() {
        let expected = parse_time("2024-05-01T10:00:00.500Z");
        assert!(expected.is_some());
        for time in [
            "2024-05-01T10:00:00.5Z",
            "2024-05-01 10:00:00.5",
            "2024-05-01 10:00:00.500000000 +0000 UTC",
        ] {
            assert_eq!(parse_time(time), expected, "{time}");
        }
        assert_eq!(parse_time("yesterday"), None);
    }
}
