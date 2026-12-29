//! Statements with their arguments and rows, for either database.

use std::{sync::Arc, vec};

use rusqlite::{
    Error, Result, ToSql,
    types::{FromSql, ToSqlOutput, Value, ValueRef},
};

use super::{Connection, clickhouse, failure};
use crate::db::telemetry::Field;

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

    pub fn insert(&self, row: &[Field]) -> Result<()> {
        self.db.insert(&self.sql, row)
    }

    pub fn query(&mut self, args: impl Bind) -> Result<Rows> {
        let args = args.values()?;
        let source = match self.db {
            Connection::Pg(db) => Source::Pg(db.query(&self.sql, args)?.into_iter()),
            Connection::Ch(db) => Source::Ch(Box::new(db.read(&self.sql, args)?)),
        };
        Ok(Rows {
            source,
            current: None,
        })
    }

    pub fn exists(&mut self, args: impl Bind) -> Result<bool> {
        Ok(self.query(args)?.next()?.is_some())
    }

    pub fn query_row<T>(
        &mut self,
        args: impl Bind,
        read: impl FnOnce(&Row) -> Result<T>,
    ) -> Result<T> {
        let mut rows = self.query(args)?;
        read(rows.next()?.ok_or(Error::QueryReturnedNoRows)?)
    }

    pub fn query_map<T>(
        &mut self,
        args: impl Bind,
        mut read: impl FnMut(&Row) -> Result<T>,
    ) -> Result<impl Iterator<Item = Result<T>>> {
        let mut source = Some(self.query(args)?.source);
        Ok(std::iter::from_fn(move || {
            match source.as_mut()?.next().transpose()? {
                Ok(row) => Some(read(&row)),
                Err(e) => {
                    // A broken result ends here: its caller must not take what came for all of it.
                    source = None;
                    Some(Err(e))
                }
            }
        }))
    }
}

pub struct Rows {
    source: Source,
    current: Option<Row>,
}

impl Rows {
    pub fn next(&mut self) -> Result<Option<&Row>> {
        self.current = self.source.next()?;
        Ok(self.current.as_ref())
    }
}

enum Source {
    Pg(vec::IntoIter<Row>),
    Ch(Box<clickhouse::Stream>),
}

impl Source {
    fn next(&mut self) -> Result<Option<Row>> {
        match self {
            Self::Pg(rows) => Ok(rows.next()),
            Self::Ch(rows) => rows.next(),
        }
    }
}

pub struct Row {
    names: Arc<Vec<String>>,
    values: Vec<Value>,
}

impl Row {
    pub fn new(names: Arc<Vec<String>>, values: Vec<Value>) -> Self {
        Self { names, values }
    }

    pub fn get<I: Index, T: FromSql>(&self, index: I) -> Result<T> {
        let index = index.resolve(&self.names)?;
        let value = self
            .values
            .get(index)
            .ok_or(Error::InvalidColumnIndex(index))?;
        T::column_result(ValueRef::from(value))
            .map_err(|e| Error::FromSqlConversionFailure(index, value.data_type(), Box::new(e)))
    }
}

/// A column of a row, by its position or name.
pub trait Index {
    fn resolve(self, names: &[String]) -> Result<usize>;
}

impl Index for usize {
    fn resolve(self, _: &[String]) -> Result<usize> {
        Ok(self)
    }
}

impl Index for &str {
    fn resolve(self, names: &[String]) -> Result<usize> {
        names
            .iter()
            .position(|name| name == self)
            .ok_or_else(|| Error::InvalidColumnName(self.into()))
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
