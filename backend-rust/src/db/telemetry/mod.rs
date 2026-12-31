//! The telemetry store: SQLite, DuckDB or ClickHouse, as the build says, behind the names of `rusqlite`.

#[cfg(feature = "duckdb")]
mod duckdb;
mod field;
mod insert;
mod json;
#[cfg(not(feature = "pgch"))]
mod rows;
mod sql;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
mod sqlite;
pub mod value;

use chrono::{DateTime, Utc};

#[cfg(feature = "duckdb")]
use self::duckdb::sorted_by;
#[cfg(feature = "duckdb")]
pub use self::duckdb::{Writers, migrate, open_store, reader, writers};
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
use self::sqlite::sorted_by;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub use self::sqlite::{migrate, open_store, quantiles, reader, writers};
#[cfg(feature = "pgch")]
pub use crate::db::remote::{Connection, Row, params_from_iter};
pub use crate::db::telemetry::sql::*;
#[cfg(feature = "duckdb")]
pub use crate::monitoring::duck::Connection;
#[cfg(feature = "duckdb")]
pub use ::duckdb::{Error, Result, Row, ToSql, params, params_from_iter};
pub use field::{Common, Field, Map, Otlp, Shared, new_id, sort};
pub use insert::{Inserter, Inserts, Target};
pub use json::{json, text};
#[cfg(not(feature = "pgch"))]
pub use rows::Rows;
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

#[cfg(feature = "pgch")]
pub type Transaction<'a> = crate::db::remote::Transaction<'a>;
#[cfg(feature = "duckdb")]
pub type Transaction<'a> = crate::monitoring::duck::Transaction<'a>;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
pub type Transaction<'a> = rusqlite::Transaction<'a>;

/// Commits, and on ClickHouse writes these tables one after another before the others: whatever a
/// retry of the request must not find stored goes last.
#[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
pub fn commit_in_order(transaction: Transaction, tables: &[&str]) -> Result<()> {
    #[cfg(feature = "pgch")]
    return transaction.commit_in_order(tables);
    #[cfg(not(feature = "pgch"))]
    transaction.commit()
}

/// What was written, but may not be stored yet. Only ClickHouse is not waited for.
#[derive(Default)]
#[must_use]
pub struct Underway(#[cfg(feature = "pgch")] pub Vec<crate::db::remote::Sending>);

impl Underway {
    /// Returns once it is.
    #[cfg_attr(not(feature = "pgch"), expect(clippy::unused_async))]
    pub async fn done(self) -> Result<()> {
        #[cfg(feature = "pgch")]
        for sending in self.0 {
            sending.stored().await?;
        }
        Ok(())
    }

    /// The same for a thread that may wait.
    pub fn wait(self) -> Result<()> {
        #[cfg(feature = "pgch")]
        for sending in self.0 {
            sending.wait()?;
        }
        Ok(())
    }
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
    let mut statement = db.prepare_cached(sql)?;
    let mut rows = statement.query(params_from_iter(args))?;
    let mut found = Vec::new();
    while let Some(row) = rows.next()? {
        found.push(read(row)?);
    }
    #[cfg(feature = "duckdb")]
    if found.len() > duckdb::KEPT_ROWS {
        drop(rows);
        statement.discard();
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

/// Whether the store ended a read for what it cost, or an embedded one for how long it took.
pub fn over_limit(error: &Error) -> bool {
    #[cfg(feature = "pgch")]
    return crate::db::remote::Failure::of(error).is_some_and(|failure| failure.is_over_limit);
    // DuckDB's errors have no codes, but start with their kind.
    #[cfg(feature = "duckdb")]
    return error.to_string().starts_with("INTERRUPT Error");
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    return error.sqlite_error_code() == Some(rusqlite::ErrorCode::OperationInterrupted);
}

/// Reads an unsigned number of 64 bits, for which only DuckDB has a type.
pub fn unsigned(row: &Row, column: &str) -> Result<u64> {
    #[cfg(feature = "duckdb")]
    return row.get(column);
    #[cfg(not(feature = "duckdb"))]
    return Ok(match row.get::<_, rusqlite::types::Value>(column)? {
        rusqlite::types::Value::Text(text) => text.parse().unwrap_or_default(),
        rusqlite::types::Value::Integer(number) => number.max(0) as u64,
        rusqlite::types::Value::Real(number) => number as u64,
        _ => 0,
    });
}
