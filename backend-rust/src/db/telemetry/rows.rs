//! The rows of an upload in memory, to be stored with those of others.

use std::{borrow::Cow, cell::RefCell, ops::Range};

#[cfg(feature = "duckdb")]
use duckdb::types::{ToSqlOutput, Value, ValueRef};
#[cfg(not(feature = "duckdb"))]
use rusqlite::types::{ToSqlOutput, Value, ValueRef};

use super::{Connection, Error, Inserter, Result, ToSql, sorted_by};

/// By how many columns rows are sorted.
pub const KEYS: usize = 3;

/// Rows by table, without a connection: they are made while the store is busy with others.
#[derive(Default)]
pub struct Rows(RefCell<Vec<Table>>);

struct Table {
    name: &'static str,
    columns: Cow<'static, str>,
    width: usize,
    cells: Vec<Cell>,
    /// The texts and bytes of all cells.
    bytes: Vec<u8>,
}

#[derive(Clone)]
enum Cell {
    Null,
    Integer(i64),
    /// Only DuckDB has a type for it.
    #[cfg(feature = "duckdb")]
    Unsigned(u64),
    Real(f64),
    Text(Range<usize>),
    Blob(Range<usize>),
}

impl Rows {
    /// Where the rows of a table are kept.
    pub fn table(&self, name: &'static str, columns: Cow<'static, str>) -> usize {
        let mut tables = self.0.borrow_mut();
        let is_it = |table: &Table| table.name == name && table.columns == columns;
        tables.iter().position(is_it).unwrap_or_else(|| {
            tables.push(Table {
                name,
                width: columns.split(',').count(),
                columns,
                cells: vec![],
                bytes: vec![],
            });
            tables.len() - 1
        })
    }

    pub fn add(&self, table: usize, row: &[&dyn ToSql]) -> Result<()> {
        let table = &mut self.0.borrow_mut()[table];
        if row.len() != table.width {
            return Err(Error::InvalidParameterCount(row.len(), table.width));
        }
        table.cells.reserve(row.len());
        for value in row {
            let cell = table.cell(&value.to_sql()?)?;
            table.cells.push(cell);
        }
        Ok(())
    }

    /// How many there are.
    pub fn count(&self) -> usize {
        let tables = self.0.borrow();
        tables.iter().map(|t| t.cells.len() / t.width).sum()
    }

    /// Inserts the rows of several uploads in the transaction that is open on `db`, in the order the
    /// store takes them fastest.
    pub fn store(uploads: &[Self], db: &Connection) -> Result<()> {
        let uploads: Vec<_> = uploads.iter().map(|rows| rows.0.borrow()).collect();
        let mut tables: Vec<&Table> = uploads.iter().flat_map(|rows| rows.iter()).collect();
        tables.sort_by_key(|table| (table.name, &table.columns));
        for same in tables.chunk_by(|a, b| (a.name, &a.columns) == (b.name, &b.columns)) {
            let mut rows = Inserter::new(db, same[0].name, same[0].columns.clone());
            match same[0].positions(sorted_by(same[0].name)) {
                Some(keys) => {
                    let mut ordered: Vec<_> = same.iter().flat_map(|table| table.rows()).collect();
                    ordered.sort_by_cached_key(|row| keys.each_ref().map(|key| row.bytes(*key)));
                    ordered.iter().try_for_each(|row| row.insert(&mut rows))?;
                }
                None => {
                    let mut unordered = same.iter().flat_map(|table| table.rows());
                    unordered.try_for_each(|row| row.insert(&mut rows))?;
                }
            }
            rows.finish()?;
        }
        Ok(())
    }
}

/// One row of a table.
struct Row<'a> {
    table: &'a Table,
    cells: &'a [Cell],
}

impl<'a> Row<'a> {
    /// The bytes of the text in a column.
    fn bytes(&self, column: usize) -> &'a [u8] {
        match &self.cells[column] {
            Cell::Text(place) | Cell::Blob(place) => &self.table.bytes[place.clone()],
            _ => &[],
        }
    }

    fn insert(&self, rows: &mut Inserter) -> Result<()> {
        let values: Vec<_> = self
            .cells
            .iter()
            .map(|cell| self.table.value(cell))
            .collect();
        let values: Vec<_> = values.iter().map(|value| value as &dyn ToSql).collect();
        rows.add(&values)
    }
}

