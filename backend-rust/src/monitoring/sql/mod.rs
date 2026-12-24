//! Statements as spans. In a transaction, a statement repeated with other arguments stays one span.

mod name;
#[cfg(not(feature = "pgch"))]
mod sqlite;

use std::{borrow::Cow, cell::RefCell, fmt::Display};

use opentelemetry_proto::tonic::trace::v1::span::SpanKind;

use super::{
    span::{Ctx, current, finished},
    wire::{int, now, string},
};
pub use name::summarize;
#[cfg(not(feature = "pgch"))]
pub use sqlite::{before_open, hook, namespace};

/// How much of a statement is reported, in bytes.
const MAX_QUERY_TEXT: usize = 2048;

/// A database: its system, and its name among the databases of this server.
#[derive(Clone, PartialEq)]
pub struct Database {
    pub system: &'static str,
    pub name: Cow<'static, str>,
}

/// A statement that ran.
pub struct Statement<'a> {
    pub sql: &'a str,
    /// Nanoseconds since 1970.
    pub start: u64,
    pub end: u64,
    /// How many rows it stored at once, when that is known.
    pub rows: usize,
    pub error: Option<String>,
}

/// A statement of an open transaction, and its repetitions.
struct Batch {
    parent: Ctx,
    database: Database,
    sql: String,
    size: usize,
    start: u64,
    /// The time spent in the database, without what passed between the repetitions.
    busy: u64,
    error: Option<String>,
}

thread_local! {
    static TRANSACTIONS: RefCell<Vec<Database>> = const { RefCell::new(Vec::new()) };
    static BATCHES: RefCell<Vec<Batch>> = const { RefCell::new(Vec::new()) };
}

impl Batch {
    fn repeats(&self, statement: &Statement, database: &Database, parent: &Ctx) -> bool {
        self.database == *database && self.sql == statement.sql && self.parent.ids() == parent.ids()
    }

    fn end(self) {
        let (operation, table) = summarize(&self.sql);
        let text = &self.sql[..self.sql.floor_char_boundary(MAX_QUERY_TEXT)];
        let mut attributes = vec![
            string("db.system.name", self.database.system),
            string("db.namespace", &*self.database.name),
            string("db.operation.name", operation.as_str()),
            string("db.query.text", text),
        ];
        let mut name = operation;
        if !table.is_empty() {
            name += &format!(" {table}");
            attributes.push(string("db.collection.name", table));
        }
        if self.size > 1 {
            attributes.push(int("db.operation.batch.size", self.size as i64));
        }
        finished(
            &self.parent,
            &name,
            SpanKind::Client,
            self.start,
            self.start + self.busy,
            attributes,
            self.error.as_deref(),
        );
    }
}

fn end_batches_of(ends: impl Fn(&Batch) -> bool) {
    // Collected first: ending a span may not find the list borrowed.
    let ended: Vec<Batch> =
        BATCHES.with(|batches| batches.borrow_mut().extract_if(.., |b| ends(b)).collect());
    ended.into_iter().for_each(Batch::end);
}

/// Ends what is still open on this thread, before the span it belongs to ends.
pub fn end_batches() {
    end_batches_of(|_| true);
}

/// A transaction began on this thread.
pub fn begin(database: &Database) {
    end_transaction(database);
    TRANSACTIONS.with(|open| open.borrow_mut().push(database.clone()));
}

/// It was committed or rolled back.
pub fn end_transaction(database: &Database) {
    end_batches_of(|batch| batch.database == *database);
    TRANSACTIONS.with(|open| open.borrow_mut().retain(|other| other != database));
}

/// Reports a statement, if the current span wants its statements reported.
pub fn record(database: &Database, statement: Statement) {
    let Some(parent) = current().filter(Ctx::statements) else {
        return;
    };
    let busy = statement.end.saturating_sub(statement.start);
    let in_transaction = TRANSACTIONS.with(|open| open.borrow().contains(database));
    let repeated = in_transaction
        && BATCHES.with(|batches| {
            let mut batches = batches.borrow_mut();
            let batch = batches
                .iter_mut()
                .find(|batch| batch.repeats(&statement, database, &parent));
            if let Some(batch) = batch {
                batch.size += 1;
                batch.busy += busy;
                batch.error = statement.error.clone().or(batch.error.take());
                return true;
            }
            false
        });
    if repeated {
        return;
    }
    let batch = Batch {
        parent,
        database: database.clone(),
        sql: statement.sql.into(),
        size: if in_transaction { 1 } else { statement.rows },
        start: statement.start,
        busy,
        error: statement.error,
    };
    if in_transaction {
        end_batches_of(|batch| batch.database == *database);
        BATCHES.with(|batches| batches.borrow_mut().push(batch));
    } else {
        batch.end();
    }
}

/// Runs a statement of a store that has no hooks of its own.
#[cfg_attr(not(feature = "pgch"), allow(dead_code))]
pub fn traced<T, E: Display>(
    database: &Database,
    sql: &str,
    rows: usize,
    run: impl FnOnce() -> Result<T, E>,
) -> Result<T, E> {
    if current().is_none() {
        return run();
    }
    let start = now();
    let result = run();
    record(
        database,
        Statement {
            sql,
            start,
            end: now(),
            rows,
            error: result.as_ref().err().map(ToString::to_string),
        },
    );
    result
}
