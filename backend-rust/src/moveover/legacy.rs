//! The old trace tables, and how their rows are read.

use std::collections::BTreeMap;

use chrono::{DateTime, NaiveDateTime, Utc};
#[cfg(feature = "duckdb")]
use duckdb::types::Value;
#[cfg(not(feature = "duckdb"))]
use rusqlite::types::Value;
use uuid::Uuid;

use crate::db::telemetry::{self, Row};

pub type Attributes = BTreeMap<String, String>;
pub type Sql = Value;

pub fn text(text: impl Into<String>) -> Sql {
    Sql::Text(text.into())
}

pub fn integer(number: i64) -> Sql {
    #[cfg(feature = "duckdb")]
    return Sql::BigInt(number);
    #[cfg(not(feature = "duckdb"))]
    Sql::Integer(number)
}

pub fn as_integer(value: &Sql) -> Option<i64> {
    match value {
        #[cfg(feature = "duckdb")]
        Sql::BigInt(number) => Some(*number),
        #[cfg(not(feature = "duckdb"))]
        Sql::Integer(number) => Some(*number),
        _ => None,
    }
}

fn real(number: f64) -> Sql {
    #[cfg(feature = "duckdb")]
    return Sql::Double(number);
    #[cfg(not(feature = "duckdb"))]
    Sql::Real(number)
}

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
    pub fn successor(self) -> &'static str {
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
    pub fn selection(self) -> String {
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
    pub fn total_order(self) -> String {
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
        if cfg!(feature = "pgch") {
            // It cannot compare maps.
            format!("toJSONString(tuple({columns}))")
        } else {
            columns.into()
        }
    }
}

/// A UUID or a time as the text every store writes for it.
pub fn as_text(expression: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("toString({expression})")
    } else if cfg!(feature = "duckdb") {
        format!("CAST({expression} AS VARCHAR)")
    } else {
        expression.into()
    }
}

fn or_empty(column: &str) -> String {
    format!("COALESCE({},'')", as_text(column))
}

/// An expression over a column, under a name of its own: ClickHouse would take the name of the column
/// for the expression in the rest of the statement.
pub fn selected(column: &str, expression: impl Fn(&str) -> String) -> String {
    format!("{} AS {}", expression(column), alias(column))
}

pub fn alias(column: &str) -> String {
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
    pub fn read(table: Table, row: &Row) -> telemetry::Result<Self> {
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

/// The nil one for anything that is no UUID.
pub fn uuid(id: &str) -> Uuid {
    Uuid::parse_str(id).unwrap_or_default()
}

/// A time as any of the stores writes it.
pub fn parse_time(time: &str) -> Option<DateTime<Utc>> {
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
