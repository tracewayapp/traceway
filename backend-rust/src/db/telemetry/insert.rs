//! Inserting many rows, each store in its fastest way.

use std::{borrow::Cow, cell::RefCell};

#[cfg(not(feature = "pgch"))]
use super::Rows;
use super::{Common, Connection, Field, Result, ToSql, Transaction};

#[cfg(feature = "duckdb")]
type Writer<'a> = crate::monitoring::duck::Appender<'a>;
#[cfg(feature = "pgch")]
type Writer<'a> = crate::db::remote::Statement<'a>;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
type Writer<'a> = rusqlite::CachedStatement<'a>;

/// Where rows go.
#[derive(Clone, Copy)]
pub enum Target<'a> {
    /// Into the store, in the transaction that is open on the connection.
    Store(&'a Connection),
    /// Into memory, see `App::append`.
    #[cfg(not(feature = "pgch"))]
    Memory(&'a Rows),
}
impl<'a> From<&'a Connection> for Target<'a> {
    fn from(db: &'a Connection) -> Self {
        Self::Store(db)
    }
}
impl<'a> From<&'a Transaction<'_>> for Target<'a> {
    fn from(db: &'a Transaction<'_>) -> Self {
        Self::Store(db)
    }
}

/// Inserts many rows into one table. DuckDB appends them: a statement a row takes it a hundred times
/// as long.
pub struct Inserter<'a> {
    target: Target<'a>,
    table: &'static str,
    columns: Cow<'static, str>,
    writer: Option<Open<'a>>,
}
enum Open<'a> {
    Store(Writer<'a>),
    #[cfg(not(feature = "pgch"))]
    Memory(&'a Rows, usize),
}
impl<'a> Inserter<'a> {
    pub fn new(
        target: impl Into<Target<'a>>,
        table: &'static str,
        columns: impl Into<Cow<'static, str>>,
    ) -> Self {
        Self {
            target: target.into(),
            table,
            columns: columns.into(),
            writer: None,
        }
    }
    fn open(&self) -> Result<Open<'a>> {
        #[cfg(feature = "pgch")]
        let Target::Store(db) = self.target;
        #[cfg(not(feature = "pgch"))]
        let db = match self.target {
            Target::Store(db) => db,
            Target::Memory(rows) => {
                let table = rows.table(self.table, self.columns.clone());
                return Ok(Open::Memory(rows, table));
            }
        };
        let columns = self.columns.split(',').collect::<Vec<_>>();
        #[cfg(feature = "duckdb")]
        let writer = db.appender_with_columns(self.table, &columns);
        #[cfg(not(feature = "duckdb"))]
        let writer = db.prepare_cached(&format!(
            "INSERT INTO {}({}) VALUES({})",
            self.table,
            self.columns,
            vec!["?"; columns.len()].join(",")
        ));
        writer.map(Open::Store)
    }
    pub fn add(&mut self, row: &[&dyn ToSql]) -> Result<()> {
        if self.writer.is_none() {
            self.writer = Some(self.open()?);
        }
        match self.writer.as_mut().expect("it was just opened") {
            #[cfg(feature = "duckdb")]
            Open::Store(writer) => writer.append_row(row),
            #[cfg(not(feature = "duckdb"))]
            Open::Store(writer) => writer.execute(row).map(drop),
            #[cfg(not(feature = "pgch"))]
            Open::Memory(rows, table) => rows.add(*table, row),
        }
    }
    /// The same for values as an upload has them.
    pub fn add_fields(&mut self, row: &[Field]) -> Result<()> {
        self.add_values(None, row)
    }
    /// The same for a row that has `common` in its first columns, and `own` in those behind them.
    pub fn add_among(&mut self, common: &Common, own: &[Field]) -> Result<()> {
        self.add_values(Some(common), own)
    }
    fn add_values(&mut self, common: Option<&Common>, own: &[Field]) -> Result<()> {
        #[cfg(feature = "pgch")]
        {
            if self.writer.is_none() {
                self.writer = Some(self.open()?);
            }
            let Some(Open::Store(writer)) = &self.writer else {
                unreachable!("it was just opened");
            };
            writer.insert(common, own)
        }
        #[cfg(not(feature = "pgch"))]
        {
            let common = common.map(|common| &common.values[..]).unwrap_or_default();
            let row = common.iter().chain(own);
            let row: Vec<_> = row.map(|value| value as &dyn ToSql).collect();
            self.add(&row)
        }
    }
    /// Before the transaction commits: what is dropped instead may fail unseen.
    pub fn finish(self) -> Result<()> {
        #[cfg(feature = "duckdb")]
        if let Some(Open::Store(mut writer)) = self.writer {
            writer.flush()?;
        }
        Ok(())
    }
}

/// The rows one transaction inserts, by table.
pub struct Inserts<'a> {
    target: Target<'a>,
    tables: RefCell<Vec<Inserter<'a>>>,
}
impl<'a> Inserts<'a> {
    pub fn new(target: impl Into<Target<'a>>) -> Self {
        Self {
            target: target.into(),
            tables: RefCell::default(),
        }
    }
    /// The store, unless the rows are only kept for it.
    pub fn store(&self) -> Option<&'a Connection> {
        match self.target {
            Target::Store(db) => Some(db),
            #[cfg(not(feature = "pgch"))]
            Target::Memory(_) => None,
        }
    }
    pub fn add(&self, table: &'static str, columns: &str, row: &[&dyn ToSql]) -> Result<()> {
        self.with(table, columns, |rows| rows.add(row))
    }
    /// The same for values as an upload has them.
    pub fn add_fields(&self, table: &'static str, columns: &str, row: &[Field]) -> Result<()> {
        self.with(table, columns, |rows| rows.add_fields(row))
    }
    /// The same for a row that has `common` in its first columns, and `own` in those behind them.
    pub fn add_among(
        &self,
        table: &'static str,
        columns: &str,
        common: &Common,
        own: &[Field],
    ) -> Result<()> {
        self.with(table, columns, |rows| rows.add_among(common, own))
    }
    fn with(
        &self,
        table: &'static str,
        columns: &str,
        add: impl FnOnce(&mut Inserter<'a>) -> Result<()>,
    ) -> Result<()> {
        let mut tables = self.tables.borrow_mut();
        let known = tables
            .iter()
            .position(|t| t.table == table && t.columns == columns);
        let at = known.unwrap_or(tables.len());
        if known.is_none() {
            tables.push(Inserter::new(self.target, table, columns.to_owned()));
        }
        add(&mut tables[at])
    }
    /// Before the transaction commits, as an inserter's.
    pub fn finish(self) -> Result<()> {
        self.tables
            .into_inner()
            .into_iter()
            .try_for_each(Inserter::finish)
    }
}
