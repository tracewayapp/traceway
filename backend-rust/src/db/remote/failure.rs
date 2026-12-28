//! What PostgreSQL and ClickHouse say when they fail, as the error `rusqlite` has for a failure outside
//! SQLite.

use std::fmt;

use rusqlite::Error;

#[derive(Debug, Default)]
pub struct Failure {
    pub message: String,
    /// Whether the same statement may succeed later.
    pub is_transient: bool,
    /// Whether the read was ended for what it cost.
    pub is_over_limit: bool,
    /// Whether it was found before anything was sent.
    pub is_unsent: bool,
}

impl Failure {
    pub fn of(error: &Error) -> Option<&Self> {
        match error {
            Error::ToSqlConversionFailure(failure) => failure.downcast_ref(),
            _ => None,
        }
    }
}

impl fmt::Display for Failure {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for Failure {}

impl From<Failure> for Error {
    fn from(failure: Failure) -> Self {
        Self::ToSqlConversionFailure(failure.into())
    }
}

/// A failure that no retry helps.
pub fn failure(error: impl fmt::Display) -> Error {
    let message = error.to_string();
    Failure {
        message,
        ..Failure::default()
    }
    .into()
}
