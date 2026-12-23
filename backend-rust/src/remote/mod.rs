//! Shared result decoding and parameter binding for the PostgreSQL + ClickHouse build.
mod clickhouse;
mod pool;
mod postgres;
pub mod repair;
pub use clickhouse::TRANSIENT;
pub use pool::{Lease, READERS, readers};
pub use postgres::UNAVAILABLE;
use rusqlite::{
    Error, Result, ToSql,
    types::{FromSql, ToSqlOutput, Value, ValueRef},
};
use std::{cell::Cell, ops::Deref, sync::Arc};

fn failure(e: impl std::fmt::Display) -> Error {
    Error::ToSqlConversionFailure(std::io::Error::other(e.to_string()).into())
}

pub fn open() -> anyhow::Result<(Connection, Connection)> {
    let ch = clickhouse::Store::connect()?;
    let pg = postgres::Store::connect(false)?;
    pg.migrate(&ch)?;
    Ok((Connection::Pg(pg), Connection::Ch(ch)))
}

/// Open the same stores as the server without starting workers or applying
/// migrations. A release check must run while the old process is still up.
/// Reads `.env`, so call it before starting a thread.
pub fn preflight_connections() -> anyhow::Result<(Connection, Connection)> {
    // SAFETY: see above.
    unsafe { crate::dotenv::load() };
    let ch = clickhouse::Store::connect()?;
    anyhow::ensure!(
        ch.preflight(false)? > 0,
        "missing ClickHouse migration history"
    );
    let pg = postgres::Store::connect(true)?;
    Ok((Connection::Pg(pg), Connection::Ch(ch)))
}

fn migration_version(name: &str) -> anyhow::Result<i64> {
    Ok(name.split('_').next().unwrap_or(name).parse()?)
}

/// golang-migrate refuses to start if a previously installed binary does not
/// contain the migration recorded in the ledger. Separate that change from
/// switching runtimes, including for the application's extension tables.
fn migration_target(
    table: &str,
    files: &[(&str, &str)],
    applied: i64,
    upgrade: bool,
) -> anyhow::Result<i64> {
    let latest = files
        .last()
        .map(|f| migration_version(f.0))
        .transpose()?
        .unwrap_or(0);
    if applied == 0 {
        return Ok(latest);
    }
    anyhow::ensure!(
        files
            .iter()
            .any(|f| migration_version(f.0).ok() == Some(applied)),
        "{table} version {applied} is unknown to this binary (latest {latest})"
    );
    if !upgrade && applied != latest {
        // The only missing change is an optional index. Keep the existing
        // ledger and schema intact so the 183 Go release can still start.
        if table == "schema_migrations"
            && applied == 183
            && files
                .last()
                .is_some_and(|f| f.0 == "0184_create_refresh_tokens_user_idx")
        {
            eprintln!("Deferring PostgreSQL index 184 for rollback compatibility with Go at 183");
            return Ok(applied);
        }
        anyhow::bail!(
            "{table} needs migrations from {applied} to {latest}. Back up both stores and stage a matching Go release first. For an offline migration only, set RUST_ALLOW_SCHEMA_UPGRADE=true"
        );
    }
    Ok(latest)
}

pub enum Connection {
    Pg(postgres::Store),
    Ch(clickhouse::Store),
}
pub struct Transaction<'a> {
    db: &'a Connection,
    active: Cell<bool>,
}
impl Deref for Transaction<'_> {
    type Target = Connection;
    fn deref(&self) -> &Connection {
        self.db
    }
}
impl Transaction<'_> {
    /// ClickHouse has no transactions: these tables are written one after another, so whatever a retry
    /// of the request must not find stored goes last.
    pub fn commit_in_order(self, tables: &[&str]) -> Result<()> {
        if let Connection::Ch(ch) = self.db {
            for table in tables {
                ch.flush_table(table)?
            }
        }
        self.commit()
    }
    pub fn commit(self) -> Result<()> {
        match self.db {
            Connection::Pg(pg) => pg.command("COMMIT")?,
            Connection::Ch(ch) => ch.flush()?,
        }
        self.active.set(false);
        Ok(())
    }
}
impl Drop for Transaction<'_> {
    fn drop(&mut self) {
        if self.active.get() {
            match self.db {
                Connection::Pg(pg) => {
                    let _ = pg.command("ROLLBACK");
                }
                Connection::Ch(ch) => ch.discard(),
            }
        }
    }
}