impl Table {
    fn rows(&self) -> impl Iterator<Item = Row<'_>> {
        let rows = self.cells.chunks_exact(self.width);
        rows.map(|cells| Row { table: self, cells })
    }

    /// Where the columns called `names` are.
    fn positions(&self, names: Option<[&str; KEYS]>) -> Option<[usize; KEYS]> {
        let mut positions = [0; KEYS];
        for (position, name) in positions.iter_mut().zip(names?) {
            *position = self.columns.split(',').position(|column| column == name)?;
        }
        Some(positions)
    }

    fn cell(&mut self, value: &ToSqlOutput) -> Result<Cell> {
        let value = match value {
            ToSqlOutput::Borrowed(value) => *value,
            ToSqlOutput::Owned(value) => reference(value),
            _ => return Err(unsupported()),
        };
        Ok(match value {
            ValueRef::Null => Cell::Null,
            ValueRef::Text(text) => Cell::Text(self.keep(text)),
            ValueRef::Blob(bytes) => Cell::Blob(self.keep(bytes)),
            #[cfg(not(feature = "duckdb"))]
            ValueRef::Integer(number) => Cell::Integer(number),
            #[cfg(not(feature = "duckdb"))]
            ValueRef::Real(number) => Cell::Real(number),
            #[cfg(feature = "duckdb")]
            ValueRef::Double(number) => Cell::Real(number),
            #[cfg(feature = "duckdb")]
            ValueRef::Float(number) => Cell::Real(number.into()),
            #[cfg(feature = "duckdb")]
            ValueRef::UBigInt(number) => Cell::Unsigned(number),
            #[cfg(feature = "duckdb")]
            number => Cell::Integer(integer(number).ok_or_else(unsupported)?),
        })
    }

    fn keep(&mut self, bytes: &[u8]) -> Range<usize> {
        let start = self.bytes.len();
        self.bytes.extend_from_slice(bytes);
        start..self.bytes.len()
    }

    fn value(&self, cell: &Cell) -> ToSqlOutput<'_> {
        ToSqlOutput::Borrowed(match cell {
            Cell::Null => ValueRef::Null,
            Cell::Text(place) => ValueRef::Text(&self.bytes[place.clone()]),
            Cell::Blob(place) => ValueRef::Blob(&self.bytes[place.clone()]),
            #[cfg(not(feature = "duckdb"))]
            Cell::Integer(number) => ValueRef::Integer(*number),
            #[cfg(not(feature = "duckdb"))]
            Cell::Real(number) => ValueRef::Real(*number),
            #[cfg(feature = "duckdb")]
            Cell::Integer(number) => ValueRef::BigInt(*number),
            #[cfg(feature = "duckdb")]
            Cell::Unsigned(number) => ValueRef::UBigInt(*number),
            #[cfg(feature = "duckdb")]
            Cell::Real(number) => ValueRef::Double(*number),
        })
    }
}

fn reference(value: &Value) -> ValueRef<'_> {
    value.into()
}

#[cfg(feature = "duckdb")]
fn integer(value: ValueRef) -> Option<i64> {
    Some(match value {
        ValueRef::Boolean(flag) => flag.into(),
        ValueRef::TinyInt(number) => number.into(),
        ValueRef::SmallInt(number) => number.into(),
        ValueRef::Int(number) => number.into(),
        ValueRef::BigInt(number) => number,
        ValueRef::UTinyInt(number) => number.into(),
        ValueRef::USmallInt(number) => number.into(),
        ValueRef::UInt(number) => number.into(),
        _ => return None,
    })
}

fn unsupported() -> Error {
    Error::ToSqlConversionFailure("a value of a type that no table has".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::telemetry::{self, Target, params};

    fn upload(rows: &[(&str, i64, Option<f64>)]) -> Rows {
        let upload = Rows::default();
        let mut inserter = Inserter::new(Target::Memory(&upload), "together", "name,number,share");
        for (name, number, share) in rows {
            inserter.add(params![name, number, share]).unwrap();
        }
        inserter.finish().unwrap();
        upload
    }

    #[test]
    fn uploads_are_stored_together_as_they_came() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("traceway.db");
        let db = telemetry::open(path.to_str().unwrap()).unwrap();
        db.execute_batch("CREATE TABLE together(name VARCHAR, number BIGINT, share DOUBLE)")
            .unwrap();
        let uploads = [
            upload(&[("a", 1, Some(0.5)), ("", i64::MIN, None)]),
            upload(&[]),
            upload(&[("é\0b", i64::MAX, Some(-1.))]),
        ];
        assert_eq!(uploads.iter().map(Rows::count).sum::<usize>(), 3);
        Rows::store(&uploads, &db).unwrap();
        let mut statement = db
            .prepare("SELECT name,number,share FROM together ORDER BY number")
            .unwrap();
        let stored: Vec<(String, i64, Option<f64>)> = statement
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))
            .unwrap()
            .collect::<telemetry::Result<_>>()
            .unwrap();
        let expected = [
            ("", i64::MIN, None),
            ("a", 1, Some(0.5)),
            ("é\0b", i64::MAX, Some(-1.)),
        ];
        assert_eq!(
            stored,
            expected.map(|(name, number, share)| (name.to_owned(), number, share))
        );
    }

    #[test]
    #[cfg(not(feature = "duckdb"))]
    fn rows_are_stored_in_the_order_of_the_indexes() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("traceway.db");
        let db = telemetry::open(path.to_str().unwrap()).unwrap();
        let uploads = [["b", "2", "a", "9"], ["a", "3", "b", "1"]].map(|points| {
            let upload = Rows::default();
            let columns = "project_id,name,value,tags,recorded_at";
            let mut rows = Inserter::new(Target::Memory(&upload), "metric_points", columns);
            for point in points.chunks(2) {
                rows.add(params!["p", point[0], 1, "{}", point[1]]).unwrap();
            }
            rows.finish().unwrap();
            upload
        });
        Rows::store(&uploads, &db).unwrap();
        let mut statement = db
            .prepare("SELECT name||recorded_at FROM metric_points ORDER BY rowid")
            .unwrap();
        let stored = statement.query_map([], |row| row.get(0)).unwrap();
        let stored: Vec<String> = stored.collect::<telemetry::Result<_>>().unwrap();
        assert_eq!(stored, ["a3", "a9", "b1", "b2"]);
    }

    #[test]
    fn a_row_has_as_many_values_as_its_table() {
        let rows = Rows::default();
        let table = rows.table("together", "name,number".into());
        assert!(rows.add(table, params!["a"]).is_err());
        assert_eq!(rows.count(), 0);
    }
}
