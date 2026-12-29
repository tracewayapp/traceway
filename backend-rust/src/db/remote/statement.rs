//! Statements with their arguments and rows, for either database.

use std::{cell, ops::Range, sync::Arc, vec};

use rusqlite::{
    Error, Result, ToSql,
    types::{FromSql, ToSqlOutput, Value, ValueRef},
};

use super::{Connection, clickhouse, failure};
use crate::db::telemetry::{Common, Field};

pub struct Statement<'a> {
    db: &'a Connection,
    sql: String,
}

impl<'a> Statement<'a> {
    pub fn new(db: &'a Connection, sql: &str) -> Self {
        Self {
            db,
            sql: sql.into(),
        }
    }

    pub fn execute(&mut self, args: impl Bind) -> Result<usize> {
        self.db.execute(&self.sql, args)
    }

    /// Inserts a row that has `common` in its first columns.
    pub fn insert(&self, common: Option<&Common>, own: &[Field]) -> Result<()> {
        self.db.insert(&self.sql, common, own)
    }

    pub fn query(&mut self, args: impl Bind) -> Result<Rows> {
        let args = args.values()?;
        let source = match self.db {
            Connection::Pg(db) => Source::Pg(db.query(&self.sql, args)?.into_iter(), None),
            Connection::Ch(db) => Source::Ch(Box::new(db.read(&self.sql, args)?)),
        };
        Ok(Rows(source))
    }

    pub fn exists(&mut self, args: impl Bind) -> Result<bool> {
        let mut rows = self.query(args)?;
        let exists = rows.next()?.is_some();
        rows.end();
        Ok(exists)
    }

    pub fn query_row<T>(
        &mut self,
        args: impl Bind,
        read: impl FnOnce(&Row) -> Result<T>,
    ) -> Result<T> {
        let mut rows = self.query(args)?;
        let value = read(rows.next()?.ok_or(Error::QueryReturnedNoRows)?);
        rows.end();
        value
    }

    pub fn query_map<T>(
        &mut self,
        args: impl Bind,
        mut read: impl FnMut(&Row) -> Result<T>,
    ) -> Result<impl Iterator<Item = Result<T>>> {
        let mut rows = Some(self.query(args)?);
        Ok(std::iter::from_fn(move || {
            let error = match rows.as_mut()?.next().transpose()? {
                Ok(row) => return Some(read(row)),
                Err(error) => error,
            };
            // A broken result ends here: its caller must not take what came for all of it.
            rows = None;
            Some(Err(error))
        }))
    }
}

pub struct Rows(Source);

enum Source {
    Pg(vec::IntoIter<Row>, Option<Row>),
    Ch(Box<clickhouse::Stream>),
}

impl Rows {
    pub fn next(&mut self) -> Result<Option<&Row>> {
        match &mut self.0 {
            Source::Pg(rows, current) => {
                *current = rows.next();
                Ok(current.as_ref())
            }
            Source::Ch(rows) => rows.next(),
        }
    }

    /// Reads the end of a result whose last row was probably read: a connection to ClickHouse can only
    /// be used again after that. Whatever else is there is of no interest.
    fn end(mut self) {
        if let Source::Ch(rows) = &mut self.0 {
            let _ = rows.next();
        }
    }
}

#[derive(Clone, Default)]
pub struct Row {
    names: Arc<Vec<String>>,
    /// Where the column is that will probably be asked for next: rows are mostly read in order.
    next: cell::Cell<usize>,
    pub cells: Vec<Cell>,
    /// The texts and bytes of all cells.
    pub bytes: Vec<u8>,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Cell {
    Null,
    Integer(i64),
    Real(f64),
    Text(Range<usize>),
    Blob(Range<usize>),
}

impl Row {
    /// A row of these columns, without cells so far.
    pub fn new(mut names: Vec<String>) -> Self {
        // Of several columns with one name the first counts.
        for at in 1..names.len() {
            if names[..at].contains(&names[at]) {
                names[at].clear();
            }
        }
        Self {
            names: names.into(),
            ..Self::default()
        }
    }

    pub fn clear(&mut self) {
        self.next.set(0);
        self.cells.clear();
        self.bytes.clear();
    }

    pub fn push(&mut self, value: ValueRef) {
        let mut keep = |bytes: &[u8]| {
            let start = self.bytes.len();
            self.bytes.extend_from_slice(bytes);
            start..self.bytes.len()
        };
        self.cells.push(match value {
            ValueRef::Null => Cell::Null,
            ValueRef::Integer(number) => Cell::Integer(number),
            ValueRef::Real(number) => Cell::Real(number),
            ValueRef::Text(text) => Cell::Text(keep(text)),
            ValueRef::Blob(bytes) => Cell::Blob(keep(bytes)),
        });
    }

