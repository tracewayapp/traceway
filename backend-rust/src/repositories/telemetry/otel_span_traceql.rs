//! Spans as TraceQL reads them, a trace at a time.

use chrono::{SubsecRound, TimeDelta};

use super::store::otel_span_traceql::{DIALECT, span_row};
use crate::{
    db::telemetry::{Connection, ToSql, params_from_iter},
    error::Result,
    models::traceql::{MARGIN, Operand, Predicate, Scan, SpanRow, nanoseconds},
    time::stamp,
};

/// What differs between the stores.
pub struct Dialect {
    /// The stored text of the span attribute whose key is the one argument, or `''` or `NULL`.
    pub attribute: &'static str,
    /// Whether that text is an array, which is stored as JSON.
    pub is_array: &'static str,
    /// Formats a span attribute key as the argument expected by `attribute` and `is_array`.
    pub attribute_key: fn(&str) -> String,
    pub start: &'static str,
    pub columns: &'static str,
    /// `columns` as the outer statement reads them.
    pub output: &'static str,
    pub version: &'static str,
    pub settings: &'static str,
}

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
    fn boxed(self) -> Box<dyn ToSql> {
        match self {
            Self::Text(text) => Box::new(text),
            Self::Integer(number) => Box::new(number),
        }
    }
}

/// Hands the spans of a scan to `each`. Those of a trace follow each other. `check_time` can end a
/// read that takes too long.
pub fn spans(
    db: &Connection,
    scan: &Scan,
    check_time: impl Fn() -> Result<()>,
    mut each: impl FnMut(SpanRow) -> Result<()>,
) -> Result<()> {
    let (sql, args) = statement(scan);
    let mut statement = db.prepare(&sql)?;
    let mut rows = statement.query(params_from_iter(args.into_iter().map(Arg::boxed)))?;
    while let Some(row) = rows.next()? {
        check_time()?;
        each(span_row(row)?)?;
    }
    Ok(())
}

/// A statement being written, with its arguments in order.
struct Writer {
    args: Vec<Arg>,
}

impl Writer {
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
        let start = DIALECT.start;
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
                    attribute_key,
                    ..
                } = DIALECT;
                let key = Arg::Text(attribute_key(key));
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

/// The statement that reads the spans, a trace at a time, and its arguments.
pub fn statement(scan: &Scan) -> (String, Vec<Arg>) {
    let mut writer = Writer { args: vec![] };
    let Dialect {
        start,
        columns,
        output,
        version,
        settings,
        ..
    } = DIALECT;
    let matches = if scan.whole_traces {
        String::new()
    } else {
        writer.predicate(&scan.predicate, 0)
    };
    let near = writer.range(scan, MARGIN);
    let within = writer.range(scan, TimeDelta::zero());
    let predicate = writer.predicate(&scan.predicate, 0);
    let spans = format!(
        "{near} AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE {within} AND {predicate})"
    );
    let query = if scan.whole_traces {
        format!("SELECT {output} FROM spans_v2 WHERE {spans}")
    } else {
        // A span that was sent again is judged by the row a read of its whole trace would keep,
        // even when that row falls outside the range.
        writer.args.extend([
            Arg::Integer(nanoseconds(scan.after)),
            Arg::Integer(nanoseconds(scan.until)),
        ]);
        format!(
            "SELECT {output} FROM (SELECT {columns}, start_time_unix_nano, ({matches}) AS matches_span, row_number() OVER (PARTITION BY trace_id, span_id ORDER BY duration DESC, {version} DESC) AS retry_rank FROM spans_v2 WHERE {spans}) AS versions WHERE retry_rank = 1 AND matches_span AND {start} BETWEEN ? AND ?"
        )
    };
    (format!("{query} ORDER BY trace_id{settings}"), writer.args)
}

#[cfg(test)]
mod tests {
    use chrono::{DateTime, TimeDelta};
    use uuid::Uuid;

    use super::{DIALECT, statement};
    use crate::models::traceql::{Column, Comparison, Operand, Predicate, Scan};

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
        for whole in [false, true] {
            let (sql, args) = statement(&scan(predicate.clone(), whole));
            assert_eq!(sql.matches('?').count(), args.len(), "{sql}");
            assert!(sql.ends_with(&format!(" ORDER BY trace_id{}", DIALECT.settings)));
            assert!(sql.contains(&format!("({} IN ('0', '-0') OR ", DIALECT.attribute)));
            assert_eq!(sql.contains("retry_rank"), !whole);
        }
    }

    #[test]
    fn a_deep_predicate_reads_more() {
        let name = || Predicate::Compare(Column::Name, Comparison::Equal, Operand::Integer(1));
        let deep = (0..40).fold(name(), |deep, _| Predicate::And(deep.into(), name().into()));
        let (sql, args) = statement(&scan(deep, true));
        assert!(sql.contains("(1 = 1 AND 1 = 1)"), "{sql}");
        assert_eq!(sql.matches('?').count(), args.len(), "{sql}");
    }
}
