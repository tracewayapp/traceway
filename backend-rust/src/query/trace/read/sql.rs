//! The statement that reads the spans of a query.

use chrono::{DateTime, SubsecRound, TimeDelta, Utc};
use uuid::Uuid;

use crate::{
    db::telemetry::ToSql,
    query::trace::{
        MARGIN, nanoseconds,
        predicate::{Operand, Predicate},
    },
    time::stamp,
};

/// What differs between the stores.
pub struct Dialect {
    /// The stored text of the span attribute whose key is the one argument, or `''` or `NULL`.
    attribute: &'static str,
    /// Whether that text is an array, which is stored as JSON.
    is_array: &'static str,
    start: &'static str,
    columns: &'static str,
    /// `columns` as the outer statement reads them.
    output: &'static str,
    version: &'static str,
    settings: &'static str,
}

#[cfg(any(test, not(any(feature = "duckdb", feature = "pgch"))))]
const SQLITE: Dialect = Dialect {
    attribute: r#"json_extract(span_attributes, '$."' || ? || '"')"#,
    is_array: r#"substr(json_extract(span_attributes, '$."' || ? || '"'), 1, 1) = '['"#,
    start: "CAST(start_time_unix_nano AS INTEGER)",
    columns: "trace_id, span_id, parent_span_id, duration, otlp",
    output: "trace_id, span_id, parent_span_id, duration, otlp",
    version: "otlp",
    settings: "",
};

#[cfg(any(test, feature = "duckdb"))]
const DUCKDB: Dialect = Dialect {
    attribute: r#"json_extract_string(span_attributes, '$."' || ? || '"')"#,
    is_array: r#"starts_with(json_extract_string(span_attributes, '$."' || ? || '"'), '[')"#,
    start: "start_time_unix_nano",
    columns: "trace_id, span_id, parent_span_id, duration, otlp",
    output: "trace_id, span_id, parent_span_id, duration, otlp",
    version: "otlp",
    settings: "",
};

/// A large sort spills to disk, since memory is limited.
#[cfg(any(test, feature = "pgch"))]
const CLICKHOUSE: Dialect = Dialect {
    attribute: "span_attributes[?]",
    is_array: "startsWith(span_attributes[?], '[')",
    start: "start_time_unix_nano",
    columns: "trace_id, span_id, parent_span_id, duration, span_version, resource_pb, scope_pb, span_pb",
    output: "trace_id, span_id, parent_span_id, duration, base64Encode(span_version), base64Encode(resource_pb), base64Encode(scope_pb), base64Encode(span_pb)",
    version: "span_version",
    settings: " SETTINGS max_execution_time=30, timeout_overflow_mode='throw', max_memory_usage=2147483648, max_bytes_before_external_sort=536870912, optimize_read_in_order=1",
};

#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub const DIALECT: &Dialect = &SQLITE;
#[cfg(feature = "duckdb")]
pub const DIALECT: &Dialect = &DUCKDB;
#[cfg(feature = "pgch")]
pub const DIALECT: &Dialect = &CLICKHOUSE;

/// A longer chain of conditions can overflow the parser of a database. Leaving out what lies deeper
/// only reads more.
const MAX_DEPTH: usize = 32;

/// An argument of the statement.
#[derive(Clone, PartialEq, Debug)]
pub enum Arg {
    Text(String),
    Integer(i64),
}

impl From<&Operand> for Arg {
    fn from(operand: &Operand) -> Self {
        match operand {
            Operand::Text(text) => Self::Text(text.clone()),
            Operand::Integer(number) => Self::Integer(*number),
        }
    }
}

impl Arg {
    pub fn boxed(self) -> Box<dyn ToSql> {
        match self {
            Self::Text(text) => Box::new(text),
            Self::Integer(number) => Box::new(number),
        }
    }
}

