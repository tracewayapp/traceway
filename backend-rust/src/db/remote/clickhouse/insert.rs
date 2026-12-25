//! Inserts, held back until the commit and sent as one statement per table.

use std::{
    collections::{BTreeMap, HashSet},
    mem, panic,
    sync::Mutex,
    thread::{self, ScopedJoinHandle},
};

use chrono::{DateTime, Datelike, NaiveDate, Utc};
use rusqlite::{Result, types::Value};

use super::{
    Answer, Store,
    row::{self, Insert},
};
use crate::db::remote::failure;
use crate::unwind::Lock;

/// ClickHouse's own default for one insert, see `ASYNC_INSERT`.
const MAX_PARTITIONS: usize = 100;
const WRITER_STACK: usize = 2 << 20;

#[derive(Default)]
pub struct Pending {
    is_open: bool,
    batches: BTreeMap<String, Batch>,
}

/// The rows for one statement.
#[derive(Default)]
struct Batch {
    rows: Vec<u8>,
    partitions: HashSet<Partition>,
}

/// The day a partition is for, or the first of its month.
type Partition = NaiveDate;

impl Pending {
    fn add(&mut self, insert: &Insert) -> Result<()> {
        let batch = self.batches.entry(insert.sql()).or_default();
        if let Some(partition) = partition(insert) {
            let is_full = batch.partitions.len() >= MAX_PARTITIONS;
            if is_full && !batch.partitions.contains(&partition) {
                return Err(failure(format!(
                    "one insert would write rows into more than {MAX_PARTITIONS} partitions"
                )));
            }
            batch.partitions.insert(partition);
        }
        insert.write(&mut batch.rows)
    }
}

/// The partition a row lands in, for the tables whose times come from clients.
fn partition(insert: &Insert) -> Option<Partition> {
    let column = match insert.table {
        "ai_traces_v2" | "endpoints_v2" | "exceptions_v2" | "spans_v2" | "tasks_v2"
        | "metric_histograms" | "metric_points" | "profiles" | "session_recordings"
        | "metric_exemplars" => "recorded_at",
        "log_records" => "timestamp",
        "profiling_samples" => "start_time",
        "sessions" => "started_at",
        _ => return None,
    };
    let time = insert.text(column)?;
    let day = match DateTime::parse_from_rfc3339(time) {
        Ok(time) => time.with_timezone(&Utc).date_naive(),
        Err(_) => NaiveDate::parse_from_str(time.get(..10)?, "%Y-%m-%d").ok()?,
    };
    if insert.table == "metric_exemplars" {
        day.with_day(1)
    } else {
        Some(day)
    }
}

impl Store {
    /// Inserts one row, or holds it back within a transaction. A deletion is sent at once.
    pub fn execute(&self, sql: &str, args: Vec<Value>) -> Result<usize> {
        if sql.starts_with("DELETE FROM ") {
            self.command_with(sql, &args)?;
            return Ok(0);
        }
        let insert = Insert::parse(sql, args)?;
        let mut pending = self.pending.borrow_mut();
        if pending.is_open {
            pending.add(&insert)?;
        } else {
            drop(pending);
            let mut rows = Vec::new();
            insert.write(&mut rows)?;
            self.insert(&insert.sql(), rows)?;
        }
        Ok(1)
    }

    pub fn begin(&self) {
        *self.pending.borrow_mut() = Pending {
            is_open: true,
            batches: BTreeMap::new(),
        };
    }

    pub fn discard(&self) {
        self.pending.take();
    }

    /// Writes the rows of one table ahead of the others, which a failure then leaves unwritten.
    pub fn flush_table(&self, table: &str) -> Result<()> {
        let start = row::start(table);
        let mut pending = self.pending.borrow_mut();
        let batches: Vec<_> = pending
            .batches
            .extract_if(.., |sql, _| sql.starts_with(&start))
            .collect();
        drop(pending);
        batches
            .into_iter()
            .try_for_each(|(sql, batch)| self.insert(&sql, batch.rows))
    }

    /// Writes what was held back. Each table waits for the server's own flush, so they are written at
    /// the same time.
    pub fn flush(&self) -> Result<()> {
        let batches = self.pending.take().batches;
        let mut tables = batches
            .into_iter()
            .map(|(sql, batch)| Mutex::new((sql, batch.rows)))
            .collect::<Vec<_>>();
        let Some(own) = tables.pop() else {
            return Ok(());
        };
        thread::scope(|scope| {
            let writers: Vec<_> = tables
                .iter()
                .map(|table| {
                    let store = self.writer();
                    thread::Builder::new()
                        .stack_size(WRITER_STACK)
                        .spawn_scoped(scope, move || store.insert_table(table))
                })
                .collect();
            let mut result = self.insert_table(&own);
            for (writer, table) in writers.into_iter().zip(&tables) {
                let written = match writer.map(ScopedJoinHandle::join) {
                    Ok(Ok(written)) => written,
                    Ok(Err(payload)) => panic::resume_unwind(payload),
                    // The system gives no more threads.
                    Err(_) => self.insert_table(table),
                };
                result = result.and(written);
            }
            result
        })
    }

    fn insert_table(&self, table: &Mutex<(String, Vec<u8>)>) -> Result<()> {
        let (sql, rows) = mem::take(&mut *table.guard());
        self.insert(&sql, rows)
    }

    fn insert(&self, sql: &str, rows: Vec<u8>) -> Result<()> {
        self.request(sql, rows, &[]).and_then(Answer::finish)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const INSERT: &str =
        "INSERT INTO metric_points(project_id,name,value,tags,recorded_at) VALUES(?,?,?,?,?)";

    fn text(text: &str) -> Value {
        Value::Text(text.into())
    }

    #[test]
    fn partitions_follow_the_time_of_a_row() {
        for (table, at, expected) in [
            (
                "spans_v2",
                "2026-03-04T23:59:59.999999999Z",
                Some("2026-03-04"),
            ),
            (
                "metric_exemplars",
                "2026-03-04T01:00:00Z",
                Some("2026-03-01"),
            ),
            ("check_results", "2026-03-04T01:00:00Z", None),
            ("metric_points", "2026-03-04 01:00:00", Some("2026-03-04")),
        ] {
            let sql = format!("INSERT INTO {table}(project_id,recorded_at) VALUES(?,?)");
            let insert = Insert::parse(&sql, vec![text("p"), text(at)]).unwrap();
            let day = partition(&insert).map(|day| day.to_string());
            assert_eq!(day.as_deref(), expected, "{table}");
        }
    }

    #[test]
    fn one_insert_spans_few_partitions() {
        let store = Store::at("http://127.0.0.1:9");
        let insert = |day: i64| {
            let at = DateTime::from_timestamp(1_700_000_000 + day * 86_400, 0).unwrap();
            let values = vec![
                text("p"),
                text("m"),
                Value::Real(1.),
                text("{}"),
                Value::Text(crate::time::stamp(at)),
            ];
            store.execute(INSERT, values)
        };
        store.begin();
        for day in 0..MAX_PARTITIONS as i64 {
            insert(day).unwrap();
            insert(day).unwrap();
        }
        assert!(insert(-1).is_err());
        insert(5).unwrap();
        store.discard();
        store.begin();
        insert(-1).unwrap();
        store.discard();
    }
}
