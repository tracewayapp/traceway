//! Inserts, held back until the commit and sent as one statement per table.

use std::{
    collections::{BTreeMap, BTreeSet},
    mem, panic,
    sync::{Arc, Mutex},
    thread::{self, ScopedJoinHandle},
};

use rusqlite::{
    Result,
    types::{ToSqlOutput, ValueRef},
};

use super::{
    Answer, Retry, Rows, Store,
    native::{Block, Types},
    row::Insert,
};
use crate::db::remote::{
    failure,
    statement::{borrowed, owned},
};
use crate::unwind::Lock;

/// ClickHouse's own default for one insert, see `ASYNC_INSERT`.
const MAX_PARTITIONS: usize = 100;
const WRITER_STACK: usize = 2 << 20;
const DAY: usize = "2026-03-04".len();
const MONTH: usize = "2026-03".len();

#[derive(Default)]
pub struct Pending {
    is_open: bool,
    /// By the statement that adds a row to them.
    batches: BTreeMap<String, Batch>,
}

/// The rows for one table.
struct Batch {
    insert: Insert,
    block: Block,
    partition: Option<PartitionKey>,
    partitions: BTreeSet<Vec<u8>>,
}

/// What tells the partition of a row, in the tables whose times come from clients.
struct PartitionKey {
    /// The place of the time among the columns.
    column: usize,
    /// How much of the time, which is a text in UTC: its day, or only its month.
    length: usize,
}

impl PartitionKey {
    fn new(insert: &Insert) -> Option<Self> {
        let (time, length) = match insert.table.as_str() {
            "ai_traces_v2" | "endpoints_v2" | "exceptions_v2" | "spans_v2" | "tasks_v2"
            | "metric_histograms" | "metric_points" | "profiles" | "session_recordings" => {
                ("recorded_at", DAY)
            }
            "metric_exemplars" => ("recorded_at", MONTH),
            "log_records" => ("timestamp", DAY),
            "profiling_samples" => ("start_time", DAY),
            "sessions" => ("started_at", DAY),
            _ => return None,
        };
        let column = insert.columns.iter().position(|column| column == time)?;
        Some(Self { column, length })
    }

    fn of<'a>(&self, row: &'a [ToSqlOutput]) -> Option<&'a [u8]> {
        match borrowed(row.get(self.column)?) {
            Ok(ValueRef::Text(time)) => time.get(..self.length),
            _ => None,
        }
    }
}

impl Batch {
    fn new(insert: Insert, types: &Types) -> Result<Self> {
        Ok(Self {
            block: types.block(&insert.columns)?,
            partition: PartitionKey::new(&insert),
            insert,
            partitions: BTreeSet::new(),
        })
    }

    fn add(&mut self, args: Vec<ToSqlOutput>) -> Result<()> {
        let row = self.insert.row(args)?;
        let partition = self.partition.as_ref().and_then(|key| key.of(&row));
        if let Some(partition) = partition.filter(|p| !self.partitions.contains(*p)) {
            if self.partitions.len() >= MAX_PARTITIONS {
                return Err(failure(format!(
                    "one insert would write rows into more than {MAX_PARTITIONS} partitions"
                )));
            }
            self.partitions.insert(partition.into());
        }
        self.block.add(&row)
    }

    fn encode(&self) -> Result<Encoded> {
        let rows = Rows {
            count: self.block.count,
            data: self.block.encode()?,
        };
        Ok((self.insert.sql(), rows))
    }
}

/// A statement with the rows it inserts.
type Encoded = (String, Rows);

impl Store {
    /// Inserts one row, or holds it back within a transaction. A deletion is sent at once.
    pub fn execute(&self, sql: &str, args: Vec<ToSqlOutput>) -> Result<usize> {
        if sql.starts_with("DELETE FROM ") {
            let args: Vec<_> = args.into_iter().map(owned).collect::<Result<_>>()?;
            self.command_with(sql, &args)?;
            return Ok(0);
        }
        let mut pending = self.pending.borrow_mut();
        if let Some(batch) = pending.batches.get_mut(sql) {
            batch.add(args)?;
        } else if pending.is_open {
            let batch = pending.batches.entry(sql.into());
            batch.or_insert(self.batch(sql)?).add(args)?;
        } else {
            let mut batch = self.batch(sql)?;
            batch.add(args)?;
            self.insert(batch.encode()?)?;
        }
        Ok(1)
    }

    fn batch(&self, sql: &str) -> Result<Batch> {
        let insert = Insert::parse(sql)?;
        let types = self.types(&insert.table)?;
        Batch::new(insert, &types)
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
            .try_for_each(|(_, batch)| self.insert(batch.encode()?))
    }

    /// Writes what was held back, or nothing when a row does not fit its table. Each table waits for the
    /// server's own flush, so they are written at the same time.
    pub fn flush(&self) -> Result<()> {
        let batches = self.pending.take().batches;
        let mut tables = batches
            .into_values()
            .map(|batch| batch.encode().map(Mutex::new))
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

    fn insert_table(&self, table: &Mutex<Encoded>) -> Result<()> {
        self.insert(mem::take(&mut *table.guard()))
    }

    fn insert(&self, (sql, rows): Encoded) -> Result<()> {
        self.request(&sql, rows, &[]).and_then(Answer::finish)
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

    const INSERT: &str = "INSERT INTO metric_points(name,recorded_at) VALUES(?,?)";

    #[test]
    fn partitions_follow_the_time_of_a_row() {
        let at = "2026-03-04T23:59:59.999999999Z";
        for (table, at, expected) in [
            ("spans_v2", at, Some("2026-03-04")),
            ("metric_points", "2026-03-04 01:00:00", Some("2026-03-04")),
            ("metric_exemplars", at, Some("2026-03")),
            ("check_results", at, None),
        ] {
            let sql = format!("INSERT INTO {table}(project_id,recorded_at) VALUES(?,?)");
            let key = PartitionKey::new(&Insert::parse(&sql).unwrap());
            let row = ["p", at].map(ToSqlOutput::from);
            let partition = key.as_ref().and_then(|key| key.of(&row));
            assert_eq!(partition, expected.map(str::as_bytes), "{table}");
        }
    }

    #[test]
    fn one_insert_spans_few_partitions() {
        let store = Store::at("http://127.0.0.1:9");
        let columns = [("name", "String"), ("recorded_at", "DateTime64(3)")];
        let types = Arc::new(Types::new(columns.into_iter()));
        let mut tables = store.server.tables.guard();
        tables.insert("metric_points".into(), types);
        drop(tables);
        let insert = |day: i64| {
            let at = chrono::DateTime::from_timestamp(1_700_000_000 + day * 86_400, 0).unwrap();
            let at = crate::time::stamp(at);
            store.execute(INSERT, vec!["m".into(), at.into()])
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