/// The spans that started after `after` and no later than `until`, and that the predicate holds
/// for.
#[derive(Clone, Debug)]
pub struct Scan {
    pub project: Uuid,
    pub after: DateTime<Utc>,
    pub until: DateTime<Utc>,
    pub predicate: Predicate,
    /// Whether to read all of their traces.
    pub whole_traces: bool,
}

/// A statement being written, with its arguments in order.
struct Writer<'a> {
    dialect: &'a Dialect,
    args: Vec<Arg>,
}

impl Writer<'_> {
    fn range(&mut self, scan: &Scan, margin: TimeDelta) -> String {
        let (from, to) = (scan.after - margin, scan.until + margin);
        self.args.extend([
            Arg::Text(scan.project.to_string()),
            // Finds the partitions. It may hold less than the nanoseconds a span started at.
            Arg::Text(stamp(from.trunc_subsecs(0))),
            Arg::Text(stamp(to.trunc_subsecs(0) + TimeDelta::seconds(1))),
            Arg::Integer(nanoseconds(from)),
            Arg::Integer(nanoseconds(to)),
        ]);
        let start = self.dialect.start;
        format!(
            "project_id=? AND recorded_at>=? AND recorded_at<=? AND {start} >= ? AND {start} <= ?"
        )
    }

    fn predicate(&mut self, predicate: &Predicate, depth: usize) -> String {
        if depth == MAX_DEPTH {
            return "1 = 1".into();
        }
        match predicate {
            Predicate::Any => "1 = 1".into(),
            Predicate::Compare(column, comparison, operand) => {
                self.args.push(operand.into());
                format!("{} {} ?", column.name(), comparison.sign())
            }
            Predicate::Attribute(key, value) => {
                let Dialect {
                    attribute,
                    is_array,
                    ..
                } = self.dialect;
                let key = Arg::Text(key.clone());
                self.args.push(key.clone());
                let equal = if *value == Operand::Integer(0) {
                    // The float -0.0, which equals it, is stored with its sign.
                    "IN ('0', '-0')"
                } else {
                    self.args.push(Arg::Text(value.to_string()));
                    "= ?"
                };
                self.args.push(key);
                format!("({attribute} {equal} OR {is_array})")
            }
            Predicate::And(left, right) => self.joined("AND", left, right, depth),
            Predicate::Or(left, right) => self.joined("OR", left, right, depth),
        }
    }

    fn joined(&mut self, join: &str, left: &Predicate, right: &Predicate, depth: usize) -> String {
        let left = self.predicate(left, depth + 1);
        let right = self.predicate(right, depth + 1);
        format!("({left} {join} {right})")
    }
}

impl Scan {
    /// The statement that reads the spans, a trace at a time, and its arguments.
    pub fn sql(&self, dialect: &Dialect) -> (String, Vec<Arg>) {
        let mut writer = Writer {
            dialect,
            args: vec![],
        };
        let Dialect {
            start,
            columns,
            output,
            version,
            settings,
            ..
        } = dialect;
        let matches = if self.whole_traces {
            String::new()
        } else {
            writer.predicate(&self.predicate, 0)
        };
        let near = writer.range(self, MARGIN);
        let within = writer.range(self, TimeDelta::zero());
        let predicate = writer.predicate(&self.predicate, 0);
        let spans = format!(
            "{near} AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE {within} AND {predicate})"
        );
        let query = if self.whole_traces {
            format!("SELECT {output} FROM spans_v2 WHERE {spans}")
        } else {
            // A span that was sent again is judged by the row a read of its whole trace would keep,
            // even when that row falls outside the range.
            writer.args.extend([
                Arg::Integer(nanoseconds(self.after)),
                Arg::Integer(nanoseconds(self.until)),
            ]);
            format!(
                "SELECT {output} FROM (SELECT {columns}, start_time_unix_nano, ({matches}) AS matches_span, row_number() OVER (PARTITION BY trace_id, span_id ORDER BY duration DESC, {version} DESC) AS retry_rank FROM spans_v2 WHERE {spans}) AS versions WHERE retry_rank = 1 AND matches_span AND {start} BETWEEN ? AND ?"
            )
        };
        (format!("{query} ORDER BY trace_id{settings}"), writer.args)
    }
}

