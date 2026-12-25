//! Inserting many rows, each store in its fastest way.

use std::{borrow::Cow, cell::RefCell};

use super::{Connection, Result, ToSql};

#[cfg(feature = "duckdb")]
type Writer<'a> = crate::monitoring::duck::Appender<'a>;
#[cfg(feature = "pgch")]
type Writer<'a> = crate::db::remote::Statement<'a>;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
type Writer<'a> = rusqlite::CachedStatement<'a>;

/// Inserts many rows into one table. DuckDB appends them: a statement a row takes it a hundred times
/// as long.
pub struct Inserter<'a> {
    db: &'a Connection,
    table: &'static str,
    columns: Cow<'static, str>,
    writer: Option<Writer<'a>>,
}
impl<'a> Inserter<'a> {
    pub fn new(
        db: &'a Connection,
        table: &'static str,
        columns: impl Into<Cow<'static, str>>,
    ) -> Self {
        Self {
            db,
            table,
            columns: columns.into(),
            writer: None,
        }
    }
    fn open(&self) -> Result<Writer<'a>> {
        let columns = self.columns.split(',').collect::<Vec<_>>();
        #[cfg(feature = "duckdb")]
        return self.db.appender_with_columns(self.table, &columns);
        #[cfg(not(feature = "duckdb"))]
        self.db.prepare_cached(&format!(
            "INSERT INTO {}({}) VALUES({})",
            self.table,
            self.columns,
            vec!["?"; columns.len()].join(",")
        ))
    }
    pub fn add(&mut self, row: &[&dyn ToSql]) -> Result<()> {
        if self.writer.is_none() {
            self.writer = Some(self.open()?);
        }
        let writer = self.writer.as_mut().expect("it was just opened");
        #[cfg(feature = "duckdb")]
        return writer.append_row(row);
        #[cfg(not(feature = "duckdb"))]
        writer.execute(row).map(drop)
    }
    /// Before the transaction commits: what is dropped instead may fail unseen.
    pub fn finish(self) -> Result<()> {
        #[cfg(feature = "duckdb")]
        if let Some(mut writer) = self.writer {
            writer.flush()?;
        }
        Ok(())
    }
}

/// The rows one transaction inserts, by table.
pub struct Inserts<'a> {
    pub db: &'a Connection,
    tables: RefCell<Vec<Inserter<'a>>>,
}
impl<'a> Inserts<'a> {
    pub fn new(db: &'a Connection) -> Self {
        Self {
            db,
            tables: RefCell::default(),
        }
    }
    pub fn add(&self, table: &'static str, columns: &str, row: &[&dyn ToSql]) -> Result<()> {
        let mut tables = self.tables.borrow_mut();
        let known = tables
            .iter()
            .position(|t| t.table == table && t.columns == columns);
        let at = known.unwrap_or(tables.len());
        if known.is_none() {
            tables.push(Inserter::new(self.db, table, columns.to_owned()));
        }
        tables[at].add(row)
    }
    /// A span: `columns` and `row` hold what follows its project and trace.
    pub fn span(
        &self,
        project: &str,
        trace: &str,
        columns: &str,
        row: &[&dyn ToSql],
    ) -> Result<()> {
        let mut all: Vec<&dyn ToSql> = vec![&project, &trace];
        all.extend_from_slice(row);
        if cfg!(feature = "duckdb") {
            let key = format!("{project}:{trace}");
            all.push(&key);
            let columns = format!("project_id,trace_id,{columns},trace_key");
            return self.add("spans_v2", &columns, &all);
        }
        self.add("spans_v2", &format!("project_id,trace_id,{columns}"), &all)
    }
    /// Before the transaction commits, as an inserter's.
    pub fn finish(self) -> Result<()> {
        self.tables
            .into_inner()
            .into_iter()
            .try_for_each(Inserter::finish)
    }
}
