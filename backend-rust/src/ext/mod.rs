//! In-process extension API for applications built on `traceway_rust` (such as Traceway Cloud):
//! migrations, ingest and ClickHouse defaults, plan limits, registration, usage and alert hooks,
//! startup and shutdown hooks, and routes under `/api`, all compiled into one binary.
mod context;
pub mod go_url;
mod hooks;
mod usage;

#[cfg(feature = "pgch")]
pub use crate::db::remote::preflight_connections;
pub(crate) use crate::ext::hooks::*;
pub use crate::{Connection, Error, Result, json::from_client, monitoring::ClientSpan};
pub use context::{AgentWrite, AuthIdentity, Context, ProjectAccess};
pub use rusqlite::{OptionalExtension, params, params_from_iter};
pub use usage::Upload;
pub(crate) use usage::permission;

use axum::{extract::Request, response::Response};
use chrono::{DateTime, Utc};
use serde::Deserialize;
use std::{
    future::Future,
    mem,
    net::IpAddr,
    pin::Pin,
    sync::{Arc, OnceLock},
};

/// A numbered set of PostgreSQL `.up.sql` migrations tracked in its own `schema_migrations_*` table.
#[derive(Clone, Copy)]
pub struct MigrationSet {
    pub table: &'static str,
    pub files: &'static [(&'static str, &'static str)],
}

/// What an organization is currently allowed to ingest.
#[derive(Clone, Copy, Deserialize, Debug, PartialEq, Eq)]
pub struct Permission {
    pub exceptions: bool,
    pub data: bool,
    pub replay: bool,
}

pub const ALL: Permission = Permission {
    exceptions: true,
    data: true,
    replay: true,
};

/// Usage & exception summary passed to registered report hooks after an ingest commits.
#[derive(Default, Clone, Debug)]
pub struct Report {
    pub organization_id: i64,
    pub project_id: String,
    pub endpoint_count: usize,
    pub error_count: usize,
    pub task_count: usize,
    pub recording_count: usize,
    pub telemetry_bytes: usize,
    pub recording_bytes: usize,
    pub exceptions: Vec<Exception>,
}

#[derive(Clone, Debug)]
pub struct Exception {
    pub project_id: String,
    pub exception_hash: String,
    pub stack_trace: String,
    pub app_version: String,
    pub is_message: bool,
}

/// Alert details passed to registered alert hooks inside the notification transaction.
#[derive(Clone, Debug)]
pub struct Alert {
    pub project_id: String,
    pub rule_id: i64,
    pub delivery_id: String,
    pub rule_type: String,
    pub issue_hash: String,
    pub subject: String,
    pub body: String,
}

/// Newly created organization passed to post-registration hooks inside the registration tx.
#[derive(Clone, Debug)]
pub struct CreatedOrg {
    pub id: i64,
    pub name: String,
    pub timezone: String,
    pub created_at: DateTime<Utc>,
}

/// Newly created or existing owner user passed to post-registration hooks inside the registration tx.
#[derive(Clone, Debug)]
pub struct CreatedUser {
    pub id: i64,
    pub email: String,
    pub name: String,
}

/// Refusal error from a limit hook; returned to the client as HTTP 422 `{"error": message}`.
#[derive(Debug, Clone)]
pub enum LimitError {
    Exceeded(String),
    Internal(String),
}

impl From<rusqlite::Error> for LimitError {
    fn from(e: rusqlite::Error) -> Self {
        Self::Internal(e.to_string())
    }
}

impl From<Error> for LimitError {
    fn from(e: Error) -> Self {
        if e.status() == 422 {
            Self::Exceeded(e.message().to_owned())
        } else {
            Self::Internal(e.to_string())
        }
    }
}

pub type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send>>;
pub type LimitHook =
    Arc<dyn Fn(&Connection, i64) -> std::result::Result<(), LimitError> + Send + Sync>;
pub type PostRegistrationHook =
    Arc<dyn Fn(&Connection, &CreatedOrg, &CreatedUser, &str) -> Result<()> + Send + Sync>;
pub type PermissionHook = Arc<dyn Fn(i64) -> Permission + Send + Sync>;
pub type ReportHook = Arc<dyn Fn(Report) + Send + Sync>;
pub type AlertHook = Arc<dyn Fn(&Connection, Alert) -> Result<()> + Send + Sync>;
pub type PostStartupHook = Box<dyn FnOnce(Context) + Send + Sync>;
pub type ShutdownHook = Arc<dyn Fn() + Send + Sync>;
pub type RouteHandler =
    Arc<dyn Fn(Context, IpAddr, Request) -> BoxFuture<Result<Response>> + Send + Sync>;

/// Extension points wired into `traceway_rust::run`.
#[derive(Default)]
pub struct Extensions {
    /// Method and route pairs whose requests self-monitoring traces: a
    /// `:name` segment stands for any one segment. Name a secret segment `:token` and the
    /// trace carries the route instead of the path.
    pub monitored_routes: &'static [(&'static str, &'static str)],
    pub ingest_slots_per_cpu: Option<usize>,
    pub async_insert_default: Option<bool>,
    /// ClickHouse connections while async inserts are on, whose inserts each wait for a flush.
    pub async_insert_connections: Option<usize>,
    pub pg_migrations: Vec<MigrationSet>,
    pub project_limit: Option<LimitHook>,
    pub member_limit: Option<LimitHook>,
    pub check_limit: Option<LimitHook>,
    pub organization_limit: Option<LimitHook>,
    pub post_registration: Vec<PostRegistrationHook>,
    pub ingest_permission: Option<PermissionHook>,
    pub report: Vec<ReportHook>,
    pub alert: Vec<AlertHook>,
    pub post_startup: Vec<PostStartupHook>,
    pub shutdown: Vec<ShutdownHook>,
    pub route: Option<RouteHandler>,
}

static INSTALLED: OnceLock<Extensions> = OnceLock::new();

/// Registers the extension for the life of the process, and hands back what to run once the
/// server is up.
pub(crate) fn install(mut extensions: Extensions) -> Vec<PostStartupHook> {
    let startup = mem::take(&mut extensions.post_startup);
    let _ = INSTALLED.set(extensions);
    startup
}
