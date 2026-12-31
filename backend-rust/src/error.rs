//! The one error type handlers return, and how it is answered.

use std::{fmt, sync::Arc, time::Instant};

use axum::{
    Json,
    http::{HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use serde_json::{Value, json};

use crate::{middleware::auth, monitoring::Exception};

pub type Result<T = Value, E = Error> = std::result::Result<T, E>;

/// A failed request: its status and what the client is told about it.
#[derive(Debug, Clone)]
pub struct Error {
    status: StatusCode,
    body: Body,
    retry_after: Option<u64>,
    is_over_limit: bool,
    /// What went wrong inside, which the client is not told.
    cause: Option<Arc<Exception>>,
}

#[derive(Debug, Clone)]
enum Body {
    Empty,
    /// Answered as `{"error": message}`.
    Message(String),
    /// Answered as it is, for clients that act on more than a message.
    Json(Value),
}

impl Error {
    /// # Panics
    /// When `status` is not a valid HTTP status code.
    pub fn new(status: u16, message: impl Into<String>) -> Self {
        let message = message.into();
        Self {
            status: StatusCode::from_u16(status).expect("a valid status code"),
            body: if message.is_empty() {
                Body::Empty
            } else {
                Body::Message(message)
            },
            retry_after: None,
            is_over_limit: false,
            cause: None,
        }
    }

    pub fn json(status: StatusCode, body: Value) -> Self {
        Self {
            status,
            body: Body::Json(body),
            retry_after: None,
            is_over_limit: false,
            cause: None,
        }
    }

    /// Asks the client to come back after `seconds`.
    pub fn retry_after(mut self, seconds: u64) -> Self {
        self.retry_after = Some(seconds);
        self
    }

    pub fn cause(&self) -> Option<&Arc<Exception>> {
        self.cause.as_ref()
    }

    /// Names the step that failed in front of the cause.
    pub fn context(mut self, step: &str) -> Self {
        if let Some(cause) = &mut self.cause {
            Arc::make_mut(cause).context(step);
        }
        self
    }

    pub fn status(&self) -> u16 {
        self.status.as_u16()
    }

    /// The message for the client, empty when there is none.
    pub fn message(&self) -> &str {
        match &self.body {
            Body::Message(message) => message,
            Body::Empty | Body::Json(_) => "",
        }
    }

    /// The message for the client, or what the status stands for.
    pub fn reason(&self) -> &str {
        match self.message() {
            "" => self.status.canonical_reason().unwrap_or_default(),
            message => message,
        }
    }

    /// Whether the same request can succeed later.
    pub fn is_transient(&self) -> bool {
        self.retry_after.is_some()
    }

    /// The same failure under another status, with its message and retry advice.
    pub fn with_status(mut self, status: StatusCode) -> Self {
        self.status = status;
        self
    }

    pub fn is_server_error(&self) -> bool {
        self.status.is_server_error()
    }

    /// `late` when a read failed because it ran past `until`, else the failure itself.
    pub fn or_overdue(self, until: Instant, late: Self) -> Self {
        let timed_out = self.status == StatusCode::GATEWAY_TIMEOUT;
        if timed_out || self.is_server_error() && Instant::now() >= until {
            late
        } else {
            self
        }
    }

    /// Whether the store ended a read for what it cost or how long it took.
    pub fn is_over_limit(&self) -> bool {
        self.is_over_limit
    }

    /// A failed statement. If it `is_transient`, ingest tells its clients with a 503 to try again.
    pub(crate) fn storage(
        error: impl fmt::Display,
        is_transient: bool,
        is_over_limit: bool,
    ) -> Self {
        // An embedded database only ever ends what ran into the time a request has.
        let error = if is_over_limit && !cfg!(feature = "pgch") {
            err(
                504,
                "The query took too long. Narrow the time range or add a filter.",
            )
        } else if is_transient {
            internal(error).retry_after(2)
        } else {
            internal(error)
        };
        Self {
            is_over_limit,
            ..error
        }
    }
}

/// For the log and other errors, not for clients.
impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if let Some(cause) = &self.cause {
            return f.write_str(&cause.message);
        }
        match &self.body {
            Body::Empty => write!(f, "{}", self.status),
            Body::Message(message) => f.write_str(message),
            Body::Json(body) => write!(f, "{body}"),
        }
    }
}

impl std::error::Error for Error {}

#[cfg(feature = "pgch")]
impl From<rusqlite::Error> for Error {
    fn from(error: rusqlite::Error) -> Self {
        let failure = crate::db::remote::Failure::of(&error);
        let is_transient = failure.is_some_and(|failure| failure.is_transient);
        let is_over_limit = failure.is_some_and(|failure| failure.is_over_limit);
        Self::storage(error, is_transient, is_over_limit)
    }
}

#[cfg(not(feature = "pgch"))]
impl From<rusqlite::Error> for Error {
    fn from(error: rusqlite::Error) -> Self {
        use rusqlite::ErrorCode::{DatabaseBusy, DatabaseLocked, OperationInterrupted};
        let code = error.sqlite_error_code();
        let is_transient = matches!(code, Some(DatabaseBusy | DatabaseLocked));
        Self::storage(error, is_transient, code == Some(OperationInterrupted))
    }
}

impl IntoResponse for Error {
    fn into_response(self) -> Response {
        let mut response = match &self.body {
            Body::Empty => self.status.into_response(),
            Body::Message(message) => {
                (self.status, Json(json!({ "error": message }))).into_response()
            }
            Body::Json(body) => (self.status, Json(body)).into_response(),
        };
        let headers = response.headers_mut();
        if self.message() == auth::SCOPE_REQUIRED {
            headers.insert(
                header::WWW_AUTHENTICATE,
                HeaderValue::from_static(
                    r#"Bearer error="insufficient_scope", scope="traceway:write""#,
                ),
            );
        }
        if let Some(seconds) = self.retry_after {
            headers.insert(header::RETRY_AFTER, seconds.into());
        }
        // For the protocols that answer an error in their own form.
        response.extensions_mut().insert(self);
        response
    }
}

pub fn err(status: u16, message: &str) -> Error {
    Error::new(status, message)
}

pub fn invalid() -> Error {
    err(400, "Invalid request body")
}

pub fn validation(message: &str) -> Error {
    err(422, message)
}

/// An unexpected failure: self-monitoring and the log name it, the client only learns that there was one.
pub fn internal(error: impl fmt::Display) -> Error {
    Error {
        cause: Some(Arc::new(Exception::here(&error.to_string()))),
        ..err(500, "")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_missing_scope_names_the_scope_to_ask_for() {
        let response = err(403, auth::SCOPE_REQUIRED).into_response();
        assert!(response.headers().contains_key(header::WWW_AUTHENTICATE));
        let response = err(403, "Access denied").into_response();
        assert!(!response.headers().contains_key(header::WWW_AUTHENTICATE));
    }

    #[test]
    fn an_overdue_read_answers_what_the_page_says_about_it() {
        let late = || err(504, "narrow the range");
        let past = Instant::now();
        let later = past + std::time::Duration::from_secs(60);
        assert_eq!(err(500, "").or_overdue(past, late()).status(), 504);
        assert_eq!(err(500, "").or_overdue(later, late()).status(), 500);
        assert_eq!(err(422, "no").or_overdue(past, late()).status(), 422);
    }
}
