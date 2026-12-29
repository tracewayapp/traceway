//! Inserts, held back until the commit and sent as one statement per table, with the rows of other
//! uploads that wait for the same table.

use std::{
    collections::{BTreeSet, HashMap},
    mem, slice,
    sync::{Arc, Condvar, Mutex, PoisonError},
};

use chrono::DateTime;
use rusqlite::{Result, types::ToSqlOutput};

use super::{
    Answer, Retry, Rows, Store,
    native::{Block, Types},
    packed::Blocks,
    row::{Insert, otlp_parts},
};
use crate::{
    db::{
        remote::{
            Failure, failure,
            statement::{borrowed, owned},
        },
        telemetry::{Common, Field},
        together::{self, Together},
    },
    monitoring,
    time::stamp,
    unwind::Lock,
};

/// ClickHouse's own default for one insert, see `ASYNC_INSERT`.
const MAX_PARTITIONS: usize = 100;
/// An insert of so many rows is worth a part of its own and does not wait for others.
const LARGE: usize = 1000;
/// ClickHouse builds the skip indexes of a part when it writes it, and again whenever it merges it with
/// others. That of an insert is small and soon merged, so its own indexes are left out.
const INDEX_ON_INSERT: &str = "materialize_skip_indexes_on_insert";
/// How many blocks each destination keeps, about as many as can be filled at the same time.
const MAX_FREE: usize = 16;
const NANOS_PER_DAY: i64 = 86_400_000_000_000;
const DAY: usize = "2026-03-04".len();
const MONTH: usize = "2026-03".len();

#[derive(Default)]
pub struct Pending {
    is_open: bool,
    batches: Vec<Batch>,
}

/// All that inserts with the same statement have in common.
pub struct Destination {
    /// As the repositories have it.
    statement: String,
    insert: Insert,
    /// As it is sent.
    sql: String,
    partition: Option<PartitionKey>,
    /// Where the inserts of several uploads become one: ClickHouse makes a part of the table out of every
    /// insert, whatever its size.
    line: Together<Encoded, rusqlite::Error>,
    /// The blocks of inserts before, whose columns have room for the next.
    free: Mutex<Vec<Block>>,
}

/// The destinations written to so far, by their statements.
pub type Destinations = Mutex<HashMap<String, Arc<Destination>>>;

/// The rows of one upload for one table.
struct Batch {
    to: Arc<Destination>,
    block: Block,
    partitions: BTreeSet<Vec<u8>>,
    /// The day of the last row, as a number.
    day: Option<i64>,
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

    fn of(&self, time: &Field) -> Option<Vec<u8>> {
        let mut time = match time {
            Field::Time(nanos) => stamp(DateTime::from_timestamp_nanos(*nanos)).into_bytes(),
            Field::Text(time) => time.as_bytes().to_vec(),
            Field::Bytes(time) => time.to_vec(),
            _ => return None,
        };
        (time.len() >= self.length).then(|| {
            time.truncate(self.length);
            time
        })
    }
}

impl Batch {
    fn new(to: Arc<Destination>, block: Block) -> Self {
        Self {
            to,
            block,
            partitions: BTreeSet::new(),
            day: None,
        }
    }

    /// Adds a row that has `common` in its first columns.
    fn add(&mut self, common: Option<&Common>, own: &[Field]) -> Result<()> {
        let first = common.map(|common| &common.values[..]).unwrap_or_default();
        let row = self.to.insert.row(first.len(), own)?;
        self.see_partition(first, row.first)?;
        match row.otlp {
            None => self.block.add(common, row.first.iter().copied()),
            Some(Field::Otlp(otlp)) => {
                let parts = [
                    Field::Joined(&otlp.resource),
                    Field::Joined(&otlp.scope),
                    Field::Bytes(otlp.span),
                ];
                self.block
                    .add(common, row.first.iter().copied().chain(parts))
            }
            Some(Field::Bytes(otlp)) => {
                let parts = otlp_parts(otlp)?;
                let parts = parts.iter().map(|part| Field::Bytes(part));
                self.block
                    .add(common, row.first.iter().copied().chain(parts))
            }
            Some(_) => Err(failure("missing OTLP bytes")),
        }
    }

