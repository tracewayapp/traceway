//! What a command fails with: a kind and an exit code for scripts, a message and a hint for people.
use serde::Serialize;
use serde_json::Value;
use std::fmt;

pub type Result<T = Value> = std::result::Result<T, Failure>;

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Kind {
    AccessDenied,
    Api,
    ConnectionFailed,
    DeviceCodeExpired,
    DeviceLoginUnsupported,
    Forbidden,
    Internal,
    InvalidSetupToken,
    InvalidTimeRange,
    Io,
    NoProfile,
    NoProject,
    NotAuthenticated,
    NotAvailable,
    NotFound,
    /// The answer to a request that went well is not one of the API.
    NotJson,
    RateLimited,
    Server,
    SetupApprovalTimeout,
    SetupPlanRejected,
    SetupProjectMissing,
    TokenExpired,
    Usage,
    WriteRequired,
    /// Said by the exit code alone. `TRACEWAY_DEBUG=1` prints the message too.
    Silent(i32),
}

impl Kind {
    fn name_and_code(self) -> (&'static str, i32) {
        match self {
            Self::Api => ("api_error", 1),
            Self::Internal => ("internal", 1),
            Self::Io => ("io_error", 1),
            Self::SetupApprovalTimeout => ("setup_approval_timeout", 1),
            Self::SetupPlanRejected => ("setup_plan_rejected", 1),
            Self::SetupProjectMissing => ("setup_project_missing", 1),
            Self::InvalidTimeRange => ("invalid_time_range", 2),
            Self::NoProject => ("no_project", 2),
            Self::NotAvailable => ("not_available", 2),
            Self::Usage => ("usage_error", 2),
            Self::WriteRequired => ("write_required", 2),
            Self::ConnectionFailed => ("connection_failed", 3),
            Self::AccessDenied => ("access_denied", 4),
            Self::DeviceCodeExpired => ("device_code_expired", 4),
            Self::DeviceLoginUnsupported => ("device_login_unsupported", 4),
            Self::Forbidden => ("forbidden", 4),
            Self::InvalidSetupToken => ("invalid_setup_token", 4),
            Self::NoProfile => ("no_profile", 4),
            Self::NotAuthenticated => ("not_authenticated", 4),
            Self::TokenExpired => ("token_expired", 4),
            Self::NotFound => ("not_found", 5),
            Self::RateLimited => ("rate_limited", 6),
            Self::NotJson | Self::Server => ("server_error", 7),
            Self::Silent(code) => ("silent", code),
        }
    }

    pub fn exit_code(self) -> i32 {
        self.name_and_code().1
    }
}

impl fmt::Display for Kind {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str(self.name_and_code().0)
    }
}

#[derive(Debug, PartialEq)]
pub enum Hint {
    /// What usually helps with this kind of failure.
    Usual,
    Nothing,
    Say(String),
}

#[derive(Debug)]
pub struct Failure {
    pub kind: Kind,
    pub message: String,
    pub hint: Hint,
    /// The `error` member of the server's answer.
    pub detail: String,
    /// What was done before it failed, which is printed all the same.
    pub partial: Option<Box<Value>>,
}

impl Failure {
    pub fn new(kind: Kind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
            hint: Hint::Usual,
            detail: String::new(),
            partial: None,
        }
    }

    pub fn hint(self, hint: impl Into<String>) -> Self {
        Self {
            hint: Hint::Say(hint.into()),
            ..self
        }
    }

    pub fn without_hint(self) -> Self {
        Self {
            hint: Hint::Nothing,
            ..self
        }
    }
}

pub fn usage(message: impl Into<String>) -> Failure {
    Failure::new(Kind::Usage, message)
}

pub fn io_error(error: impl fmt::Display) -> Failure {
    Failure::new(Kind::Io, error.to_string())
}

/// The object a failure prints on stderr when stdout is not for people.
#[derive(Serialize)]
pub struct Report<'a> {
    pub error: String,
    pub message: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hint: Option<&'a str>,
    pub exit_code: i32,
}
