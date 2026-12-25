//! The telemetry store: SQLite, DuckDB or ClickHouse, as the build says, behind the names of `rusqlite`.

#[cfg(feature = "duckdb")]
mod duckdb;
mod insert;
mod sql;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
mod sqlite;

use chrono::{DateTime, Utc};

#[cfg(feature = "duckdb")]
pub use self::duckdb::{migrate, open_store, reader};
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub use self::sqlite::{migrate, open_store, quantiles, reader};
#[cfg(feature = "pgch")]
pub use crate::db::remote::{Connection, Row, params_from_iter};
pub use crate::db::telemetry::sql::*;
#[cfg(feature = "duckdb")]
pub use crate::monitoring::duck::Connection;
#[cfg(feature = "duckdb")]
pub use ::duckdb::{Error, Result, Row, ToSql, params, params_from_iter};
pub use insert::{Inserter, Inserts};
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub use rusqlite::{Connection, Error, Result, Row, ToSql, params, params_from_iter};
#[cfg(feature = "pgch")]
pub use rusqlite::{Error, Result, ToSql, params};

/// A store with its tables, for tests.
#[cfg(all(test, not(feature = "pgch")))]
pub fn open(path: &str) -> anyhow::Result<Connection> {
    let mut db = open_store(path)?;
    migrate(&mut db)?;
    Ok(db)
}

/// Every row of a query, each read by `read`.
pub fn collect<T, A: IntoIterator>(
    db: &Connection,
    sql: &str,
    args: A,
    mut read: impl FnMut(&Row) -> crate::Result<T>,
) -> crate::Result<Vec<T>>
where
    A::Item: ToSql,
{
    let mut statement = db.prepare(sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut found = Vec::new();
    while let Some(row) = rows.next()? {
        found.push(read(row)?);
    }
    Ok(found)
}

/// A stored time, which each store spells in its own way.
pub fn time(stored: String) -> crate::Result<DateTime<Utc>> {
    let shown = crate::time::display_date(stored);
    shown
        .parse()
        .map_err(|_| crate::error::internal(format!("{shown} is not a time")))
}
