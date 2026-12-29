//! Values as PostgreSQL writes them in a text.

use std::{ffi::CString, str::FromStr};

use libpq::PQResult;
use rusqlite::{
    Result,
    types::{Value, ValueRef},
};

use crate::db::remote::{failure, statement::Row};

/// Types of columns, by their object id in the server's catalog.
mod types {
    pub const BOOL: u32 = 16;
    pub const INT8: u32 = 20;
    pub const INT2: u32 = 21;
    pub const INT4: u32 = 23;
    pub const FLOAT4: u32 = 700;
    pub const FLOAT8: u32 = 701;
    pub const TIMESTAMP: u32 = 1114;
    pub const TIMESTAMPTZ: u32 = 1184;
    pub const NUMERIC: u32 = 1700;
}

pub fn arguments(args: Vec<Value>) -> Result<Vec<Option<CString>>> {
    args.into_iter()
        .map(|arg| {
            let text = match arg {
                Value::Null => return Ok(None),
                Value::Text(text) => text,
                Value::Integer(number) => number.to_string(),
                Value::Real(number) => number.to_string(),
                Value::Blob(bytes) => format!("\\x{}", hex::encode(bytes)),
            };
            CString::new(text).map(Some).map_err(failure)
        })
        .collect()
}

pub fn rows(result: &PQResult) -> Result<Vec<Row>> {
    let columns = 0..result.nfields();
    let names = columns
        .clone()
        .map(|column| result.field_name(column).ok().flatten().unwrap_or_default())
        .collect();
    let empty = Row::new(names);
    (0..result.ntuples())
        .map(|at| {
            let mut row = empty.clone();
            for column in columns.clone() {
                match result.value(at, column) {
                    Some(raw) => push(&mut row, result.field_type(column), raw)?,
                    None => row.push(ValueRef::Null),
                }
            }
            Ok(row)
        })
        .collect()
}

fn push(row: &mut Row, kind: u32, raw: &[u8]) -> Result<()> {
    let time;
    row.push(match kind {
        types::BOOL => ValueRef::Integer((raw == b"t").into()),
        types::INT2 | types::INT4 | types::INT8 => ValueRef::Integer(parse(raw)?),
        types::FLOAT4 | types::FLOAT8 | types::NUMERIC => ValueRef::Real(parse(raw)?),
        types::TIMESTAMP | types::TIMESTAMPTZ => {
            // The session's time zone is UTC.
            time = crate::time::display_date(text(raw)?.trim_end_matches("+00").into());
            ValueRef::Text(time.as_bytes())
        }
        _ => ValueRef::Text(text(raw)?.as_bytes()),
    });
    Ok(())
}

fn text(raw: &[u8]) -> Result<&str> {
    std::str::from_utf8(raw).map_err(failure)
}

pub fn parse<T: FromStr<Err: std::fmt::Display>>(raw: &[u8]) -> Result<T> {
    text(raw)?.parse().map_err(failure)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn values_have_the_type_of_their_column() {
        let mut row = Row::default();
        for (kind, raw, value) in [
            (types::BOOL, "t", ValueRef::Integer(1)),
            (types::BOOL, "f", ValueRef::Integer(0)),
            (types::INT8, "-7", ValueRef::Integer(-7)),
            (types::NUMERIC, "0.25", ValueRef::Real(0.25)),
            (25, "7", ValueRef::Text(b"7")),
            (
                types::TIMESTAMPTZ,
                "2026-01-02 03:04:05.6+00",
                ValueRef::Text(b"2026-01-02T03:04:05.6Z"),
            ),
        ] {
            push(&mut row, kind, raw.as_bytes()).unwrap();
            assert_eq!(row.value(row.cells.len() - 1), Some(value));
        }
        assert!(push(&mut row, types::INT4, b"x").is_err());
    }

    #[test]
    fn arguments_are_texts() {
        let args = arguments(vec![Value::Null, Value::Blob(vec![1, 255])]).unwrap();
        assert_eq!(args, [None, Some(c"\\x01ff".into())]);
        assert!(arguments(vec![Value::Text("a\0b".into())]).is_err());
    }
}
