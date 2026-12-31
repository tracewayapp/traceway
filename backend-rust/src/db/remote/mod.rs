//! PostgreSQL as the main database and ClickHouse for telemetry, behind the part of `rusqlite`'s
//! interface the rest of the server is written against.

mod clickhouse;
mod failure;
mod migrations;
mod placeholders;
mod pool;
mod postgres;
mod statement;

use std::{env, ops::Deref, time::Instant};

use rusqlite::Result;

use crate::{
    config::dotenv,
    db::telemetry::{Common, Field},
};
pub use clickhouse::{Sending, Store as ClickHouse};
pub use failure::{Failure, failure};
pub use pool::{Lease, SESSIONS, lookups, readers, writers};
pub use postgres::gave_up_since;
use postgres::{Role, Store as Postgres};
use statement::Bind;
pub use statement::{Row, Statement, params_from_iter};

/// Opens the main database, for what is done before the first request, and the telemetry, both migrated.
pub fn open() -> anyhow::Result<(Connection, Connection)> {
    let clickhouse = ClickHouse::connect()?;
    let postgres = Postgres::connect(Role::Owner)?;
    migrations::run(&postgres, &clickhouse)?;
    Ok((Connection::Pg(postgres), Connection::Ch(clickhouse)))
}

/// Opens both databases as they are, without migrating them or starting workers: a release check runs
/// while the previous process is still up. Reads `.env` if the process is still single-threaded.
pub fn preflight_connections() -> anyhow::Result<(Connection, Connection)> {
    dotenv::load_if_single_threaded();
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

    /// A session of the main database for work that keeps it, outside the pools.
    pub fn apart() -> Result<Self> {
        Postgres::connect(Role::Writer).map(Self::Pg)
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
        match self {
            Self::Pg(db) => db.execute(sql, args.values()?),
            Self::Ch(db) => args.with(|args| db.execute(sql, args)),
        }
    }

    /// Inserts a row of telemetry that has `common` in its first columns.
    pub fn insert(&self, sql: &str, common: Option<&Common>, own: &[Field]) -> Result<()> {
        match self {
            Self::Pg(_) => Err(failure("PostgreSQL holds no telemetry")),
            Self::Ch(db) => db.add(sql, common, own),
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

    /// Commits without waiting for ClickHouse, unless it needs these tables to be written before others.
    pub fn commit_later(mut self, tables: &[&str]) -> Result<Vec<Sending>> {
        if let Connection::Ch(db) = self.db
            && (tables.is_empty() || db.tables() < 2)
        {
            self.is_open = false;
            return db.flush_later();
        }
        self.commit_in_order(tables).map(|()| vec![])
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

/// An environment variable, which may be set to nothing.
fn setting(name: &str, default: &str) -> String {
    env::var(name).unwrap_or_else(|_| default.into())
}