    fn see_partition(&mut self, common: &[Field], own: &[Field]) -> Result<()> {
        let Some(key) = &self.to.partition else {
            return Ok(());
        };
        let time = match key.column.checked_sub(common.len()) {
            Some(column) => own.get(column),
            None => common.get(key.column),
        };
        let Some(time) = time else {
            return Ok(());
        };
        // Most rows are of the day of the one before.
        let day = match time {
            Field::Time(nanos) => Some(nanos.div_euclid(NANOS_PER_DAY)),
            _ => None,
        };
        if day.is_some() && day == self.day {
            return Ok(());
        }
        let Some(partition) = key.of(time) else {
            return Ok(());
        };
        if !self.partitions.contains(&partition) {
            if self.partitions.len() >= MAX_PARTITIONS {
                return Err(too_many_partitions());
            }
            self.partitions.insert(partition);
        }
        self.day = day;
        Ok(())
    }

    fn encode(self) -> Result<Encoded> {
        let Self {
            to,
            mut block,
            partitions,
            ..
        } = self;
        let encoded = Encoded {
            count: block.count,
            blocks: block.encode()?,
            partitions,
            to,
        };
        if block.clear() {
            let mut free = encoded.to.free.guard();
            if free.len() < MAX_FREE {
                free.push(block);
            }
        }
        Ok(encoded)
    }
}

fn too_many_partitions() -> rusqlite::Error {
    Failure {
        message: format!("one insert would write rows into more than {MAX_PARTITIONS} partitions"),
        is_unsent: true,
        ..Failure::default()
    }
    .into()
}

/// Rows, ready to be sent.
pub struct Encoded {
    to: Arc<Destination>,
    count: usize,
    blocks: Blocks,
    partitions: BTreeSet<Vec<u8>>,
}

impl together::Failure for rusqlite::Error {
    fn again(&self) -> Self {
        let known = Failure::of(self);
        Failure {
            message: self.to_string(),
            is_transient: known.is_some_and(|failure| failure.is_transient),
            is_over_limit: known.is_some_and(|failure| failure.is_over_limit),
            is_unsent: known.is_some_and(|failure| failure.is_unsent),
        }
        .into()
    }

    /// Once an insert was sent, some of it may be stored, whatever the answer: ClickHouse writes each
    /// partition and each materialized view on its own.
    fn is_refusal(&self) -> bool {
        Failure::of(self).is_some_and(|failure| failure.is_unsent)
    }

    fn panicked() -> Self {
        failure("storing the rows of several uploads panicked")
    }
}

/// The inserts of one upload into several tables. Each waits for its table, so they are sent at the same
/// time, by the thread of the upload and by as many others as start before it is done.
struct Tables {
    waiting: Mutex<Waiting>,
    done: Condvar,
}

struct Waiting {
    inserts: Vec<Encoded>,
    running: usize,
    result: Result<()>,
}

impl Tables {
    fn send(&self, store: &Store) {
        struct Running<'a>(&'a Tables, Option<Result<()>>);
        impl Drop for Running<'_> {
            fn drop(&mut self) {
                let sent = self.1.take();
                let sent = sent.unwrap_or_else(|| Err(failure("an insert panicked")));
                let mut waiting = self.0.waiting.guard();
                waiting.running -= 1;
                if waiting.result.is_ok() {
                    waiting.result = sent;
                }
                drop(waiting);
                self.0.done.notify_all();
            }
        }
        loop {
            let mut waiting = self.waiting.guard();
            let Some(insert) = waiting.inserts.pop() else {
                return;
            };
            waiting.running += 1;
            drop(waiting);
            let mut running = Running(self, None);
            running.1 = Some(store.insert(insert));
        }
    }

    fn wait(&self) -> Result<()> {
        let waiting = self
            .done
            .wait_while(self.waiting.guard(), |waiting| waiting.running > 0);
        let mut waiting = waiting.unwrap_or_else(PoisonError::into_inner);
        mem::replace(&mut waiting.result, Ok(()))
    }
}

impl Store {
    /// Inserts one row, or holds it back within a transaction. A deletion is sent at once.
    pub fn execute(&self, sql: &str, args: Vec<ToSqlOutput>) -> Result<usize> {
        if sql.starts_with("DELETE FROM ") {
            let args: Vec<_> = args.into_iter().map(owned).collect::<Result<_>>()?;
            self.command_with(sql, &args)?;
            return Ok(0);
        }
        let row = args.iter().map(|arg| borrowed(arg).map(Field::from));
        let row: Vec<_> = row.collect::<Result<_>>()?;
        self.add(sql, None, &row)?;
        Ok(1)
    }

    /// Inserts one row that has `common` in its first columns, or holds it back within a transaction.
    pub fn add(&self, sql: &str, common: Option<&Common>, own: &[Field]) -> Result<()> {
        let mut pending = self.pending.borrow_mut();
        let mut batches = pending.batches.iter_mut();
        if let Some(batch) = batches.find(|batch| batch.to.statement == sql) {
            return batch.add(common, own);
        }
        let mut batch = self.batch(sql)?;
        if pending.is_open {
            pending.batches.push(batch);
            let mut batches = pending.batches.iter_mut();
            return batches.next_back().map_or(Ok(()), |b| b.add(common, own));
        }
        batch.add(common, own)?;
        self.insert(batch.encode()?)
    }

