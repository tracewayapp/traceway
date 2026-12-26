//! Inserts, held back until the commit and sent as one statement per table.

use std::{
    collections::{BTreeMap, HashSet},
    mem, panic,
    sync::{Arc, Mutex},
    thread::{self, ScopedJoinHandle},
};

use chrono::{Datelike, NaiveDate};
use rusqlite::{Result, types::Value};

use super::{
    Answer, Retry, Rows, Store,
    native::{self, Types},
    row::Insert,
};
use crate::db::remote::failure;
use crate::unwind::Lock;

/// ClickHouse's own default for one insert, see `ASYNC_INSERT`.
const MAX_PARTITIONS: usize = 100;
const WRITER_STACK: usize = 2 << 20;

#[derive(Default)]
pub struct Pending {
    is_open: bool,
    /// By the statement that adds a row to them.
    batches: BTreeMap<String, Batch>,
}

/// The rows for one table.
struct Batch {
    insert: Insert,
    /// The column that tells the partition of a row, for the tables whose times come from clients.
    time: Option<usize>,
    rows: Vec<Vec<Value>>,
    partitions: HashSet<Partition>,
}

/// The day a partition is for, or the first of its month.
type Partition = NaiveDate;

impl Pending {
    fn add(&mut self, sql: &str, args: Vec<Value>) -> Result<()> {
        if let Some(batch) = self.batches.get_mut(sql) {
            return batch.add(args);
        }
        let mut batch = Batch::new(sql)?;
        batch.add(args)?;
        self.batches.insert(sql.into(), batch);
        Ok(())
    }
}

impl Batch {
    fn new(sql: &str) -> Result<Self> {
        let insert = Insert::parse(sql)?;
        let time = partition_column(&insert.table);
        Ok(Self {
            time: insert.columns.iter().position(|c| Some(&**c) == time),
            insert,
            rows: vec![],
            partitions: HashSet::new(),
        })
    }

    fn add(&mut self, args: Vec<Value>) -> Result<()> {
        let row = self.insert.row(args)?;
        if let Some(partition) = self.partition(&row) {
            let is_full = self.partitions.len() >= MAX_PARTITIONS;
            if is_full && !self.partitions.contains(&partition) {
                return Err(failure(format!(
                    "one insert would write rows into more than {MAX_PARTITIONS} partitions"
                )));
            }
            self.partitions.insert(partition);
        }
        self.rows.push(row);
        Ok(())
    }

    fn partition(&self, row: &[Value]) -> Option<Partition> {
        let Value::Text(time) = &row[self.time?] else {
            return None;
        };
        let day = native::time(time.as_bytes()).ok()?.date_naive();
        if self.insert.table == "metric_exemplars" {
            day.with_day(1)
        } else {
            Some(day)
        }
    }

    fn encode(self, types: &Types) -> Result<Block> {
        let data = types.block(&self.insert.columns, &self.rows)?;
        let count = self.rows.len();
        Ok((self.insert.sql(), Rows { count, data }))
    }
}

/// A statement with the rows it inserts.
type Block = (String, Rows);

fn partition_column(table: &str) -> Option<&'static str> {
    Some(match table {
        "ai_traces_v2" | "endpoints_v2" | "exceptions_v2" | "spans_v2" | "tasks_v2"
        | "metric_histograms" | "metric_points" | "profiles" | "session_recordings"
        | "metric_exemplars" => "recorded_at",
        "log_records" => "timestamp",
        "profiling_samples" => "start_time",
        "sessions" => "started_at",
        _ => return None,
    })
}

impl Store {
    /// Inserts one row, or holds it back within a transaction. A deletion is sent at once.
    pub fn execute(&self, sql: &str, args: Vec<Value>) -> Result<usize> {
        if sql.starts_with("DELETE FROM ") {
            self.command_with(sql, &args)?;
            return Ok(0);
        }
        let mut pending = self.pending.borrow_mut();
        if pending.is_open {
            pending.add(sql, args)?;
        } else {
            drop(pending);
            let mut batch = Batch::new(sql)?;
            batch.add(args)?;
            self.insert(self.encode(batch)?)?;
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
        let mut pending = self.pending.borrow_mut();
        let batches: Vec<_> = pending
            .batches
            .extract_if(.., |_, batch| batch.insert.table == table)
            .collect();
        drop(pending);
        batches
            .into_iter()
            .try_for_each(|(_, batch)| self.insert(self.encode(batch)?))
    }

    /// Writes what was held back, or nothing when a row does not fit its table. Each table waits for the
    /// server's own flush, so they are written at the same time.
    pub fn flush(&self) -> Result<()> {
        let batches = self.pending.take().batches;
        let mut tables = batches
            .into_values()
            .map(|batch| self.encode(batch).map(Mutex::new))
            .collect::<Result<Vec<_>>>()?;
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

    fn insert_table(&self, table: &Mutex<Block>) -> Result<()> {
        self.insert(mem::take(&mut *table.guard()))
    }

    fn insert(&self, (sql, rows): Block) -> Result<()> {
        self.request(&sql, rows, &[]).and_then(Answer::finish)
    }

    fn encode(&self, batch: Batch) -> Result<Block> {
        let types = self.types(&batch.insert.table)?;
        batch.encode(&types)
    }

    /// The columns of a table, which are asked for once.
    fn types(&self, table: &str) -> Result<Arc<Types>> {
        if let Some(known) = self.server.tables.guard().get(table) {
            return Ok(known.clone());
        }
        let sql = format!(
            "SELECT name,type FROM system.columns WHERE database=currentDatabase() AND table='{table}' FORMAT TSVRaw"
        );
        let answer = self.exchange(&sql, Rows::default(), &[], Retry::Refused)?;
        let answer = answer.text()?;
        let columns = answer.lines().filter_map(|line| line.split_once('\t'));
        let types = Arc::new(Types::new(columns));
        if answer.is_empty() {
            return Err(failure(format!("ClickHouse has no table {table}")));
        }
        let mut tables = self.server.tables.guard();
        tables.insert(table.into(), types.clone());
        Ok(types)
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
            let batch = Batch::new(&sql).unwrap();
            let day = batch.partition(&[text("p"), text(at)]);
            let day = day.map(|day| day.to_string());
            assert_eq!(day.as_deref(), expected, "{table}");
        }
    }

    #[test]
    fn one_insert_spans_few_partitions() {
        let store = Store::at("http://127.0.0.1:9");
        let insert = |day: i64| {
            let at = chrono::DateTime::from_timestamp(1_700_000_000 + day * 86_400, 0).unwrap();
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
