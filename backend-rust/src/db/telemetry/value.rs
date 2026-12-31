//! Values whose type is only known once a row was read.

#[cfg(feature = "duckdb")]
use duckdb::types::Value;
#[cfg(not(feature = "duckdb"))]
use rusqlite::types::Value;

pub type Sql = Value;

pub fn text(text: impl Into<String>) -> Sql {
    Sql::Text(text.into())
}

pub fn integer(number: i64) -> Sql {
    #[cfg(feature = "duckdb")]
    return Sql::BigInt(number);
    #[cfg(not(feature = "duckdb"))]
    Sql::Integer(number)
}

pub fn as_integer(value: &Sql) -> Option<i64> {
    match value {
        #[cfg(feature = "duckdb")]
        Sql::BigInt(number) => Some(*number),
        #[cfg(not(feature = "duckdb"))]
        Sql::Integer(number) => Some(*number),
        _ => None,
    }
}

pub fn real(number: f64) -> Sql {
    #[cfg(feature = "duckdb")]
    return Sql::Double(number);
    #[cfg(not(feature = "duckdb"))]
    Sql::Real(number)
}
