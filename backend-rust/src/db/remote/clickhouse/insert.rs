//! Inserts, held back until the commit and sent as one statement per table, with the rows of other
//! uploads that wait for the same table.

use std::{
    collections::{BTreeSet, HashMap},
    mem, slice,
    sync::{Arc, Mutex},
};

use chrono::DateTime;
use rusqlite::{Result, types::ToSqlOutput};
use tokio::runtime::Handle;

use super::{
    Answer, Retry, Rows, Store,
    line::{Line, Sending},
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
    },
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
/// The rollups of the metrics are views, which would otherwise fill their tables one after the other.
const VIEWS_AT_ONCE: &str = "parallel_view_processing";
/// Rows with so many bytes are packed by the upload that has them, few as they may be: that is how they
/// take the least memory while they wait, and to the server so much is worth a block.
const LARGE_BLOCK: usize = 256 << 10;
/// How many bytes of room the blocks that a destination keeps may have. As long as the server stores an
/// insert, hundreds of blocks wait for the next one.
const MAX_FREE: usize = 32 << 20;
/// The same for the block that they are joined in.
const MAX_JOINED: usize = 16 << 20;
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
    line: Arc<Line>,
    /// The blocks of inserts before, whose columns have room for the next.
    free: Mutex<Free>,
    /// The block that the last uploads were joined in.
    joined: Mutex<Option<Block>>,
}

#[derive(Default)]
struct Free {
    /// Each with its room.
    blocks: Vec<(Block, usize)>,
    room: usize,
}

impl Free {
    fn take(&mut self) -> Option<Block> {
        let (block, room) = self.blocks.pop()?;
        self.room -= room;
        Some(block)
    }

    fn keep(&mut self, block: Block, room: usize) {
        if self.room + room <= MAX_FREE {
            self.room += room;
            self.blocks.push((block, room));
        }
    }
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
            None => self.block.add(common, row.first),
            Some(Field::Otlp(otlp)) => {
                let parts = [
                    Field::Joined(&otlp.resource),
                    Field::Joined(&otlp.scope),
                    Field::Bytes(otlp.span),
                ];
                self.block.add(common, row.first.iter().chain(&parts))
            }
            Some(Field::Bytes(otlp)) => {
                let parts = otlp_parts(otlp)?;
                let parts = parts.each_ref().map(|part| Field::Bytes(part));
                self.block.add(common, row.first.iter().chain(&parts))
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

    /// Ends it. Much is packed here and now, a little when it is known what it is sent with.
    fn close(mut self) -> Result<Closed> {
        self.block.close()?;
        let mut closed = Closed {
            count: self.block.count,
            block: self.block,
            packed: None,
            partitions: self.partitions,
            to: self.to,
        };
        if closed.count >= LARGE || closed.block.size() >= LARGE_BLOCK {
            closed.packed = Some(closed.block.encode());
            closed.give_back();
        }
        Ok(closed)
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
pub struct Closed {
    to: Arc<Destination>,
    pub count: usize,
    /// Without columns once they are packed.
    block: Block,
    packed: Option<Blocks>,
    partitions: BTreeSet<Vec<u8>>,
}

impl Closed {
    /// Leaves the room of its block to others.
    fn give_back(&mut self) {
        let mut block = mem::take(&mut self.block);
        if let Some(room) = block.clear() {
            self.to.free.guard().keep(block, room);
        }
    }
}

impl Drop for Closed {
    fn drop(&mut self) {
        if self.packed.is_none() {
            self.give_back();
        }
    }
}

/// Packs the rows of inserts with the same statement that are not yet. They become one block, because the
/// server goes through every column of each.
fn join(inserts: &[Closed]) -> Vec<Blocks> {
    let open: Vec<_> = inserts.iter().filter(|i| i.packed.is_none()).collect();
    let [first, _, ..] = open[..] else {
        return open.iter().map(|insert| insert.block.encode()).collect();
    };
    let kept = first.to.joined.guard().take();
    let mut joined = kept.unwrap_or_default();
    // One with a null where others have none has other types.
    let apart = open.iter().filter(|insert| !joined.append(&insert.block));
    let mut blocks: Vec<_> = apart.map(|insert| insert.block.encode()).collect();
    blocks.push(joined.encode());
    if joined.clear().is_some_and(|room| room <= MAX_JOINED) {
        *first.to.joined.guard() = Some(joined);
    }
    blocks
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
        self.insert(batch.close()?)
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
                    line: Arc::default(),
                    free: Mutex::default(),
                    joined: Mutex::default(),
                });
                let mut destinations = self.server.destinations.guard();
                destinations.entry(sql.into()).or_insert(to).clone()
            }
        };
        let free = to.free.guard().take();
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
            .try_for_each(|batch| self.insert(batch.close()?))
    }

    /// Writes what was held back, or nothing when a row does not fit its table.
    pub fn flush(&self) -> Result<()> {
        let mut inserts = self.closed()?;
        if Handle::try_current().is_err() {
            return inserts.into_iter().try_for_each(|i| self.insert(i));
        }
        let Some(last) = inserts.pop() else {
            return Ok(());
        };
        // Each waits for its table, so they are sent at the same time.
        let others: Vec<_> = inserts.into_iter().map(|i| self.insert_later(i)).collect();
        let sent = self.insert(last);
        others
            .into_iter()
            .map(Sending::wait)
            .fold(sent, Result::and)
    }

    /// The same without waiting for the server. Only what is large is sent at once, when it is all there is.
    pub fn flush_later(&self) -> Result<Vec<Sending>> {
        let inserts = self.closed()?;
        if let [insert] = &inserts[..]
            && insert.count >= LARGE
        {
            return self.send(&inserts).map(|()| vec![]);
        }
        Ok(inserts.into_iter().map(|i| self.insert_later(i)).collect())
    }

    /// How many tables the rows held back are for.
    pub fn tables(&self) -> usize {
        self.pending.borrow().batches.len()
    }

    fn closed(&self) -> Result<Vec<Closed>> {
        let batches = self.pending.take().batches.into_iter();
        batches.map(Batch::close).collect()
    }

    fn insert(&self, insert: Closed) -> Result<()> {
        if insert.count >= LARGE {
            return self.send(slice::from_ref(&insert));
        }
        insert.to.line.clone().send(insert, self)
    }

    fn insert_later(&self, insert: Closed) -> Sending {
        if insert.count >= LARGE {
            let store = self.writer();
            return Sending::alone(move || store.send(slice::from_ref(&insert)));
        }
        insert.to.line.clone().send_later(insert, self)
    }

    /// Sends inserts with the same statement as one.
    pub fn send(&self, inserts: &[Closed]) -> Result<()> {
        let Some(first) = inserts.first() else {
            return Ok(());
        };
        let partitions: BTreeSet<_> = inserts.iter().flat_map(|i| &i.partitions).collect();
        if partitions.len() > MAX_PARTITIONS {
            return Err(too_many_partitions());
        }
        let joined = join(inserts);
        let packed = inserts.iter().filter_map(|insert| insert.packed.as_ref());
        let rows = Rows {
            count: inserts.iter().map(|insert| insert.count).sum(),
            blocks: packed.chain(&joined).collect(),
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
            "SELECT name,name='{VIEWS_AT_ONCE}' FROM system.settings WHERE name IN ('{INDEX_ON_INSERT}','{VIEWS_AT_ONCE}') FORMAT TSVRaw"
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
