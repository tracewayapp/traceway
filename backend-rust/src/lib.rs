#[cfg(all(feature = "duckdb", feature = "pgch"))]
compile_error!("choose one telemetry backend");

pub mod browser;
pub mod egress;
pub mod gourl;
#[cfg(not(test))]
#[path = "monitoring/runner.rs"]
pub mod runner_monitoring;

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
mod documents;
mod dotenv;
mod error;
pub mod ext;
mod filters;
mod fingerprint;
mod frontend;
mod gobind;
mod groups;
mod http;
mod ingest;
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
mod pool;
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
mod tokens;
mod unwind;
#[cfg(not(feature = "pgch"))]
mod views;

use axum::{
    Json,
    extract::Request,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use chrono::{DateTime, SecondsFormat, Utc};
#[cfg(feature = "pgch")]
pub use remote::{Connection, Row};
#[cfg(not(feature = "pgch"))]
pub use rusqlite::{Connection, Row};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    env,
    net::{IpAddr, SocketAddr},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use traceway_cli::plan;
use unwind::Lock;
use uuid::Uuid;

/// The version of the server, as `/version` and the MCP server report it.
const VERSION: &str = "0.0.1";

use app::App;
pub use error::{Error, Result};
use error::{err, internal, interrupted, invalid, validation};
pub use ext::Extensions;
use http::{Call, extract::json as parse};
pub use server::run;

include!(concat!(env!("OUT_DIR"), "/migrations.rs"));

type Query = HashMap<String, String>;
/// Traceway Cloud: many organizations on one instance, and nobody trusted with its network.
fn cloud_mode() -> bool {
    env::var("CLOUD_MODE").as_deref() == Ok("true")
}
/// Go's ClickHouse repositories build their lists with append, so an empty one encodes as null.
fn go_list(rows: Vec<Value>) -> Value {
    if cfg!(feature = "pgch") && rows.is_empty() {
        Value::Null
    } else {
        Value::Array(rows)
    }
}
fn stamp(d: DateTime<Utc>) -> String {
    d.to_rfc3339_opts(SecondsFormat::Nanos, true)
}
fn now() -> String {
    stamp(Utc::now())
}
/// Tells the Go processes on this database to drop what they cached of a project, once the change
/// commits. This server reads projects and rules from the database and caches neither.
#[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
fn changed(db: &Connection, channel: &str, project: &str) -> Result<()> {
    #[cfg(feature = "pgch")]
    db.query_row("SELECT pg_notify(?,?)", params![channel, project], |_| {
        Ok(())
    })?;
    Ok(())
}
fn date(s: &str) -> Result<DateTime<Utc>> {
    s.parse().map_err(|_| invalid())
}
fn display_date(s: String) -> String {
    let s = s.replace(" +0000 UTC", "Z").replace(' ', "T");
    let s = if s
        .get(19..)
        .is_some_and(|rest| !rest.contains(['Z', '+', '-']))
    {
        format!("{s}Z")
    } else {
        s
    };
    date(&s)
        .map(|d| {
            let t = d.format("%Y-%m-%dT%H:%M:%S%.9f").to_string();
            format!("{}Z", t.trim_end_matches('0').trim_end_matches('.'))
        })
        .unwrap_or(s)
}
fn get<'a>(q: &'a Query, key: &str) -> &'a str {
    q.get(key).map(String::as_str).unwrap_or_default()
}
