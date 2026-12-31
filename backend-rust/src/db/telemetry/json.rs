//! What an answer only passes on of a row, borrowed from it.

use std::borrow::Cow;

#[cfg(feature = "duckdb")]
use duckdb::types::{Type, ValueRef};
#[cfg(not(feature = "duckdb"))]
use rusqlite::types::{Type, ValueRef};
use serde_json::{
    Value,
    value::{RawValue, to_raw_value},
};

use super::{Error, Result, Row};

pub fn text<'a>(row: &'a Row, column: &str) -> Result<&'a str> {
    row.get_ref(column)?.as_str().map_err(invalid)
}

pub fn json<'a>(row: &'a Row, column: &str) -> Result<Cow<'a, RawValue>> {
    match row.get_ref(column)? {
        ValueRef::Null => Ok(Cow::Borrowed(RawValue::NULL)),
        value => value.as_str().map_err(invalid).and_then(with_few_escapes),
    }
}

/// Each store escapes other characters, and an answer only those that it has to.
fn with_few_escapes(json: &str) -> Result<Cow<'_, RawValue>> {
    let json = if json.contains('\\') {
        serde_json::from_str::<Value>(json)
            .and_then(|value| to_raw_value(&value))
            .map(Cow::Owned)
    } else {
        serde_json::from_str(json).map(Cow::Borrowed)
    };
    json.map_err(invalid)
}

fn invalid(error: impl std::error::Error + Send + Sync + 'static) -> Error {
    Error::FromSqlConversionFailure(0, Type::Text, Box::new(error))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_is_passed_on_with_the_fewest_escapes() {
        for (stored, shown) in [
            (r#"{"b":"1","a":"é"}"#, r#"{"b":"1","a":"é"}"#),
            (r#"{"a":"\u003c\/\"\n"}"#, r#"{"a":"</\"\n"}"#),
            ("[1,null]", "[1,null]"),
        ] {
            assert_eq!(with_few_escapes(stored).unwrap().get(), shown);
        }
        assert!(with_few_escapes("{").is_err());
    }
}