    pub fn get<I: Index, T: FromSql>(&self, index: I) -> Result<T> {
        let index = index.resolve(self)?;
        let value = self.value(index).ok_or(Error::InvalidColumnIndex(index))?;
        T::column_result(value)
            .map_err(|e| Error::FromSqlConversionFailure(index, value.data_type(), Box::new(e)))
    }

    pub fn get_ref(&self, column: &str) -> Result<ValueRef<'_>> {
        let index = column.resolve(self)?;
        self.value(index).ok_or(Error::InvalidColumnIndex(index))
    }

    pub fn value(&self, index: usize) -> Option<ValueRef<'_>> {
        Some(match self.cells.get(index)? {
            Cell::Null => ValueRef::Null,
            Cell::Integer(number) => ValueRef::Integer(*number),
            Cell::Real(number) => ValueRef::Real(*number),
            Cell::Text(place) => ValueRef::Text(&self.bytes[place.clone()]),
            Cell::Blob(place) => ValueRef::Blob(&self.bytes[place.clone()]),
        })
    }
}

/// A column of a row, by its position or name.
pub trait Index {
    fn resolve(self, row: &Row) -> Result<usize>;
}

impl Index for usize {
    fn resolve(self, _: &Row) -> Result<usize> {
        Ok(self)
    }
}

impl Index for &str {
    fn resolve(self, row: &Row) -> Result<usize> {
        let is_it = |at: &usize| row.names[*at] == self;
        let mut places = (row.next.get()..row.names.len()).chain(0..row.names.len());
        let found = places.find(is_it);
        let found = found.ok_or_else(|| Error::InvalidColumnName(self.into()))?;
        row.next.set(found + 1);
        Ok(found)
    }
}

/// The arguments of a statement.
pub trait Bind: Sized {
    /// Hands them to `run` without a copy of what is borrowed.
    fn with<T>(self, run: impl FnOnce(Vec<ToSqlOutput>) -> Result<T>) -> Result<T>;

    fn values(self) -> Result<Vec<Value>> {
        self.with(|args| args.into_iter().map(owned).collect())
    }
}

impl Bind for &[&dyn ToSql] {
    fn with<T>(self, run: impl FnOnce(Vec<ToSqlOutput>) -> Result<T>) -> Result<T> {
        run(self.iter().map(|arg| arg.to_sql()).collect::<Result<_>>()?)
    }
}

impl Bind for Result<Vec<Value>> {
    fn with<T>(self, run: impl FnOnce(Vec<ToSqlOutput>) -> Result<T>) -> Result<T> {
        run(self?.into_iter().map(ToSqlOutput::Owned).collect())
    }
}

// Written out because `[]` has to mean one type: no single implementation covers every length.
impl Bind for [&dyn ToSql; 0] {
    fn with<T>(self, run: impl FnOnce(Vec<ToSqlOutput>) -> Result<T>) -> Result<T> {
        run(vec![])
    }
}

macro_rules! bind_arrays {
    ($($length:literal),*) => {
        $(impl<T: ToSql> Bind for [T; $length] {
            fn with<R>(self, run: impl FnOnce(Vec<ToSqlOutput>) -> Result<R>) -> Result<R> {
                run(self.iter().map(ToSql::to_sql).collect::<Result<_>>()?)
            }
        })*
    };
}
bind_arrays!(1, 2, 3, 4, 5, 6, 7, 8);

pub fn params_from_iter<I: IntoIterator>(values: I) -> Result<Vec<Value>>
where
    I::Item: ToSql,
{
    let values = values.into_iter();
    values.map(|value| owned(value.to_sql()?)).collect()
}

pub fn owned(arg: ToSqlOutput) -> Result<Value> {
    match arg {
        ToSqlOutput::Owned(value) => Ok(value),
        ToSqlOutput::Borrowed(value) => Ok(value.into()),
        _ => Err(failure("unsupported parameter")),
    }
}

pub fn borrowed<'a>(arg: &'a ToSqlOutput) -> Result<ValueRef<'a>> {
    match arg {
        ToSqlOutput::Owned(value) => Ok(value.into()),
        ToSqlOutput::Borrowed(value) => Ok(*value),
        _ => Err(failure("unsupported parameter")),
    }
}