#[cfg(test)]
mod tests {
    use chrono::{DateTime, TimeDelta};
    use uuid::Uuid;

    use super::{Arg, CLICKHOUSE, DUCKDB, SQLITE, Scan};
    use crate::query::trace::{
        operators::Comparison,
        predicate::{Column, Operand, Predicate},
    };

    fn scan(predicate: Predicate, whole_traces: bool) -> Scan {
        let after = DateTime::from_timestamp(1_700_000_000, 500).unwrap();
        Scan {
            project: Uuid::nil(),
            after,
            until: after + TimeDelta::minutes(1),
            predicate,
            whole_traces,
        }
    }

    #[test]
    fn every_store_gets_as_many_arguments_as_it_reads() {
        let name = Predicate::Compare(
            Column::Name,
            Comparison::Equal,
            Operand::Text("GET /".into()),
        );
        let zero = Predicate::Attribute("zero".into(), Operand::Integer(0));
        let code = Predicate::Attribute("code".into(), Operand::Integer(500));
        let predicate = Predicate::Or(name.into(), Predicate::And(zero.into(), code.into()).into());
        for dialect in [&SQLITE, &DUCKDB, &CLICKHOUSE] {
            for whole in [false, true] {
                let (sql, args) = scan(predicate.clone(), whole).sql(dialect);
                assert_eq!(sql.matches('?').count(), args.len(), "{sql}");
                assert!(sql.ends_with(&format!(" ORDER BY trace_id{}", dialect.settings)));
                assert!(sql.contains(&format!("({} IN ('0', '-0') OR ", dialect.attribute)));
                assert_eq!(sql.contains("retry_rank"), !whole);
            }
        }
    }

    #[test]
    fn the_statement_for_whole_traces() {
        let kind = Predicate::Compare(Column::Kind, Comparison::Equal, Operand::Integer(2));
        let (sql, args) = scan(kind, true).sql(&SQLITE);
        let range = "project_id=? AND recorded_at>=? AND recorded_at<=? AND CAST(start_time_unix_nano AS INTEGER) >= ? AND CAST(start_time_unix_nano AS INTEGER) <= ?";
        assert_eq!(
            sql,
            format!(
                "SELECT trace_id, span_id, parent_span_id, duration, otlp FROM spans_v2 WHERE {range} AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE {range} AND span_kind = ?) ORDER BY trace_id"
            )
        );
        let text = |text: &str| Arg::Text(text.into());
        assert_eq!(
            args,
            [
                text("00000000-0000-0000-0000-000000000000"),
                text("2023-11-13T22:13:20.000000000Z"),
                text("2023-11-15T22:14:21.000000000Z"),
                Arg::Integer(1_699_913_600_000_000_500),
                Arg::Integer(1_700_086_460_000_000_500),
                text("00000000-0000-0000-0000-000000000000"),
                text("2023-11-14T22:13:20.000000000Z"),
                text("2023-11-14T22:14:21.000000000Z"),
                Arg::Integer(1_700_000_000_000_000_500),
                Arg::Integer(1_700_000_060_000_000_500),
                Arg::Integer(2),
            ]
        );
    }

    #[test]
    fn a_deep_predicate_reads_more() {
        let name = || Predicate::Compare(Column::Name, Comparison::Equal, Operand::Integer(1));
        let deep = (0..40).fold(name(), |deep, _| Predicate::And(deep.into(), name().into()));
        let (sql, args) = scan(deep, true).sql(&SQLITE);
        assert!(sql.contains("(1 = 1 AND 1 = 1)"), "{sql}");
        assert_eq!(sql.matches('?').count(), args.len(), "{sql}");
    }
}
