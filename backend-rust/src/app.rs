//! What one server consists of, and how the rest of it reaches the databases.

use std::{
    sync::{Arc, Mutex, mpsc::SyncSender},
    time::Instant,
};

#[cfg(not(feature = "pgch"))]
use std::sync::MutexGuard;

use axum::body::Bytes;
use serde_json::Value;
use tokio::sync::RwLock;

use crate::{
    Connection, client_logs, client_metrics,
    controllers::mcp::Sessions,
    db::telemetry,
    error::Result,
    histograms,
    ingest::{self, native},
    memory::{Memory, Shared},
    middleware::{admission::Admission, limits::Limits, proxies::Proxies},
    models::project::TokenProject,
    monitoring::{self, health::Health},
    notifications, readers, recordings, sdk,
    services::{oauth::Rotations, sso::provider::Provider},
};
#[cfg(feature = "pgch")]
use crate::{
    db::{
        pool::{Leased, Pool},
        remote,
    },
    error::internal,
    unwind::Lock,
};
#[cfg(not(feature = "pgch"))]
use crate::{
    db::{
        together::Together,
        upcoming,
        views::{self, View, Views},
    },
    error::Error,
};

/// The main database for as long as it is held.
#[cfg(feature = "pgch")]
pub type Main<'a> = Leased<'a, Connection>;
#[cfg(not(feature = "pgch"))]
pub type Main<'a> = MutexGuard<'a, Connection>;

/// Everything the handlers and workers of one server share.
pub struct App {
    pub proxies: Proxies,
    pub reporter: Option<monitoring::Reporter>,
    /// Whether recordings are no longer taken, since the server stops.
    pub draining: Arc<RwLock<bool>>,
    pub recordings: recordings::Queue,
    pub executor: crate::synthetics::lifecycle::Executor,
    pub client_metrics: Mutex<client_metrics::Pipeline>,
    pub client_flush: Mutex<()>,
    pub client_logs: Mutex<client_logs::Limiter>,
    /// Uploads of client metrics at once.
    pub client_slots: Admission,
    pub progress: sdk::progress::Progress,
    pub providers: Vec<Provider>,
    pub health: Health,
    pub slo_publish: Mutex<()>,
    pub slo_wake: SyncSender<()>,
    /// Where this server reaches itself.
    pub local: String,
    pub mcp: Sessions,
    /// Uploads of telemetry at once.
    pub gate: Admission,
    /// Uploads of source maps and symbols at once.
    pub upload_gate: Admission,
    /// Polls for the SDK configuration at once.
    pub polls: Admission,
    /// The most bytes a report of an SDK may have.
    pub report_limit: usize,
    /// The connection to the main database, which writes and answers lookups.
    #[cfg(not(feature = "pgch"))]
    pub main: Mutex<Connection>,
    #[cfg(feature = "pgch")]
    pub writers: Pool<Connection>,
    #[cfg(feature = "pgch")]
    pub readers: Pool<Connection>,
    #[cfg(feature = "pgch")]
    pub lookups: Pool<Connection>,
    #[cfg(not(feature = "pgch"))]
    pub views: Views,
    pub telemetry: Mutex<telemetry::Connection>,
    #[cfg(feature = "duckdb")]
    pub appenders: telemetry::Writers,
    /// Uploads that only add rows, on their way into the store.
    #[cfg(not(feature = "pgch"))]
    pub appends: Together<telemetry::Rows, Error>,
    pub secret: String,
    /// The address people open the dashboard at, if it is configured.
    pub url: String,
    pub limits: Limits,
    pub rules: notifications::rules::Memory,
    pub late_events: notifications::events::Late,
    pub histograms: Mutex<histograms::Cache>,
    pub rotations: Rotations,
    pub registered: ingest::Registry,
    pub known: Known,
    /// The public status pages as JSON, by their addresses.
    pub status_pages: Shared<Bytes>,
}

/// The project settings ingest reads (see `Memory`).
#[derive(Default)]
pub struct Known {
    pub tokens: Memory<TokenProject>,
    pub probes: Memory<(bool, Value)>,
    pub native: Memory<native::Settings>,
    pub languages: Memory<(Value, Value)>,
    pub profiles: Memory<(String, Value)>,
}

