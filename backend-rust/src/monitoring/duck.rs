//! DuckDB's connection with its statements as spans. DuckDB has no hook to trace them with, so the
//! connection, its statements, transactions and appenders are wrapped. The span of a statement runs from
//! its preparation until it is dropped, when its rows have been read.

use std::{
    borrow::Cow,
    cell::{Cell, RefCell},
    marker::PhantomData,
    ops::{Deref, DerefMut},
};

use duckdb::{CachedStatement, Params, Result, Row};

use super::{
    sql::{self, Database, begin, end_transaction, record},
    wire::now,
};
use crate::db::reset::Reset;

static DATABASE: Database = Database {
    system: "duckdb",
    name: Cow::Borrowed("telemetry"),
};

thread_local! {
    static OPEN: RefCell<Vec<Option<String>>> = const { RefCell::new(Vec::new()) };
}
/// A DuckDB error converted on this thread fails the statement that is still open.
pub fn failed(e: &duckdb::Error) {
    OPEN.with(|o| {
        if let Some(slot) = o.borrow_mut().last_mut() {
            *slot = Some(e.to_string());
        }
    });
}
struct Timed {
    sql: String,
    start: u64,
}
impl Timed {
    fn new(sql: &str) -> Self {
        OPEN.with(|o| o.borrow_mut().push(None));
        Self {
            sql: sql.into(),
            start: now(),
        }
    }
}
impl Drop for Timed {
    fn drop(&mut self) {
        let error = OPEN.with(|o| o.borrow_mut().pop()).flatten();
        record(
            &DATABASE,
            sql::Statement {
                sql: &self.sql,
                start: self.start,
                end: now(),
                rows: 0,
                error,
            },
        );
    }
}
fn timed<T>(sql: &str, f: impl FnOnce() -> Result<T>) -> Result<T> {
    let timed = Timed::new(sql);
    let result = f();
    if let Err(e) = &result {
        failed(e);
    }
    drop(timed);
    result
}

/// DuckDB plans a statement when it is prepared, and again with the values of its parameters whenever it
/// runs, to skip what they rule out. Both are the same work, most of a short read, so the first is done
/// once.
const PREPARED: usize = 64;

pub struct Connection(duckdb::Connection);
impl Deref for Connection {
    type Target = duckdb::Connection;
    fn deref(&self) -> &duckdb::Connection {
        &self.0
    }
}
impl DerefMut for Connection {
    fn deref_mut(&mut self) -> &mut duckdb::Connection {
        &mut self.0
    }
}
impl Reset for Connection {
    fn reset(&mut self) {
        self.0.reset()
    }
}
impl From<duckdb::Connection> for Connection {
    fn from(c: duckdb::Connection) -> Self {
        c.set_prepared_statement_cache_capacity(PREPARED);
        Self(c)
    }
}
pub struct Statement<'a, S> {
    inner: S,
    _timed: Timed,
    _conn: PhantomData<&'a ()>,
}
impl<'a> Deref for Statement<'a, duckdb::Statement<'a>> {
    type Target = duckdb::Statement<'a>;
    fn deref(&self) -> &Self::Target {
        &self.inner
    }
}
impl<'a> DerefMut for Statement<'a, duckdb::Statement<'a>> {
    fn deref_mut(&mut self) -> &mut Self::Target {
        &mut self.inner
    }
}
impl<'a> Deref for Statement<'a, CachedStatement<'a>> {
    type Target = duckdb::Statement<'a>;
    fn deref(&self) -> &Self::Target {
        &self.inner
    }
}
impl<'a> DerefMut for Statement<'a, CachedStatement<'a>> {
    fn deref_mut(&mut self) -> &mut Self::Target {
        &mut self.inner
    }
}
impl<'a> Statement<'a, CachedStatement<'a>> {
    /// Forgets the statement and its result.
    pub fn discard(self) {
        self.inner.discard();
    }
}
pub struct Appender<'a> {
    inner: duckdb::Appender<'a>,
    _timed: Timed,
}
impl<'a> Deref for Appender<'a> {
    type Target = duckdb::Appender<'a>;
    fn deref(&self) -> &Self::Target {
        &self.inner
    }
}
impl DerefMut for Appender<'_> {
    fn deref_mut(&mut self) -> &mut Self::Target {
        &mut self.inner
    }
}
impl Drop for Appender<'_> {
    fn drop(&mut self) {
        if let Err(e) = self.inner.flush() {
            failed(&e);
        }
    }
}

impl Connection {
    pub fn prepare(&self, sql: &str) -> Result<Statement<'_, duckdb::Statement<'_>>> {
        let timed = Timed::new(sql);
        let inner = self.0.prepare(sql).inspect_err(failed)?;
        Ok(Statement {
            inner,
            _timed: timed,
            _conn: PhantomData,
        })
    }

    /// For a statement with a short result, which is kept with it.
    pub fn prepare_cached(&self, sql: &str) -> Result<Statement<'_, CachedStatement<'_>>> {
        let timed = Timed::new(sql);
        let inner = self.0.prepare_cached(sql).inspect_err(failed)?;
        Ok(Statement {
            inner,
            _timed: timed,
            _conn: PhantomData,
        })
    }

    pub fn execute<P: Params>(&self, sql: &str, params: P) -> Result<usize> {
        timed(sql, || self.0.prepare_cached(sql)?.execute(params))
    }

    pub fn execute_batch(&self, sql: &str) -> Result<()> {
        timed(sql, || self.0.execute_batch(sql))
    }

    pub fn query_row<T, P, F>(&self, sql: &str, params: P, f: F) -> Result<T>
    where
        P: Params,
        F: FnOnce(&Row<'_>) -> Result<T>,
    {
        timed(sql, || self.0.prepare_cached(sql)?.query_row(params, f))
    }

    /// Its span is an INSERT that is open while rows are appended and flushed.
    pub fn appender(&self, table: &str) -> Result<Appender<'_>> {
        let timed = Timed::new(&format!("INSERT INTO {table}"));
        let inner = self.0.appender(table).inspect_err(failed)?;
        Ok(Appender {
            inner,
            _timed: timed,
        })
    }

    /// An appender of some columns; the others take their defaults.
    pub fn appender_with_columns(&self, table: &str, columns: &[&str]) -> Result<Appender<'_>> {
        let timed = Timed::new(&format!("INSERT INTO {table}"));
        let inner = self
            .0
            .appender_with_columns(table, columns)
            .inspect_err(failed)?;
        Ok(Appender {
            inner,
            _timed: timed,
        })
    }

    pub fn transaction(&mut self) -> Result<Transaction<'_>> {
        self.0.execute_batch("BEGIN TRANSACTION")?;
        begin(&DATABASE);
        Ok(Transaction {
            conn: self,
            open: Cell::new(true),
        })
    }

    pub fn try_clone(&self) -> Result<Self> {
        self.0.try_clone().map(Self::from)
    }
}

pub struct Transaction<'a> {
    conn: &'a Connection,
    open: Cell<bool>,
}
impl Deref for Transaction<'_> {
    type Target = Connection;
    fn deref(&self) -> &Connection {
        self.conn
    }
}
impl Transaction<'_> {
    fn finish(&self, sql: &str) -> Result<()> {
        self.open.set(false);
        end_transaction(&DATABASE);
        self.conn.0.execute_batch(sql)
    }

    pub fn commit(self) -> Result<()> {
        self.finish("COMMIT")
    }
}
impl Drop for Transaction<'_> {
    fn drop(&mut self) {
        if self.open.get() {
            let _ = self.finish("ROLLBACK");
        }
    }
}
