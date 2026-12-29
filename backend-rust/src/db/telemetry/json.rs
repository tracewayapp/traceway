//! JSON of a row that an answer only passes on.

#[cfg(feature = "duckdb")]
use duckdb::types::{FromSql, FromSqlError, FromSqlResult, ValueRef};
#[cfg(not(feature = "duckdb"))]
use rusqlite::types::{FromSql, FromSqlError, FromSqlResult, ValueRef};
use serde_json::{
    Value,
    value::{RawValue, to_raw_value},
};

pub struct Stored(pub Box<RawValue>);

impl FromSql for Stored {
    fn column_result(value: ValueRef<'_>) -> FromSqlResult<Self> {
        let text = match value {
            ValueRef::Null => "null",
            _ => value.as_str()?,
        };
        // Each store escapes other characters, and an answer only those that it has to.
        let json = if text.contains('\\') {
            serde_json::from_str::<Value>(text).and_then(|value| to_raw_value(&value))
        } else {
            RawValue::from_string(text.into())
        };
        json.map(Self)
            .map_err(|error| FromSqlError::Other(error.into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_is_passed_on_with_the_fewest_escapes() {
        let read = |text: &str| Stored::column_result(ValueRef::Text(text.as_bytes()));
        for (stored, shown) in [
            (r#"{"b":"1","a":"é"}"#, r#"{"b":"1","a":"é"}"#),
            (r#"{"a":"\u003c\/\"\n"}"#, r#"{"a":"</\"\n"}"#),
            ("[1,null]", "[1,null]"),
        ] {
            assert_eq!(read(stored).unwrap().0.get(), shown);
        }
        assert!(read("{").is_err());
        let missing = Stored::column_result(ValueRef::Null).unwrap();
        assert_eq!(missing.0.get(), "null");
    }
}
