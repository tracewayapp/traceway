//! PostgreSQL as the main database and ClickHouse for telemetry, behind the part of `rusqlite`'s
//! interface the rest of the server is written against.

mod clickhouse;
mod migrations;
mod placeholders;
mod pool;
mod postgres;
mod statement;

use std::{env, fmt, io, ops::Deref, time::Instant};

use rusqlite::{Error, Result};

use crate::{config::dotenv, monitoring};
pub use clickhouse::{Store as ClickHouse, TRANSIENT};
pub use pool::{LOOKUPS, Lease, READERS, lookups, readers};
use postgres::{Role, Store as Postgres};
pub use postgres::{UNAVAILABLE, gave_up_since};
use statement::Bind;
pub use statement::{Row, Statement, params_from_iter};

/// Opens the main database, for writing, and the telemetry, both migrated.
pub fn open() -> anyhow::Result<(Connection, Connection)> {
    let clickhouse = ClickHouse::connect()?;
    let postgres = Postgres::connect(Role::Writer)?;
    migrations::run(&postgres, &clickhouse)?;
    Ok((Connection::Pg(postgres), Connection::Ch(clickhouse)))
}

/// Opens both databases as they are, without migrating them or starting workers: a release check runs
/// while the previous process is still up. Reads `.env`, so call it before starting a thread.
pub fn preflight_connections() -> anyhow::Result<(Connection, Connection)> {
    // SAFETY: the caller has started no thread yet.
    unsafe { dotenv::load() };
    let clickhouse = ClickHouse::connect()?;
    anyhow::ensure!(
        migrations::telemetry_version(&clickhouse, false)? > 0,
        "missing ClickHouse migration history"
    );
    let postgres = Postgres::connect(Role::Reader)?;
    Ok((Connection::Pg(postgres), Connection::Ch(clickhouse)))
}

/// A session of the main database, or a client of the telemetry.
pub enum Connection {
    Pg(Postgres),
    Ch(ClickHouse),
}

impl Connection {
    pub fn rollback(&self) {
        match self {
            Self::Pg(db) => db.rollback(),
            Self::Ch(db) => db.discard(),
        }
    }

    /// Opens the session again when the server closed it. Only for a session outside a transaction.
    pub fn revive(&mut self) -> Result<()> {
        if let Self::Pg(db) = self
            && !db.alive()
        {
            monitoring::log("PostgreSQL closed the connection, opening a new one");
            *db = Postgres::connect(Role::Writer)?;
            db.share()?;
        }
        Ok(())
    }

    /// See `Postgres::share`.
    pub fn share(&self) -> Result<()> {
        match self {
            Self::Pg(db) => db.share(),
            Self::Ch(_) => Ok(()),
        }
    }

    pub fn try_clone(&self) -> Result<Self> {
        match self {
            Self::Ch(db) => Ok(Self::Ch(db.writer())),
            Self::Pg(_) => Err(failure("cannot clone a PostgreSQL session")),
        }
    }

    /// Ends the reads of a ClickHouse client by `until`.
    pub fn limit(&self, until: Instant) {
        if let Self::Ch(db) = self {
            db.limit(until);
        }
    }

    pub fn transaction(&mut self) -> Result<Transaction<'_>> {
        match self {
            Self::Pg(db) => db.begin()?,
            Self::Ch(db) => db.begin(),
        }
        Ok(Transaction {
            db: self,
            is_open: true,
        })
    }

    pub fn last_insert_rowid(&self) -> i64 {
        match self {
            Self::Pg(db) => db.last.get(),
            Self::Ch(_) => unreachable!("no generated keys on ClickHouse"),
        }
    }

    pub fn prepare(&self, sql: &str) -> Result<Statement<'_>> {
        Ok(Statement::new(self, sql))
    }

    /// The same as `prepare`: a PostgreSQL session prepares whatever it runs again, and ClickHouse
    /// keeps no statements.
    pub fn prepare_cached(&self, sql: &str) -> Result<Statement<'_>> {
        self.prepare(sql)
    }

    pub fn query_row<T>(
        &self,
        sql: &str,
        args: impl Bind,
        read: impl FnOnce(&Row) -> Result<T>,
    ) -> Result<T> {
        self.prepare(sql)?.query_row(args, read)
    }

    pub fn execute(&self, sql: &str, args: impl Bind) -> Result<usize> {
        let args = args.values()?;
        match self {
            Self::Pg(db) => db.execute(sql, args),
            Self::Ch(db) => db.execute(sql, args),
        }
    }
}

/// Rolled back when it is dropped without a commit. ClickHouse has no transactions: its inserts are
/// held back until the commit, and sent then.
pub struct Transaction<'a> {
    db: &'a Connection,
    is_open: bool,
}

impl Transaction<'_> {
    /// Commits, and on ClickHouse writes these tables one after another before the others: whatever a
    /// retry of the request must not find stored goes last.
    pub fn commit_in_order(self, tables: &[&str]) -> Result<()> {
        if let Connection::Ch(db) = self.db {
            for table in tables {
                db.flush_table(table)?;
            }
        }
        self.commit()
    }

    pub fn commit(mut self) -> Result<()> {
        match self.db {
            Connection::Pg(db) => db.commit()?,
            Connection::Ch(db) => db.flush()?,
        }
        self.is_open = false;
        Ok(())
    }
}

impl Deref for Transaction<'_> {
    type Target = Connection;

    fn deref(&self) -> &Connection {
        self.db
    }
}

impl Drop for Transaction<'_> {
    fn drop(&mut self) {
        if self.is_open {
            self.db.rollback();
        }
    }
}

/// An error of these databases, as the one `rusqlite` has for a failure outside SQLite.
fn failure(error: impl fmt::Display) -> Error {
    Error::ToSqlConversionFailure(io::Error::other(error.to_string()).into())
}

/// An environment variable, which may be set to nothing.
fn setting(name: &str, default: &str) -> String {
    env::var(name).unwrap_or_else(|_| default.into())
}
