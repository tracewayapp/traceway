//! What one server consists of, and how the rest of it reaches the databases.

use super::*;
use crate::http::limits::Limits;

/// Everything the handlers and workers of one server share.
pub struct App {
    pub proxies: proxies::Proxies,
    pub reporter: Option<monitoring::Reporter>,
    pub draining: Arc<tokio::sync::RwLock<bool>>,
    pub recordings: recordings::Queue,
    pub executor: monitor::Executor,
    pub client_metrics: Mutex<client_metrics::Pipeline>,
    pub client_flush: Mutex<()>,
    pub client_logs: Mutex<client_logs::Limiter>,
    pub client_slots: admission::Admission,
    pub progress: sdk::progress::Progress,
    pub providers: Vec<sso::Provider>,
    pub health: overview::Health,
    pub slo_publish: Mutex<()>,
    pub slo_wake: std::sync::mpsc::SyncSender<()>,
    pub local: String,
    pub mcp: mcp::Sessions,
    pub gate: admission::Admission,
    pub upload_gate: admission::Admission,
    pub polls: admission::Admission,
    pub report_limit: usize,
    pub main: Mutex<Connection>,
    #[cfg(feature = "pgch")]
    pub readers: pool::Pool<Connection>,
    #[cfg(feature = "pgch")]
    pub lookups: pool::Pool<Connection>,
    #[cfg(not(feature = "pgch"))]
    pub views: views::Views,
    pub telemetry: Mutex<telemetry::Connection>,
    #[cfg(feature = "duckdb")]
    pub log_writers: ingest::Writers,
    pub secret: String,
    pub url: String,
    pub limits: Limits,
    /// Never held while the main database is waited for: editing a rule clears its cooldowns.
    pub issue_cooldowns: Mutex<HashMap<(i64, String), Instant>>,
    pub late_events: monitor::events::Late,
    pub histograms: Mutex<metrics::histogram::Cache>,
    pub rotations: Mutex<HashMap<String, (Instant, Value)>>,
    /// Metric names known to be in the registry, by project.
    pub registered: ingest::Registry,
    pub known: Known,
}
/// The project settings ingest reads (`memory`).
#[derive(Default)]
pub struct Known {
    pub tokens: memory::Memory<ingest::Project>,
    pub probes: memory::Memory<(bool, Value)>,
    pub native: memory::Memory<(bool, Value, String)>,
    pub languages: memory::Memory<(Value, Value)>,
    pub profiles: memory::Memory<(String, Value)>,
}

impl App {
    /// The main database, for whoever may write. There is one such session, so keep it briefly.
    pub fn db(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        #[cfg_attr(not(feature = "pgch"), allow(unused_mut))]
        let mut db = monitoring::MAIN_POOL.lock(&self.main)?;
        #[cfg(feature = "pgch")]
        db.revive()?;
        Ok(db)
    }
    /// The main database for a lookup. On PostgreSQL it waits for no writer and cannot write.
    #[cfg(feature = "pgch")]
    pub fn read(&self) -> Result<pool::Leased<'_, Connection>> {
        self.readers.get()
    }
    #[cfg(not(feature = "pgch"))]
    pub fn read(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.db()
    }
    /// The main database for what an upload needs to know about its project (`memory::Memory`). On
    /// PostgreSQL it fails within seconds when the server is stuck, and with the lookup it queued behind.
    #[cfg(feature = "pgch")]
    pub fn lookup(&self) -> Result<pool::Leased<'_, Connection>> {
        self.lookup_asked(Instant::now())
    }
    #[cfg(feature = "pgch")]
    pub fn lookup_asked(&self, asked: Instant) -> Result<pool::Leased<'_, Connection>> {
        let answers = || {
            if remote::gave_up_since(asked) {
                return Err(internal("the main database does not answer").retry_after(2));
            }
            Ok(())
        };
        answers()?;
        let db = self.lookups.get()?;
        answers()?;
        Ok(db)
    }
    #[cfg(not(feature = "pgch"))]
    pub fn lookup(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.db()
    }
    #[cfg(not(feature = "pgch"))]
    pub fn lookup_asked(&self, _: Instant) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.db()
    }
    #[cfg(feature = "pgch")]
    pub fn store(&self) -> Result<remote::Lease> {
        Ok(remote::Lease::new(self.telemetry.guard().try_clone()?))
    }
    #[cfg(not(feature = "pgch"))]
    pub fn store(&self) -> Result<std::sync::MutexGuard<'_, telemetry::Connection>> {
        monitoring::TELEMETRY_POOL.lock(&self.telemetry)
    }
    /// Telemetry for a read. In the embedded builds it cannot write and waits for no writer; past
    /// `until` its statements fail with a 504.
    #[cfg(not(feature = "pgch"))]
    pub fn view(&self, until: Option<Instant>) -> Result<views::View<'_>> {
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