pub struct Row {
    names: Arc<Vec<String>>,
    values: Vec<Value>,
}
pub trait Index {
    fn resolve(self, keys: &[String]) -> Result<usize>;
}
impl Index for usize {
    fn resolve(self, _: &[String]) -> Result<usize> {
        Ok(self)
    }
}
impl Index for &str {
    fn resolve(self, keys: &[String]) -> Result<usize> {
        keys.iter()
            .position(|k| k == self)
            .ok_or_else(|| Error::InvalidColumnName(self.into()))
    }
}
impl Row {
    pub fn get<I: Index, T: FromSql>(&self, i: I) -> Result<T> {
        let index = i.resolve(&self.names)?;
        let v = self
            .values
            .get(index)
            .ok_or(Error::InvalidColumnIndex(index))?;
        T::column_result(ValueRef::from(v))
            .map_err(|e| Error::FromSqlConversionFailure(index, v.data_type(), Box::new(e)))
    }
}
enum Data {
    Pg(std::vec::IntoIter<Row>),
    Ch(Box<clickhouse::Stream>),
}
impl Data {
    fn next(&mut self) -> Result<Option<Row>> {
        match self {
            Self::Pg(rows) => Ok(rows.next()),
            Self::Ch(rows) => rows.next(),
        }
    }
}
pub struct Rows {
    data: Data,
    current: Option<Row>,
}
impl Rows {
    pub fn next(&mut self) -> Result<Option<&Row>> {
        self.current = self.data.next()?;
        Ok(self.current.as_ref())
    }
}
pub struct Statement<'a> {
    db: &'a Connection,
    sql: String,
}

pub trait Bind {
    fn values(self) -> Result<Vec<Value>>;
}
fn value(t: impl ToSql) -> Result<Value> {
    match t.to_sql()? {
        ToSqlOutput::Owned(v) => Ok(v),
        ToSqlOutput::Borrowed(v) => Ok(v.into()),
        _ => Err(failure("unsupported parameter")),
    }
}
impl Bind for &[&dyn ToSql] {
    fn values(self) -> Result<Vec<Value>> {
        self.iter().map(value).collect()
    }
}
impl Bind for [&dyn ToSql; 0] {
    fn values(self) -> Result<Vec<Value>> {
        Ok(vec![])
    }
}
macro_rules! arrays {
    ($($n:literal),*)=>{$(impl<T:ToSql> Bind for [T;$n]{fn values(self)->Result<Vec<Value>>{self.into_iter().map(value).collect()}})*}
}
arrays!(1, 2, 3, 4, 5, 6, 7, 8);
impl Bind for Result<Vec<Value>> {
    fn values(self) -> Self {
        self
    }
}
pub fn params_from_iter<I: IntoIterator>(values: I) -> Result<Vec<Value>>
where
    I::Item: ToSql,
{
    values.into_iter().map(value).collect()
}
impl Connection {
    pub fn rollback(&self) {
        match self {
            Self::Pg(pg) => pg.rollback(),
            Self::Ch(ch) => ch.discard(),
        }
    }
    /// Opens the session again when the server closed it. Only for a session outside a transaction.
    pub fn revive(&mut self) -> Result<()> {
        if let Self::Pg(pg) = self
            && !pg.alive()
        {
            crate::monitoring::log("PostgreSQL closed the connection, opening a new one");
            *pg = postgres::Store::connect(false)?;
            pg.bound_waits()?;
        }
        Ok(())
    }
    /// For a server that is about to answer requests. Its migrations and backfills wait for a peer's.
    pub fn bound_waits(&self) -> Result<()> {
        match self {
            Self::Pg(pg) => pg.bound_waits(),
            Self::Ch(_) => Ok(()),
        }
    }
    pub fn try_clone(&self) -> Result<Self> {
        match self {
            Self::Ch(ch) => Ok(Self::Ch(ch.writer())),
            Self::Pg(_) => Err(failure("cannot clone a PostgreSQL session")),
        }
    }

