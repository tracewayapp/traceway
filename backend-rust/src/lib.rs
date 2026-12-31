#[cfg(all(feature = "duckdb", feature = "pgch"))]
compile_error!("choose one telemetry backend");

pub mod browser;
pub mod egress;
#[cfg(not(test))]
pub use monitoring::runner as runner_monitoring;

mod app;
mod backfill;
mod client_logs;
mod client_metrics;
mod compression;
mod config;
mod controllers;
mod db;
mod error;
pub mod ext;
mod files;
mod histograms;
mod ingest;
mod json;
#[cfg(test)]
mod layers;
mod memory;
mod middleware;
mod models;
mod monitoring;
mod moveover;
mod notifications;
mod oncall;
mod profiling;
mod query;
mod readers;
mod recordings;
mod repositories;
mod retention;
mod scope;
mod sdk;
mod server;
mod services;
mod slo;
mod storage;
mod symbols;
mod synthetics;
mod time;
mod unwind;

#[cfg(feature = "pgch")]
pub(crate) use db::remote::Transaction;
#[cfg(feature = "pgch")]
pub use db::remote::{Connection, Row};
#[cfg(not(feature = "pgch"))]
pub(crate) use rusqlite::Transaction;
#[cfg(not(feature = "pgch"))]
pub use rusqlite::{Connection, Row};

/// The version of the server, as `/version` and the MCP server report it.
const VERSION: &str = "0.0.1";

pub use error::{Error, Result};
pub use ext::Extensions;
pub use server::run;

include!(concat!(env!("OUT_DIR"), "/migrations.rs"));
