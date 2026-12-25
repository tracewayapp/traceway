//! Values as PostgreSQL writes them in a text.

use std::{ffi::CString, str::FromStr, sync::Arc};

use libpq::PQResult;
use rusqlite::{Result, types::Value};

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
    let names: Arc<Vec<String>> = Arc::new(names);
    (0..result.ntuples())
        .map(|row| {
            let values = columns.clone().map(|column| {
                result
                    .value(row, column)
                    .map_or(Ok(Value::Null), |raw| value(result.field_type(column), raw))
            });
            Ok(Row::new(names.clone(), values.collect::<Result<_>>()?))
        })
        .collect()
}

fn value(kind: u32, raw: &[u8]) -> Result<Value> {
    Ok(match kind {
        types::BOOL => Value::Integer((raw == b"t").into()),
        types::INT2 | types::INT4 | types::INT8 => Value::Integer(parse(raw)?),
        types::FLOAT4 | types::FLOAT8 | types::NUMERIC => Value::Real(parse(raw)?),
        types::TIMESTAMP | types::TIMESTAMPTZ => {
            // The session's time zone is UTC.
            let time = text(raw)?.trim_end_matches("+00");
            Value::Text(crate::time::display_date(time.into()))
        }
        _ => Value::Text(text(raw)?.into()),
    })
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
        assert_eq!(value(types::BOOL, b"t").unwrap(), Value::Integer(1));
        assert_eq!(value(types::BOOL, b"f").unwrap(), Value::Integer(0));
        assert_eq!(value(types::INT8, b"-7").unwrap(), Value::Integer(-7));
        assert_eq!(value(types::NUMERIC, b"0.25").unwrap(), Value::Real(0.25));
        assert_eq!(value(25, b"7").unwrap(), Value::Text("7".into()));
        assert!(value(types::INT4, b"x").is_err());
    }

    #[test]
    fn arguments_are_texts() {
        let args = arguments(vec![Value::Null, Value::Blob(vec![1, 255])]).unwrap();
        assert_eq!(args, [None, Some(c"\\x01ff".into())]);
        assert!(arguments(vec![Value::Text("a\0b".into())]).is_err());
    }
}