    /// Ends the reads of a ClickHouse client by `until`.
    pub fn limit(&self, until: std::time::Instant) {
        if let Self::Ch(ch) = self {
            ch.limit(until);
        }
    }

    pub fn transaction(&mut self) -> Result<Transaction<'_>> {
        match self {
            Self::Pg(pg) => pg.command("BEGIN")?,
            Self::Ch(ch) => ch.begin(),
        }
        Ok(Transaction {
            db: self,
            active: Cell::new(true),
        })
    }
    pub fn last_insert_rowid(&self) -> i64 {
        match self {
            Self::Pg(pg) => pg.last.get(),
            Self::Ch(_) => unreachable!("no generated keys on ClickHouse"),
        }
    }
    pub fn prepare(&self, sql: &str) -> Result<Statement<'_>> {
        Ok(Statement {
            db: self,
            sql: sql.into(),
        })
    }
    pub fn prepare_cached(&self, sql: &str) -> Result<Statement<'_>> {
        self.prepare(sql)
    }
    pub fn query_row<T>(
        &self,
        sql: &str,
        args: impl Bind,
        f: impl FnOnce(&Row) -> Result<T>,
    ) -> Result<T> {
        self.prepare(sql)?.query_row(args, f)
    }
    pub fn execute(&self, sql: &str, args: impl Bind) -> Result<usize> {
        let args = args.values()?;
        match self {
            Self::Pg(pg) => pg.execute(sql, args),
            Self::Ch(ch) => ch.execute(sql, args),
        }
    }
}
impl Statement<'_> {
    pub fn execute(&mut self, args: impl Bind) -> Result<usize> {
        self.db.execute(&self.sql, args)
    }
    pub fn query(&mut self, args: impl Bind) -> Result<Rows> {
        let args = args.values()?;
        let data = match self.db {
            Connection::Pg(pg) => Data::Pg(pg.query(&self.sql, args)?.into_iter()),
            Connection::Ch(ch) => Data::Ch(Box::new(ch.read(&self.sql, args)?)),
        };
        Ok(Rows {
            data,
            current: None,
        })
    }
    pub fn exists(&mut self, args: impl Bind) -> Result<bool> {
        Ok(self.query(args)?.next()?.is_some())
    }
    pub fn query_row<T>(
        &mut self,
        args: impl Bind,
        f: impl FnOnce(&Row) -> Result<T>,
    ) -> Result<T> {
        f(self
            .query(args)?
            .next()?
            .ok_or(Error::QueryReturnedNoRows)?)
    }
    pub fn query_map<T>(
        &mut self,
        args: impl Bind,
        mut f: impl FnMut(&Row) -> Result<T>,
    ) -> Result<impl Iterator<Item = Result<T>>> {
        let mut data = Some(self.query(args)?.data);
        Ok(std::iter::from_fn(move || {
            match data.as_mut()?.next() {
                Ok(Some(row)) => Some(f(&row)),
                Ok(None) => None,
                Err(e) => {
                    // A broken result ends here: its caller must not take what came for all of it.
                    data = None;
                    Some(Err(e))
                }
            }
        }))
    }
}

