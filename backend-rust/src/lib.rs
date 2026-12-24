#[cfg(all(feature = "duckdb", feature = "pgch"))]
compile_error!("choose one telemetry backend");

pub mod browser;
pub mod egress;
#[cfg(not(test))]
pub use monitoring::runner as runner_monitoring;

mod account;
mod admission;
mod ai;
mod app;
mod auth;
mod aws;
mod backfill;
mod bootstrap;
mod charts;
mod client_logs;
mod client_metrics;
mod compression;
mod dashboards;
#[cfg(not(feature = "pgch"))]
mod database;
mod details;
mod device;
mod dotenv;
mod environment;
mod error;
pub mod ext;
mod filters;
mod fingerprint;
mod frontend;
mod groups;
mod http;
mod ingest;
mod invitations;
mod issues;
mod json;
mod logs;
mod mcp;
mod members;
mod memory;
mod metrics;
mod monitor;
mod monitoring;
mod moveover;
mod native;
mod oauth;
mod origin;
mod overview;
mod peers;
mod pool;
mod post_mortems;
mod profiles;
mod proxies;
mod query;
mod recordings;
mod recovery;
#[cfg(feature = "pgch")]
mod remote;
mod retention;
mod sdk;
mod server;
mod sessions;
mod setup;
mod slo;
mod spans;
mod sso;
mod storage;
mod symbols;
mod systemd;
mod telemetry;
mod time;
mod tokens;
mod unwind;
#[cfg(not(feature = "pgch"))]
mod views;

use chrono::{DateTime, Utc};
#[cfg(feature = "pgch")]
pub use remote::{Connection, Row};
#[cfg(not(feature = "pgch"))]
pub use rusqlite::{Connection, Row};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    env,
    time::{Duration, Instant},
};

/// The version of the server, as `/version` and the MCP server report it.
const VERSION: &str = "0.0.1";

use app::App;
pub use error::{Error, Result};
use error::{err, internal, invalid, validation};
pub use ext::Extensions;
pub use server::run;
use time::{date, display_date, stamp};

include!(concat!(env!("OUT_DIR"), "/migrations.rs"));

type Query = HashMap<String, String>;
fn get<'a>(q: &'a Query, key: &str) -> &'a str {
    q.get(key).map(String::as_str).unwrap_or_default()
}