impl App {
    /// The main database, for whoever may write. SQLite has one connection and PostgreSQL a few sessions,
    /// so keep it briefly, and never take it twice.
    #[cfg(feature = "pgch")]
    pub fn db(&self) -> Result<Main<'_>> {
        readers::leave();
        self.writers.get()
    }

    #[cfg(not(feature = "pgch"))]
    pub fn db(&self) -> Result<Main<'_>> {
        readers::leave();
        monitoring::MAIN_POOL.lock(&self.main)
    }

    /// A session of the main database for work that keeps it for long.
    #[cfg(feature = "pgch")]
    pub fn apart(&self) -> Result<Connection> {
        Ok(Connection::apart()?)
    }

    #[cfg(not(feature = "pgch"))]
    pub fn apart(&self) -> Result<Main<'_>> {
        self.db()
    }

    /// The main database for a lookup. On PostgreSQL it waits for no writer and cannot write.
    #[cfg(feature = "pgch")]
    pub fn read(&self) -> Result<Main<'_>> {
        readers::leave();
        self.readers.get()
    }

    #[cfg(not(feature = "pgch"))]
    pub fn read(&self) -> Result<Main<'_>> {
        self.db()
    }

    /// The main database for what an upload needs to know about its project (see `Memory`). On
    /// PostgreSQL it fails within seconds when the server is stuck, and with the lookup it queued behind.
    #[cfg(feature = "pgch")]
    pub fn lookup(&self) -> Result<Main<'_>> {
        self.lookup_asked(Instant::now())
    }

    #[cfg(feature = "pgch")]
    pub fn lookup_asked(&self, asked: Instant) -> Result<Main<'_>> {
        let answers = || {
            if remote::gave_up_since(asked) {
                return Err(internal("the main database does not answer").retry_after(2));
            }
            Ok(())
        };
        answers()?;
        readers::leave();
        let db = self.lookups.get()?;
        answers()?;
        Ok(db)
    }

    #[cfg(not(feature = "pgch"))]
    pub fn lookup(&self) -> Result<Main<'_>> {
        self.db()
    }

    #[cfg(not(feature = "pgch"))]
    pub fn lookup_asked(&self, _: Instant) -> Result<Main<'_>> {
        self.db()
    }

    #[cfg(feature = "pgch")]
    pub fn store(&self) -> Result<remote::Lease> {
        Ok(remote::Lease::new(self.telemetry.guard().try_clone()?))
    }

    #[cfg(not(feature = "pgch"))]
    pub fn store(&self) -> Result<MutexGuard<'_, telemetry::Connection>> {
        readers::leave();
        monitoring::TELEMETRY_POOL.lock(&self.telemetry)
    }

    /// Stores the rows that `write` makes of an upload, together with those of others that wait for the
    /// store. An upload that updates rows, or that depends on one before it, needs `write` instead.
    #[cfg(not(feature = "pgch"))]
    pub fn append<T>(
        &self,
        _: &[&str],
        write: impl FnOnce(telemetry::Target) -> Result<T>,
    ) -> Result<T> {
        let rows = telemetry::Rows::default();
        let written = write(telemetry::Target::Memory(&rows))?;
        let count = rows.count();
        if count > 0 {
            readers::leave();
            self.appends.add(rows, count, |uploads| {
                #[cfg(feature = "duckdb")]
                let mut db = self.appenders.acquire();
                #[cfg(not(feature = "duckdb"))]
                let mut db = self.store()?;
                let transaction = db.transaction()?;
                telemetry::Rows::store(uploads, &transaction)?;
                Ok(transaction.commit()?)
            })?;
        }
        Ok(written)
    }

    /// As `append`, but it may return before the rows are stored. Whatever depends on that waits for it.
    #[cfg(not(feature = "pgch"))]
    pub fn append_later<T>(
        &self,
        tables: &[&str],
        write: impl FnOnce(telemetry::Target) -> Result<T>,
    ) -> Result<(T, telemetry::Underway)> {
        Ok((self.append(tables, write)?, telemetry::Underway::default()))
    }

    #[cfg(feature = "pgch")]
    pub fn append_later<T>(
        &self,
        tables: &[&str],
        write: impl FnOnce(telemetry::Target) -> Result<T>,
    ) -> Result<(T, telemetry::Underway)> {
        let mut db = self.store()?;
        let transaction = db.transaction()?;
        let written = write((&transaction).into())?;
        let sending = transaction.commit_later(tables)?;
        Ok((written, telemetry::Underway(sending)))
    }

    /// ClickHouse puts the rows of uploads together for each table, which is done when they are committed.
    #[cfg(feature = "pgch")]
    pub fn append<T>(
        &self,
        tables: &[&str],
        write: impl FnOnce(telemetry::Target) -> Result<T>,
    ) -> Result<T> {
        self.write(tables, |transaction| write(transaction.into()))
    }

    /// Runs `write` in a transaction. ClickHouse has none, and stores `tables` one after another before
    /// the others: whatever a retry of the request must not find stored goes last.
    pub fn write<T>(
        &self,
        tables: &[&str],
        write: impl FnOnce(&telemetry::Transaction) -> Result<T>,
    ) -> Result<T> {
        self.write_or(tables, write, || ())
    }

    /// As `write`. When that fails, `undo` runs before another upload gets the store.
    pub fn write_or<T>(
        &self,
        tables: &[&str],
        write: impl FnOnce(&telemetry::Transaction) -> Result<T>,
        undo: impl FnOnce(),
    ) -> Result<T> {
        // In the embedded builds this may wait for a group of others, which must not wait for it.
        #[cfg(not(feature = "pgch"))]
        upcoming::arrived();
        let mut db = self.store()?;
        let store = || {
            let transaction = db.transaction()?;
            let written = write(&transaction)?;
            telemetry::commit_in_order(transaction, tables)?;
            Ok(written)
        };
        store().inspect_err(|_| undo())
    }

    /// Telemetry for a read. In the embedded builds it cannot write and waits for no writer; past
    /// `until` its statements fail with a 504.
    #[cfg(not(feature = "pgch"))]
    pub fn view(&self, until: Option<Instant>) -> Result<View<'_>> {
        views::view(&self.views, until)
    }

    #[cfg(feature = "pgch")]
    pub fn view(&self, until: Option<Instant>) -> Result<remote::Lease> {
        let db = self.telemetry.guard().try_clone()?;
        if let Some(until) = until {
            db.limit(until);
        }
        Ok(remote::Lease::new(db))
    }
}