fn placeholders(sql: &str, mut marker: impl FnMut(usize, &str) -> String) -> String {
    let bytes = sql.as_bytes();
    let mut result = String::with_capacity(sql.len());
    let (mut start, mut i, mut highest) = (0, 0, 0usize);
    while i < bytes.len() {
        match bytes[i] {
            b'?' => {
                result.push_str(&sql[start..i]);
                let pos = i;
                i += 1;
                while bytes.get(i).is_some_and(u8::is_ascii_digit) {
                    i += 1;
                }
                // SQLite assigns anonymous parameters after the largest slot used so far.
                let slot = if pos + 1 == i {
                    highest.saturating_add(1)
                } else {
                    sql[pos + 1..i].parse().unwrap_or(0)
                };
                highest = highest.max(slot);
                result.push_str(&marker(slot, &sql[..pos]));
                start = i;
            }
            quote @ (b'\'' | b'"' | b'`') => {
                i += 1;
                while i < bytes.len() {
                    i += 1;
                    if bytes[i - 1] == quote {
                        if bytes.get(i) != Some(&quote) {
                            break;
                        }
                        i += 1;
                    }
                }
            }
            b'-' if bytes.get(i + 1) == Some(&b'-') => {
                i += sql[i..].find('\n').unwrap_or(bytes.len() - i);
            }
            b'/' if bytes.get(i + 1) == Some(&b'*') => {
                let mut depth = 1;
                i += 2;
                while i < bytes.len() && depth > 0 {
                    match bytes.get(i..i + 2) {
                        Some(b"/*") => {
                            depth += 1;
                            i += 2;
                        }
                        Some(b"*/") => {
                            depth -= 1;
                            i += 2;
                        }
                        _ => i += 1,
                    }
                }
            }
            b'$' => {
                let left = i;
                i += 1;
                while bytes
                    .get(i)
                    .is_some_and(|b| b.is_ascii_alphanumeric() || *b == b'_')
                {
                    i += 1;
                }
                if bytes.get(i) == Some(&b'$') {
                    i += 1;
                    let tag = &sql[left..i];
                    i = sql[i..]
                        .find(tag)
                        .map_or(bytes.len(), |n| i + n + tag.len());
                }
            }
            _ => i += 1,
        }
    }
    result.push_str(&sql[start..]);
    result
}
fn setting(name: &str, default: &str) -> String {
    std::env::var(name).unwrap_or_else(|_| default.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cutover_keeps_go_rollback_possible() {
        let pg = "schema_migrations";
        let files = &[
            ("0183_column", ""),
            ("0184_create_refresh_tokens_user_idx", ""),
        ];
        assert_eq!(migration_target(pg, files, 0, false).unwrap(), 184);
        assert_eq!(migration_target(pg, files, 183, false).unwrap(), 183);
        assert_eq!(migration_target(pg, files, 183, true).unwrap(), 184);
        assert_eq!(migration_target(pg, files, 184, false).unwrap(), 184);
        assert!(migration_target(pg, files, 185, true).is_err());
        assert!(migration_target("extension", files, 183, false).is_err());
        assert!(migration_target(pg, &[("0183_x", ""), ("0184_other", "")], 183, false).is_err());
        assert!(migration_target(pg, crate::PG, 177, false).is_err());
        assert!(migration_target("ClickHouse", crate::CH, 122, false).is_err());
    }

    #[test]
    fn only_rewrite_bind_positions() {
        let sql = r#"SELECT '?9', 'it''s ?', "?", `?`, /* ?1 /* ? */ ? */ ?3, ?1, ?, ?3,
            $$ ? $$, $body$ ? $body$, -- ?
            ? FROM t WHERE k='é?'"#;
        let mapped = placeholders(sql, |i, _| format!("${i}"));
        assert_eq!(
            mapped,
            r#"SELECT '?9', 'it''s ?', "?", `?`, /* ?1 /* ? */ ? */ $3, $1, $4, $3,
            $$ ? $$, $body$ ? $body$, -- ?
            $5 FROM t WHERE k='é?'"#
        );
    }
}