    fn batch(&self, sql: &str) -> Result<Batch> {
        let known = self.server.destinations.guard().get(sql).cloned();
        let to = match known {
            Some(to) => to,
            None => {
                let insert = Insert::parse(sql)?;
                let to = Arc::new(Destination {
                    statement: sql.into(),
                    sql: insert.sql(),
                    partition: PartitionKey::new(&insert),
                    insert,
                    line: Together::new(1),
                    free: Mutex::default(),
                });
                let mut destinations = self.server.destinations.guard();
                destinations.entry(sql.into()).or_insert(to).clone()
            }
        };
        let free = to.free.guard().pop();
        let block = match free {
            Some(block) => block,
            None => self.types(&to.insert.table)?.block(&to.insert.columns)?,
        };
        Ok(Batch::new(to, block))
    }

    pub fn begin(&self) {
        *self.pending.borrow_mut() = Pending {
            is_open: true,
            batches: vec![],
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
            .extract_if(.., |batch| batch.to.insert.table == table)
            .collect();
        drop(pending);
        batches
            .into_iter()
            .try_for_each(|batch| self.insert(batch.encode()?))
    }

    /// Writes what was held back, or nothing when a row does not fit its table.
    pub fn flush(&self) -> Result<()> {
        let batches = self.pending.take().batches.into_iter();
        let mut inserts = batches.map(Batch::encode).collect::<Result<Vec<_>>>()?;
        let runtime = tokio::runtime::Handle::try_current();
        let (Ok(_), 2..) = (runtime, inserts.len()) else {
            return inserts.drain(..).try_for_each(|insert| self.insert(insert));
        };
        let others = inserts.len() - 1;
        let tables = Arc::new(Tables {
            waiting: Mutex::new(Waiting {
                inserts,
                running: 0,
                result: Ok(()),
            }),
            done: Condvar::new(),
        });
        for _ in 0..others {
            let (tables, store) = (tables.clone(), self.writer());
            drop(monitoring::blocking(move || tables.send(&store)));
        }
        tables.send(self);
        tables.wait()
    }

    fn insert(&self, insert: Encoded) -> Result<()> {
        if insert.count >= LARGE {
            together::arrived();
            return self.send(slice::from_ref(&insert));
        }
        let (to, count) = (insert.to.clone(), insert.count);
        to.line.add(insert, count, |inserts| self.send(inserts))
    }

    /// Sends inserts with the same statement as one.
    fn send(&self, inserts: &[Encoded]) -> Result<()> {
        let Some(first) = inserts.first() else {
            return Ok(());
        };
        let partitions: BTreeSet<_> = inserts.iter().flat_map(|i| &i.partitions).collect();
        if partitions.len() > MAX_PARTITIONS {
            return Err(too_many_partitions());
        }
        let rows = Rows {
            count: inserts.iter().map(|insert| insert.count).sum(),
            blocks: inserts.iter().map(|insert| &insert.blocks).collect(),
        };
        let settings = self.insert_settings()?;
        let sent = self.request(&first.to.sql, rows, settings);
        sent.and_then(Answer::finish)
    }

    /// An older server refuses a setting that it does not have.
    fn insert_settings(&self) -> Result<&[(String, String)]> {
        let settings = &self.server.insert_settings;
        if let Some(known) = settings.get() {
            return Ok(known);
        }
        let sql = format!(
            "SELECT name,0 FROM system.settings WHERE name='{INDEX_ON_INSERT}' FORMAT TSVRaw"
        );
        let answer = self.exchange(&sql, Rows::default(), &[], Retry::Refused)?;
        let answer = answer.text()?;
        let found = answer.lines().filter_map(|line| line.split_once('\t'));
        let found = found.map(|(name, value)| (name.into(), value.into()));
        let found = found.collect();
        Ok(settings.get_or_init(|| found))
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
            let row = ["p", at].map(Field::Text);
            let partition = key.as_ref().and_then(|key| key.of(&row[key.column]));
            assert_eq!(partition.as_deref(), expected.map(str::as_bytes), "{table}");
        }
        let sql = "INSERT INTO spans_v2(recorded_at) VALUES(?)";
        let key = PartitionKey::new(&Insert::parse(sql).unwrap()).unwrap();
        let partition = key.of(&Field::Time(NANOS_PER_DAY - 1)).unwrap();
        assert_eq!(partition, b"1970-01-01");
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
