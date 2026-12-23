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
mod auth;
mod aws;
mod backfill;
mod body;
mod bootstrap;
mod charts;
mod client_logs;
mod client_metrics;
mod dashboards;
mod details;
mod device;
mod documents;
mod dotenv;
pub mod ext;
mod filters;
mod fingerprint;
mod fold;
mod frontend;
mod go_json;
mod gobind;
mod groups;
mod http1;
mod ingest;
mod issues;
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
mod plan;
mod pool;
mod profiles;
mod protojson;
mod protowire;
mod proxies;
mod query;
mod recordings;
mod recovery;
#[cfg(feature = "pgch")]
mod remote;
mod retention;
mod routes;
mod sdk;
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
    extract::{ConnectInfo, Request},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use chrono::{DateTime, SecondsFormat, Utc};
use go_json::Json;
#[cfg(feature = "pgch")]
pub use remote::Connection;
#[cfg(not(feature = "pgch"))]
pub use rusqlite::Connection;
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
use unwind::Lock;
use uuid::Uuid;

pub use ext::Extensions;

include!(concat!(env!("OUT_DIR"), "/migrations.rs"));

pub type Result<T = Value> = std::result::Result<T, Error>;
type Query = HashMap<String, String>;
#[derive(Debug)]
pub struct Error(pub u16, pub String, pub Option<u64>);
fn err(status: u16, message: &str) -> Error {
    Error(status, message.into(), None)
}
fn invalid() -> Error {
    err(400, "Invalid request body")
}
fn validation(msg: &str) -> Error {
    err(422, msg)
}
/// An error answered with a whole JSON body instead of `{"error": ...}`.
fn error_body(status: u16, body: Value) -> Error {
    Error(status, format!("\0{body}"), None)
}
/// Traceway Cloud: many organizations on one instance, and nobody trusted with its network.
fn cloud_mode() -> bool {
    env::var("CLOUD_MODE").as_deref() == Ok("true")
}
fn internal(e: impl std::fmt::Display) -> Error {
    monitoring::record_error(&e.to_string());
    err(500, "")
}
// A busy or locked store is worth retrying: ingest answers such a failure with 503.
fn storage_error(e: impl std::fmt::Display, transient: &[&str]) -> Error {
    let message = e.to_string().to_lowercase();
    if interrupted(&message) {
        return err(
            504,
            "The query took too long. Narrow the time range or add a filter.",
        );
    }
    let mut error = internal(e);
    if transient.iter().any(|m| message.contains(m)) {
        error.2 = Some(2);
    }
    error
}
/// Whether an embedded read was stopped at its limit, in the words of SQLite and DuckDB.
fn interrupted(message: &str) -> bool {
    let message = message.to_lowercase();
    !cfg!(feature = "pgch")
        && ["interrupted", "interrupt error"]
            .iter()
            .any(|m| message.contains(m))
}
/// What a page answers when a read failed: `late` when it had run past `until`, else the error.
fn overdue(e: Error, until: Instant, late: Error) -> Error {
    if e.0 == 504 || e.0 >= 500 && Instant::now() >= until {
        late
    } else {
        e
    }
}
impl From<rusqlite::Error> for Error {
    fn from(e: rusqlite::Error) -> Self {
        #[cfg(not(feature = "pgch"))]
        let e = monitoring::sql::failure_text(&e);
        storage_error(
            e,
            &[
                "database is locked",
                "database table is locked",
                "sqlite_busy",
                #[cfg(feature = "pgch")]
                remote::TRANSIENT,
                #[cfg(feature = "pgch")]
                remote::UNAVAILABLE,
                #[cfg(feature = "pgch")]
                "lock timeout",
            ],
        )
    }
}
impl IntoResponse for Error {
    fn into_response(self) -> Response {
        let status = StatusCode::from_u16(self.0).unwrap();
        if self.1.is_empty() {
            status.into_response()
        } else if let Some(body) = self.1.strip_prefix('\0') {
            let body: Value = crate::go_json::from_str(body).unwrap_or_default();
            (status, Json(body)).into_response()
        } else {
            let mut response = (status, Json(json!({"error":self.1}))).into_response();
            if self.0 == 403 && self.1 == auth::SCOPE_REQUIRED {
                response.headers_mut().insert(
                    "www-authenticate",
                    r#"Bearer error="insufficient_scope", scope="traceway:write""#
                        .parse()
                        .unwrap(),
                );
            }
            if let Some(after) = self.2 {
                response.headers_mut().insert("retry-after", after.into());
            }
            response
        }
    }
}
/// Like gin's binder, reads the first JSON value and ignores whatever follows it, takes the last
/// of repeated keys, reads invalid UTF-8 and unpaired surrogates as U+FFFD, and reads a number past
/// the f64 range, which only a typed field refuses (as 0.5, which such a field refuses too).
fn decode<T: serde::de::DeserializeOwned>(data: &[u8]) -> serde_json::Result<T> {
    let zeros = gobind::signless_zeros(data);
    let data = zeros.as_deref().unwrap_or(data);
    let first = |data: &[u8]| {
        go_json::reader(data)?
            .into_iter::<Value>()
            .next()
            .unwrap_or_else(|| crate::go_json::from_slice(data))
    };
    let value = first(data).or_else(|e| {
        let readable = gobind::readable(data);
        let body = readable.as_deref().unwrap_or(data);
        match gobind::finite(body).or(readable) {
            Some(b) => first(&b),
            None => Err(e),
        }
    })?;
    go_json::from_value(value)
}
fn parse<T: serde::de::DeserializeOwned>(data: &[u8]) -> Result<T> {
    decode(data).map_err(|_| {
        if matches!(
            gobind::syntax(data).as_deref(),
            Some("EOF" | "unexpected EOF")
        ) {
            gobind::cut();
        }
        invalid()
    })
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
#[cfg(not(feature = "pgch"))]
fn cache_kib() -> i32 {
    env::var("SQLITE_CACHE_SIZE_MB")
        .ok()
        .and_then(|v| v.parse::<i32>().ok())
        .filter(|v| *v > 0)
        .and_then(|v| v.checked_mul(1024))
        .unwrap_or(512 * 1024)
}
#[cfg(not(feature = "pgch"))]
fn telemetry_settings(db: &Connection) -> rusqlite::Result<()> {
    db.busy_timeout(Duration::from_secs(5))?;
    db.pragma_update(None, "cache_size", -cache_kib())?;
    db.execute_batch(
        "PRAGMA auto_vacuum=INCREMENTAL; PRAGMA synchronous=NORMAL;
         PRAGMA temp_store=MEMORY; PRAGMA mmap_size=1073741824; PRAGMA wal_autocheckpoint=50000;",
    )
}
#[cfg(not(feature = "pgch"))]
fn connect(path: &str, telemetry: bool) -> anyhow::Result<Connection> {
    monitoring::sql::before_open();
    let db = Connection::open(path)?;
    db.busy_timeout(Duration::from_secs(5))?;
    if telemetry {
        telemetry_settings(&db)?;
    } else {
        db.execute_batch("PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON;")?;
    }
    db.execute_batch("PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS schema_migrations(version TEXT PRIMARY KEY, applied_at DATETIME DEFAULT (datetime('now')))")?;
    monitoring::sql::hook(&db, telemetry);
    monitoring::log(&if telemetry {
        format!(
            "SQLite telemetry database opened at {path} (page cache: {} MB per connection)",
            cache_kib() / 1024
        )
    } else {
        format!("SQLite database opened at {path}")
    });
    Ok(db)
}
#[cfg(not(feature = "pgch"))]
fn migrate(
    db: &mut rusqlite::Connection,
    dir: &str,
    migrations: &[(&str, &str)],
) -> anyhow::Result<()> {
    for (name, sql) in migrations {
        if db
            .prepare_cached("SELECT 1 FROM schema_migrations WHERE version=?")?
            .exists([name])?
        {
            continue;
        }
        monitoring::log(&format!("migrations: applying {dir}/{name}"));
        let started = Instant::now();
        let tx = db.transaction()?;
        tx.execute_batch(sql)
            .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
        tx.execute("INSERT INTO schema_migrations(version) VALUES (?)", [name])?;
        tx.commit()?;
        monitoring::log(&format!(
            "migrations: applied {dir}/{name} in {}",
            monitoring::go_millis(started.elapsed())
        ));
    }
    Ok(())
}

struct App {
    proxies: proxies::Proxies,
    reporter: Option<monitoring::Reporter>,
    draining: Arc<tokio::sync::RwLock<bool>>,
    recordings: recordings::Queue,
    executor: monitor::Executor,
    client_metrics: Mutex<client_metrics::Pipeline>,
    client_flush: Mutex<()>,
    client_logs: Mutex<client_logs::Limiter>,
    client_slots: admission::Admission,
    progress: sdk::progress::Progress,
    providers: Vec<sso::Provider>,
    health: overview::Health,
    slo_publish: Mutex<()>,
    slo_wake: std::sync::mpsc::SyncSender<()>,
    local: String,
    mcp: mcp::Sessions,
    gate: admission::Admission,
    upload_gate: admission::Admission,
    polls: admission::Admission,
    report_limit: usize,
    main: Mutex<Connection>,
    #[cfg(feature = "pgch")]
    readers: pool::Pool<Connection>,
    #[cfg(feature = "pgch")]
    lookups: pool::Pool<Connection>,
    #[cfg(not(feature = "pgch"))]
    views: views::Views,
    telemetry: Mutex<telemetry::Connection>,
    #[cfg(feature = "duckdb")]
    log_writers: ingest::Writers,
    secret: String,
    url: String,
    limiter: Mutex<HashMap<String, (Instant, u32)>>,
    /// Never held while the main database is waited for: editing a rule clears its cooldowns.
    issue_cooldowns: Mutex<HashMap<(i64, String), Instant>>,
    late_events: monitor::events::Late,
    histograms: Mutex<metrics::histogram::Cache>,
    rotations: Mutex<HashMap<String, (Instant, Value)>>,
    /// Metric names known to be in the registry, by project.
    registered: ingest::Registry,
    known: Known,
}
/// The project settings ingest reads (`memory`).
#[derive(Default)]
struct Known {
    tokens: memory::Memory<ingest::Project>,
    probes: memory::Memory<(bool, Value)>,
    native: memory::Memory<(bool, Value, String)>,
    languages: memory::Memory<(Value, Value)>,
    profiles: memory::Memory<(String, Value)>,
}

impl App {
    /// The main database, for whoever may write. There is one such session, so keep it briefly.
    fn db(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        #[cfg_attr(not(feature = "pgch"), allow(unused_mut))]
        let mut db = monitoring::MAIN_POOL.lock(&self.main)?;
        #[cfg(feature = "pgch")]
        db.revive()?;
        Ok(db)
    }
    /// The main database for a request. On PostgreSQL one that only reads does not queue behind the
    /// writer, which may be waiting for a row that another server has locked.
    #[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
    fn serve(&self, c: &Call) -> Result<Box<dyn std::ops::DerefMut<Target = Connection> + '_>> {
        #[cfg(feature = "pgch")]
        if c.reads() {
            return Ok(Box::new(self.readers.get()?));
        }
        Ok(Box::new(self.db()?))
    }
    /// The main database for a lookup. On PostgreSQL it waits for no writer and cannot write.
    #[cfg(feature = "pgch")]
    fn read(&self) -> Result<pool::Leased<'_, Connection>> {
        self.readers.get()
    }
    #[cfg(not(feature = "pgch"))]
    fn read(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.db()
    }
    /// The main database for what an upload needs to know about its project (`memory::Memory`). On
    /// PostgreSQL it fails within seconds when the server is stuck, and with the lookup it queued behind.
    #[cfg(feature = "pgch")]
    fn lookup(&self) -> Result<pool::Leased<'_, Connection>> {
        self.lookup_asked(Instant::now())
    }
    #[cfg(feature = "pgch")]
    fn lookup_asked(&self, asked: Instant) -> Result<pool::Leased<'_, Connection>> {
        let answers = || {
            if remote::gave_up_since(asked) {
                let mut e = internal("the main database does not answer");
                e.2 = Some(2);
                return Err(e);
            }
            Ok(())
        };
        answers()?;
        let db = self.lookups.get()?;
        answers()?;
        Ok(db)
    }
    #[cfg(not(feature = "pgch"))]
    fn lookup(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.db()
    }
    #[cfg(not(feature = "pgch"))]
    fn lookup_asked(&self, _: Instant) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.db()
    }
    #[cfg(feature = "pgch")]
    fn store(&self) -> Result<remote::Lease> {
        Ok(remote::Lease::new(self.telemetry.guard().try_clone()?))
    }
    #[cfg(not(feature = "pgch"))]
    fn store(&self) -> Result<std::sync::MutexGuard<'_, telemetry::Connection>> {
        monitoring::TELEMETRY_POOL.lock(&self.telemetry)
    }
    /// Telemetry for a read. In the embedded builds it cannot write and waits for no writer; past
    /// `until` its statements fail with a 504.
    #[cfg(not(feature = "pgch"))]
    fn view(&self, until: Option<Instant>) -> Result<views::View<'_>> {
        views::view(&self.views, until)
    }
    #[cfg(feature = "pgch")]
    fn view(&self, until: Option<Instant>) -> Result<remote::Lease> {
        let db = self.telemetry.guard().try_clone()?;
        if let Some(until) = until {
            db.limit(until);
        }
        Ok(remote::Lease::new(db))
    }
    fn limit(&self, ip: IpAddr, path: &str, max: u32) -> Result<()> {
        self.limit_key(format!("{ip} {path}"), max, 60)
    }
    fn limit_key(&self, key: String, max: u32, seconds: u64) -> Result<()> {
        let mut limits = self.limiter.guard();
        let now = Instant::now();
        limits.retain(|_, (end, _)| *end > now);
        let (end, n) = limits
            .entry(key)
            .or_insert((now + Duration::from_secs(seconds), 0));
        if *n >= max {
            let remaining = (*end - now).as_secs_f64().ceil().max(1.) as u64;
            return Err(Error(
                429,
                format!("Too many requests, try again in {remaining}s"),
                Some(remaining),
            ));
        }
        *n += 1;
        Ok(())
    }
}
struct Call {
    project: Option<account::Project>,
    user: Option<auth::Identity>,
    audit: bool,
    sso_cookie: String,
    /// The Cookie header without the one of a pending sign-in.
    cookies: String,
    host: String,
    /// The address this request reached the server at (`origin::issuer`).
    base: String,
    ip: IpAddr,
    ingest_project: Option<ingest::Project>,
    country: String,
    method: String,
    path: String,
    query: Query,
    raw: String,
    tags: Vec<String>,
    visitor_filters: Vec<String>,
    timeframes: usize,
    token: String,
    body: Vec<u8>,
    gzip: bool,
    protobuf: bool,
    uid: String,
    form: bool,
    categorize: bool,
    no_store: std::sync::atomic::AtomicU8,
}
impl Call {
    fn no_store(&self, pragma: bool) {
        self.no_store
            .store(1 + pragma as u8, std::sync::atomic::Ordering::Relaxed);
    }
    fn user(&self) -> Result<&auth::Identity> {
        self.user.as_ref().ok_or_else(|| err(401, ""))
    }
    /// Whether the handler behind this request leaves the main database as it is.
    #[cfg(feature = "pgch")]
    fn reads(&self) -> bool {
        self.method == "GET"
            || matches!(
                self.path.as_str(),
                "pages" | "pages/for-issues" | "sdk-config/preview"
            )
            || self.path.starts_with("organizations/")
                && (self.path.ends_with("/overview/pages")
                    || self.path.ends_with("/overview/incidents"))
    }
    fn record(&self, app: &App, status: u16) {
        if self.audit
            && let Err(e) = auth::audit(app, self, status)
        {
            monitoring::capture_error("failed to record agent write", &e.1);
        }
    }

    fn run(&self, app: &App) -> Result<Response> {
        let route = (self.method.as_str(), self.path.as_str());
        let created = matches!(
            route,
            (
                "POST",
                "register"
                    | "oauth/register"
                    | "auth/finish-setup"
                    | "organizations"
                    | "setup-tokens"
                    | "projects/batch"
                    | "projects"
                    | "saved-filters"
                    | "personal-access-tokens"
                    | "synthetics/checks"
                    | "slos"
                    | "notification-rules"
                    | "notification-channels"
            )
        );
        let resource = self.path.split('/').next().unwrap_or_default();
        let created = matches!(route, ("POST", "sdk-config/rules" | "sdk-config/captures"))
            || (route.0 == "POST"
                && monitor::paging::agent(self).is_some_and(|(path, _)| {
                    matches!(
                        path,
                        "contact-methods"
                            | "organizations/:organizationId/teams"
                            | "organizations/:organizationId/schedules"
                            | "organizations/:organizationId/schedules/:scheduleId/overrides"
                            | "organizations/:organizationId/escalation-policies"
                    )
                }))
            || created
            || (route.0 == "POST"
                && matches!(
                    resource,
                    "post-mortems" | "dashboards" | "dashboard-templates"
                ));
        let value = match route {
            ("GET", p) if p.starts_with("status/") => return monitor::status::public(app, self),
            ("GET" | "POST", p) if p.starts_with("ack/") => {
                monitor::paging::ack_link(app, self, &p[4..])?
            }
            ("GET", "setup/session" | "setup/plan") | ("PUT", "setup/plan") => {
                setup::session(app, self)?
            }
            ("POST", "otel/v1/opamp") => return sdk::poll(app, self),
            ("GET", path) if path.starts_with("embedded-dashboards/") => {
                dashboards::embed::read(app, self)?
            }
            ("GET", path) if path == "email-preview" || path.starts_with("email-preview/") => {
                return monitor::mail::preview(self);
            }
            ("GET", "auth/providers") => sso::list(app),
            ("GET", path)
                if path.starts_with("auth/start/") || path.starts_with("auth/callback/") =>
            {
                return sso::browser(app, self);
            }
            (_, path)
                if (matches!(path, "login" | "register" | "forgot-password")
                    || path.starts_with("password-reset/"))
                    && !sso::password_enabled() =>
            {
                return Err(err(
                    403,
                    "Password login is disabled. Please use SSO to sign in.",
                ));
            }
            ("GET", "health/deep") => return overview::health(app, self),
            // Go does not register it there.
            ("GET", "has-organizations") if cloud_mode() => return Err(err(404, "Not found")),
            ("GET", "has-organizations") => {
                json!({"hasOrganizations":app.read()?.prepare_cached("SELECT 1 FROM organizations")?.exists([])?})
            }
            ("POST", "forgot-password") => recovery::reset(app, self)?,
            ("POST" | "GET", p) if p.starts_with("password-reset/") => recovery::reset(app, self)?,
            (_, p)
                if p.starts_with("invitations/")
                    || p == "me/invitations"
                    || p.starts_with("me/invitations/") =>
            {
                return recovery::accept(app, self);
            }
            ("POST", "login" | "register") => auth::login(app, self)?,
            ("POST", "oauth/register") => return oauth::register(app, self),
            ("POST", "auth/device/authorize") => device::start(app, self)?,
            ("POST", "auth/token" | "auth/device/token" | "auth/logout") => auth::grant(app, self)?,
            (
                "POST",
                "report"
                | "recordings"
                | "profiles/ingest"
                | "otel/v1development/profiles"
                | "otel/v1/logs"
                | "otel/v1/metrics"
                | "otel/v1/traces",
            ) => {
                let result = ingest::export(app, self);
                if matches!(result, Err(Error(500, ..))) {
                    app.health
                        .failures
                        .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                }
                return result;
            }
            _ => {
                let user = self.user()?;
                if matches!(self.method.as_str(), "GET" | "POST")
                    && let Some((_, log, endpoint)) = query::route(&self.path)
                {
                    let project = account::access(app, self, user.id)?;
                    return match query::api(app, self, &project.id, log, endpoint) {
                        Ok(v) => Ok(Json(v).into_response()),
                        Err(e) if !log => Ok(prometheus_error(e)),
                        Err(e) => Err(e),
                    };
                }
                match route {
                    ("POST", "setup-tokens" | "projects/batch") | ("GET", "setup/drafts") => {
                        setup::dashboard(app, self, user.id)?
                    }
                    ("POST", path) if path.starts_with("setup/drafts/") => {
                        setup::dashboard(app, self, user.id)?
                    }
                    ("GET", "oauth/client") | ("POST", "oauth/approve" | "oauth/deny") => {
                        oauth::consent(app, self, user.id)?
                    }
                    ("GET", "device") | ("POST", "device/approve" | "device/deny") => {
                        device::consent(app, self, user.id)?
                    }
                    ("POST", p) if p.starts_with("distributed-traces/") => {
                        details::distributed(app, self, user.id)?
                    }
                    _ if overview::org_path(self) => overview::organization(app, self, user.id)?,
                    ("GET", "metrics/discover/org") => metrics::organization(app, self, user.id)?,
                    ("GET", "personal-access-tokens") => tokens::list(app, user.id)?,
                    ("GET", "me/agent-connections") => tokens::connections(app, user.id)?,
                    ("POST", "personal-access-tokens") if user.kind == "session" => {
                        tokens::create(app, self, user)?
                    }
                    ("DELETE", p) if p.starts_with("personal-access-tokens/") => {
                        tokens::revoke(app, self, user.id)?
                    }
                    ("GET", "projects") => {
                        Value::Array(account::projects(&*app.read()?, user.id, &self.base)?)
                    }
                    ("POST", "auth/finish-setup" | "organizations") => {
                        sso::create(app, self, user.id)?
                    }
                    ("GET", "me/login-bundle") => {
                        account::bundle(&*app.read()?, user.id, &self.base)?
                    }
                    ("GET", "me/preferences")
                    | ("PUT", "me/preferences/span-viewer" | "me/preferences/language") => {
                        account::preferences(app, self, user.id)?
                    }
                    _ if monitor::status::route(self) => {
                        overview::incidents(app, self, user.id)?;
                        return monitor::status::handle(app, self, user);
                    }
                    _ if monitor::paging::agent(self).is_some()
                        || matches!(
                            route,
                            ("POST", "pages/bulk-resolve" | "pages/bulk-acknowledge")
                        ) =>
                    {
                        match monitor::paging::handle(app, self, user)? {
                            Ok(value) => value,
                            Err(conflict) => {
                                return Ok((StatusCode::CONFLICT, Json(conflict)).into_response());
                            }
                        }
                    }
                    (_, p)
                        if p.starts_with("organizations/")
                            && p.split('/').nth(2) == Some("invitations") =>
                    {
                        return recovery::admin(app, self, user.id);
                    }
                    ("GET" | "PUT" | "DELETE", p) if p.starts_with("organizations/") => {
                        members::handle(app, self, user.id)?
                    }
                    _ if matches!(resource, "dashboard-templates" | "dashboards")
                        && dashboards::unscoped(app, self, user.id)
                        && !(user.kind != "session"
                            && documents::agent(self).is_some_and(|r| r.1)) =>
                    {
                        let mut db = app.serve(self)?;
                        let tx = db.transaction()?;
                        let result = dashboards::handle(
                            &tx,
                            self,
                            None,
                            user,
                            &self.path.split('/').collect::<Vec<_>>(),
                        )?;
                        tx.commit()?;
                        result
                    }
                    _ => {
                        let project = account::access(app, self, user.id)?;
                        match route {
                            ("POST", path)
                                if path.starts_with("dashboards/")
                                    && path.ends_with("/embed-token") =>
                            {
                                dashboards::embed::issue(
                                    app,
                                    self,
                                    &project,
                                    path[11..].trim_end_matches("/embed-token"),
                                )?
                            }

                            _ if matches!(
                                resource,
                                "dashboards"
                                    | "dashboard-templates"
                                    | "starred-widgets"
                                    | "post-mortems"
                            ) =>
                            {
                                documents::handle(app, self, &project, user)?
                            }
                            ("GET", "synthetics/output" | "synthetics/screenshot") => {
                                return monitor::runner::artifact(&project.id, self);
                            }
                            _ if monitor::route(self).is_some() => {
                                monitor::handle(app, self, &project, user)?
                            }
                            ("POST", "personal-access-tokens") => tokens::create(app, self, user)?,
                            ("POST", "projects/source-map-token") => {
                                if project.readonly {
                                    return Err(err(403, "Access denied"));
                                }
                                let token = Uuid::new_v4().simple().to_string();
                                let db = app.db()?;
                                db.execute(
                                    "UPDATE projects SET source_map_token=? WHERE id=?",
                                    params![token, project.id],
                                )?;
                                changed(&db, "project_cache_changed", &project.id)?;
                                json!({"sourceMapToken":token})
                            }
                            ("PUT" | "DELETE", "projects") => {
                                account::edit(app, self, &project, user.id)?
                            }
                            ("POST", "projects") => {
                                account::create(app, self, user.id, project.org)?
                            }
                            ("GET" | "POST", "saved-filters") => {
                                filters::handle(app, self, &project, user.id)?
                            }
                            ("PUT" | "DELETE", p) if p.starts_with("saved-filters/") => {
                                filters::handle(app, self, &project, user.id)?
                            }
                            (
                                "POST",
                                "exception-stack-traces/archive"
                                | "exception-stack-traces/unarchive",
                            ) => issues::archive(app, self, &project, user)?,
                            ("POST", p) if issues::read_path(p) => {
                                issues::read(app, self, &project.id)?
                            }
                            ("GET", "visitor-paths") => {
                                sessions::visitor::query(app, self, &project.id)?
                            }
                            ("GET", "dashboard/overview") => overview::home(app, &project.id)?,
                            (
                                "GET",
                                "dashboard"
                                | "metrics/application"
                                | "metrics/stats"
                                | "metrics/server",
                            )
                            | ("POST", "stats") => overview::metrics(app, self, &project.id)?,
                            _ if profiles::agent(self) || route == ("POST", "profiles/pprof") => {
                                return profiles::query(app, self, &project.id);
                            }
                            _ if ai::read(self) => ai::handle(app, self, &project.id)?,
                            _ if resource == "slos" => slo::handle(app, self, &project, user)?,
                            _ if resource == "sdk-config" => {
                                sdk::handle(app, self, &project, user)?
                            }
                            _ if resource == "sessions" => {
                                sessions::handle(app, self, &project.id)?
                            }
                            _ if details::read(self) && resource != "sessions" => {
                                details::handle(app, self, &project.id)?
                            }
                            ("POST", "spans/search" | "spans/distribution" | "spans/series") => {
                                spans::search(app, self, &project)?
                            }
                            ("GET", path) if path.starts_with("otel/spans/") => {
                                return spans::raw(app, self, &project.id);
                            }
                            ("GET", path) if path.starts_with("spans/traces/") => {
                                spans::graph(app, self, &project)?
                            }
                            ("POST", "endpoints/grouped" | "tasks/grouped") => {
                                groups::list(app, self, &project.id)?
                            }
                            (
                                "POST",
                                "logs"
                                | "logs/histogram"
                                | "logs/attribute-distribution"
                                | "logs/attribute-series",
                            ) => logs::query(app, self, &project)?,
                            ("PUT", "metrics/registry") => metrics::update(app, self, &project)?,
                            ("POST", "metrics/exemplars") => {
                                metrics::exemplars(app, self, &project.id)?
                            }
                            ("POST", "metrics/query") => metrics::query(app, self, &project.id)?,
                            (
                                "GET",
                                "metrics/discover"
                                | "metrics/discover/tags"
                                | "metrics/discover/instances",
                            ) => metrics::discover(app, self, &project.id)?,
                            ("POST" | "GET", "endpoints/slow") => {
                                account::slow(app, self, &project)?
                            }
                            _ => return Err(err(404, "")),
                        }
                    }
                }
            }
        };
        Ok((
            if created {
                StatusCode::CREATED
            } else {
                StatusCode::OK
            },
            Json(value),
        )
            .into_response())
    }
}

async fn process(app: Arc<App>, ip: IpAddr, req: Request) -> Result<Response> {
    let path = req.uri().path();
    if req.method() == "OPTIONS" && routes::cors(path).is_some() {
        return Ok(StatusCode::NO_CONTENT.into_response());
    }
    if req.method() == "GET" {
        match path {
            "/health" => return Ok("OK".into_response()),
            "/version" => return Ok(Json(json!({"version":"0.0.1"})).into_response()),
            _ => {}
        }
    }
    if let Some(to) = routes::trailing_slash(req.method().as_str(), path) {
        return Ok(routes::redirect(&req, &to));
    }
    if (path.starts_with("/mcp") || path.starts_with("/.well-known/"))
        && routes::site(req.method().as_str(), path)
    {
        return mcp::handle(app, req).await;
    }
    if !req.uri().path().starts_with("/api/") {
        if env::var("API_ONLY").as_deref() == Ok("true") {
            return Err(err(404, "Not found"));
        }
        return frontend::handle(app, req).await;
    }
    let has_ext = ext::has_routes();
    if req.method() == "OPTIONS" && !has_ext {
        return Err(err(404, "Not found"));
    }
    // gin routes Go's URL.Path, the request path with its escapes decoded, whole.
    let decoded = match req.extensions().get::<http1::Target>() {
        Some(t) => String::from_utf8_lossy(&t.url.path).into_owned(),
        None => unescape_path(path).unwrap_or_default(),
    };
    let Some(route) = routes::pattern(req.method().as_str(), decoded.get(4..).unwrap_or_default())
    else {
        return if has_ext {
            ext::handle_route(app, ip, req).await
        } else {
            routes::redirect_or_missing(&req)
        };
    };
    let (parts, body) = req.into_parts();
    let path = decoded.strip_prefix("/api/").ok_or(err(404, ""))?;
    let ingest = matches!(
        path,
        "report"
            | "recordings"
            | "profiles/ingest"
            | "otel/v1development/profiles"
            | "otel/v1/logs"
            | "otel/v1/metrics"
            | "otel/v1/traces"
    );
    let poll = path == "otel/v1/opamp";
    let method = parts.method.as_str();
    if let Some(max) = routes::ip_limit(method, route)
        && let Err(e) = app.limit(ip, &format!("{method} {route}"), max)
    {
        return Ok(e.into_response());
    }
    let max = match path {
        "login"
        | "register"
        | "forgot-password"
        | "auth/device/authorize"
        | "oauth/register"
        | "auth/token"
        | "auth/device/token"
        | "auth/logout" => 65536,
        _ if method == "POST"
            && matches!(
                route,
                "/invitations/:token/accept" | "/password-reset/:token"
            ) =>
        {
            65536
        }
        "otel/v1/opamp" => 65536,
        "metrics/query" | "metrics/exemplars" => 256 * 1024,
        "report" => app.report_limit.saturating_mul(2),
        "recordings" | "profiles/ingest" => app.report_limit,
        _ if ingest => 10 * 1024 * 1024,
        _ => 8 * 1024 * 1024,
    };
    let header = |k: &str| {
        parts
            .headers
            .get(k)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
    };
    let content = header("content-type");
    let mut token = header("authorization")
        .strip_prefix("Bearer ")
        .unwrap_or_default()
        .to_owned();
    if query::route(path).is_some()
        && let Some((scheme, basic)) = header("authorization").split_once(' ')
        && scheme.eq_ignore_ascii_case("Basic")
    {
        use base64::Engine;
        if let Ok(buf) = base64::engine::general_purpose::STANDARD.decode(basic)
            && let Ok(pair) = std::str::from_utf8(&buf)
            && let Some((_, password)) = pair.split_once(':')
        {
            token = password.to_owned();
        }
    }
    if parts.method == "POST" && (path == "runners/poll" || path.starts_with("runners/results/")) {
        monitor::runner::authorize(&token)?;
        let limit = if path == "runners/poll" { max } else { 6 << 20 };
        let data = body::read(body, path, limit, false).await?;
        return monitor::runner::handle(
            app,
            path,
            header("x-traceway-runner-name"),
            header("x-traceway-runner-version"),
            &data,
        )
        .await;
    }
    if matches!(path, "sourcemaps/upload" | "symbols/upload") && parts.method == "POST" {
        return tokio::time::timeout(
            Duration::from_secs(1800),
            symbols::upload(app, Request::from_parts(parts, body), token),
        )
        .await
        .map_err(|_| err(408, "request body timeout"))?;
    }
    let ingest_project = if ingest || poll {
        let app = app.clone();
        let credential = token.clone();
        // A request that waits for the main database holds a thread, and there are few sessions to wait
        // for, so a flood of uploads queues here, where it costs none.
        static TURNS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(12);
        let asked = Instant::now();
        let turn = TURNS.acquire().await.map_err(internal)?;
        match crate::blocking(move || {
            let _turn = turn;
            ingest::authorize(&app, &credential, asked)
        })
        .await?
        {
            Ok(project) => Some(project),
            Err(error) => return Err(error),
        }
    } else {
        None
    };
    let client = path == "otel/v1/metrics" && ingest_project.as_ref().is_some_and(|p| p.client);
    let max = if client { 65536 } else { max };
    let prefetch = if ingest && !client {
        app.gate.prefetch(
            header("content-length"),
            if path == "report" {
                app.report_limit
            } else {
                max
            },
        )
    } else {
        None
    };
    let gate = if client {
        Some(&app.client_slots)
    } else if poll {
        Some(&app.polls)
    } else if ingest && prefetch.is_none() {
        Some(&app.gate)
    } else {
        None
    };
    let mut permit = if let Some(gate) = gate {
        match gate.acquire().await {
            Ok(slot) => Some(slot),
            Err(error) => return Err(error),
        }
    } else {
        None
    };
    let raw_query = http1::raw_query(&parts).into_owned();
    let query = http1::url::parse_query(&raw_query);
    let mut call = Call {
        project: None,
        user: None,
        audit: false,
        sso_cookie: header("cookie")
            .split(';')
            .find_map(|s| s.trim().strip_prefix(sso::COOKIE)?.strip_prefix('='))
            .unwrap_or_default()
            .into(),
        cookies: header("cookie")
            .split(';')
            .map(str::trim)
            .filter(|s| s.split('=').next() != Some(sso::COOKIE))
            .collect::<Vec<_>>()
            .join("; "),
        host: header("host").into(),
        base: origin::issuer(&app.url, &parts.headers),
        country: if ingest {
            client_metrics::country(header, ip)
        } else {
            String::new()
        },
        ingest_project,
        ip,
        method: parts.method.to_string(),
        path: path.into(),
        timeframes: query.iter().filter(|(k, _)| k == "timeframe").count(),
        visitor_filters: query
            .iter()
            .filter(|(k, _)| k == "filter")
            .map(|(_, v)| v.clone())
            .collect(),
        tags: query
            .iter()
            .filter(|(k, _)| k == "tag")
            .map(|(_, v)| v.clone())
            .collect(),
        query: query.into_iter().rev().collect(),
        raw: raw_query,
        token,
        body: Vec::new(),
        gzip: if matches!(path, "report" | "recordings" | "profiles/ingest") {
            header("content-encoding") == "gzip"
        } else {
            header("content-encoding").eq_ignore_ascii_case("gzip")
        },
        uid: header("opamp-instance-uid").into(),
        protobuf: if poll {
            content.split(';').next() == Some("application/x-protobuf")
        } else {
            content.contains("application/x-protobuf") || content.contains("application/protobuf")
        },
        categorize: header("x-loki-response-encoding-flags")
            .split(',')
            .any(|s| s.trim() == "categorize-labels"),
        form: content.starts_with("application/x-www-form-urlencoded"),
        no_store: Default::default(),
    };
    if let Some(policy) = auth::policy(&call) {
        let app = app.clone();
        call = match crate::blocking(move || {
            let authorized = auth::guard(&app, &mut call, policy).and_then(|_| {
                if let Some((max, seconds)) = routes::user_limit(&call.method, route) {
                    app.limit_key(
                        format!("{} {} {route}", call.user()?.id, call.method),
                        max,
                        seconds,
                    )?;
                }
                Ok(())
            });
            if let Err(e) = authorized {
                call.record(&app, e.0);
                return Err(e);
            }
            Ok(call)
        })
        .await?
        {
            Ok(c) => c,
            Err(e) => {
                return Ok(error_response(query::route(path).map(|(_, log, _)| log), e));
            }
        };
    }
    // Go parses a query API's form itself, and a GET has no form body to read.
    let protocol = query::route(path).map(|(_, log, _)| log);
    let mut cut = None;
    // OpAMP refuses the content type and the project before it reads the body.
    let refused_poll =
        poll && !(call.protobuf && call.ingest_project.as_ref().is_some_and(|p| p.client));
    if !(method == "GET" && protocol.is_some() || refused_poll) {
        let reading = monitoring::start_span("ingest.read_body").filter(|_| prefetch.is_some());
        let started = Instant::now();
        let read = body::read_cut(body, path, max, ingest)
            .await
            .and_then(|(data, reason)| {
                let Some(reason) = reason else {
                    return Ok(data);
                };
                // UseSetupAuth answers before Transactional reads the body.
                let setup = path == "setup/plan";
                let header = if ingest && call.gzip {
                    match profiles::gunzip(&data, 0) {
                        Err((true, e)) if e == "EOF" || e == "unexpected EOF" => {
                            Some(reason.clone())
                        }
                        Err((true, e)) => Some(e),
                        _ => None,
                    }
                } else {
                    None
                };
                Err(
                    if routes::buffered(method, route) && !setup || prefetch.is_some() {
                        err(400, "Could not read request body")
                    } else if let Some(e) = header {
                        if path.starts_with("otel/") {
                            err(400, &format!("failed to create gzip reader: {e}"))
                        } else {
                            err(400, "Invalid gzip")
                        }
                    } else if path == "profiles/ingest" {
                        err(400, "failed to read request body")
                    } else if ingest {
                        err(400, &reason)
                    } else if protocol.is_some() {
                        invalid()
                    } else {
                        cut = Some(reason);
                        return Ok(data);
                    },
                )
            });
        if let Some(span) = reading {
            span.end();
            if let Ok(bytes) = &read {
                let network = started.elapsed().as_millis().to_string();
                monitoring::request_attr("ingest.body.prefetched", "true");
                monitoring::request_attr("ingest.body.wire_bytes", &bytes.len().to_string());
                monitoring::request_attr("ingest.body.network_ms", &network);
                monitoring::max(
                    "traceway.ingest.body.network_ms",
                    started.elapsed().as_millis() as f64,
                    &[],
                );
            }
        }
        if ingest && let Err(e) = &read {
            let reason = match e.0 {
                413 => "body_too_large",
                408 | 503 => "body_too_slow",
                _ => "client_aborted",
            };
            monitoring::request_attr("ingest.rejection_reason", reason);
            monitoring::request_attr("ingest.content_length", header("content-length"));
            monitoring::count("traceway.ingest.body_rejected", 1, &[("reason", reason)]);
        }
        call.body = match read {
            Ok(bytes) => bytes,
            Err(e) => {
                if call.audit {
                    let status = e.0;
                    crate::blocking(move || call.record(&app, status)).await?;
                }
                if e.0 == 413 && protocol == Some(false) {
                    return Ok(prometheus_error(err(413, "the request body is too large")));
                }
                if e.0 == 413 && protocol.is_some() {
                    return Err(err(413, "the request body is too large"));
                }
                return Err(e);
            }
        };
    }
    if prefetch.is_some() {
        permit = Some(app.gate.acquire().await?);
    }
    if matches!(path, "auth/token" | "auth/device/token")
        && let Err(e) = app.limit(ip, "auth/token", 60)
    {
        if auth::parameters(&call).is_ok_and(|q| auth::is_device(&q)) {
            return Err(err(400, "slow_down"));
        }
        return Err(e);
    }
    // Hold the permit in the blocking task even if the HTTP client disconnects.
    // The self-monitoring exporter still needs this listener during shutdown.
    let own_export = path.starts_with("otel/v1/")
        && app
            .reporter
            .as_ref()
            .is_some_and(|r| r.own_export(&parts.headers));
    let accepted = if ingest && !own_export {
        Some(
            app.draining
                .clone()
                .try_read_owned()
                .ok()
                .filter(|v| !**v)
                .ok_or_else(|| err(503, "server shutting down, retry later"))?,
        )
    } else {
        None
    };
    let stopped_early = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let stopped = stopped_early.clone();
    let result = crate::blocking(move || {
        let _permit = (permit, prefetch, accepted);
        let short = cut.is_some();
        let (result, reached) = gobind::with_cut(cut, || call.run(&app));
        stopped.store(short && !reached, std::sync::atomic::Ordering::Relaxed);
        call.record(
            &app,
            result
                .as_ref()
                .map_or_else(|e| e.0, |r| r.status().as_u16()),
        );
        let no_store = call.no_store.into_inner();
        if no_store == 0 {
            return result;
        }
        let mut response = result.unwrap_or_else(|e| error_response(None, e));
        let h = response.headers_mut();
        h.insert("cache-control", "no-store".parse().unwrap());
        if no_store == 2 {
            h.insert("pragma", "no-cache".parse().unwrap());
        }
        Ok(response)
    })
    .await?;
    if stopped_early.load(std::sync::atomic::Ordering::Relaxed) {
        http1::stop_before_short_end();
    }
    result
}

/// Go's `url.PathUnescape`, with invalid UTF-8 read as U+FFFD; `None` for a malformed escape.
fn unescape_path(path: &str) -> Option<String> {
    let b = path.as_bytes();
    let (mut out, mut i) = (Vec::with_capacity(b.len()), 0);
    while i < b.len() {
        if b[i] == b'%' {
            let hex = std::str::from_utf8(b.get(i + 1..i + 3)?).ok()?;
            out.push(
                u8::from_str_radix(hex, 16)
                    .ok()
                    .filter(|_| !hex.starts_with('+'))?,
            );
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    Some(String::from_utf8_lossy(&out).into_owned())
}

/// Blocking work under the caller's span whose panic, reported once by the panic hook, unwinds
/// into the awaiting request, so `recovered` answers it.
async fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> Result<T> {
    let client = http1::client();
    match monitoring::blocking(move || http1::serving(client, f)).await {
        Ok(value) => Ok(value),
        Err(e) => match e.try_into_panic() {
            Ok(payload) => std::panic::resume_unwind(payload),
            Err(e) => Err(internal(e)),
        },
    }
}

/// gin.Recovery: a panicking handler answers 500 with no body and the connection keeps serving.
async fn recovered(future: impl std::future::Future<Output = Response>) -> Response {
    use futures_util::FutureExt;
    match std::panic::AssertUnwindSafe(future).catch_unwind().await {
        Ok(response) => response.map(|body| axum::body::Body::new(body::Recovered(body))),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

/// An error of the Prometheus API's own handlers, in its response struct's order; the
/// middleware's errors before them are a sorted map (`error_response`).
fn prometheus_error(e: Error) -> Response {
    let kind = match e.0 {
        400 | 413 => "bad_data",
        422 => "execution",
        499 => "canceled",
        503 => "timeout",
        _ => "internal",
    };
    (
        StatusCode::from_u16(e.0).unwrap(),
        Json(json!({"status":"error","errorType":kind,"error":e.1})),
    )
        .into_response()
}

fn error_response(protocol: Option<bool>, mut e: Error) -> Response {
    if protocol.is_some() && e.1.is_empty() {
        e.1 = StatusCode::from_u16(e.0)
            .ok()
            .and_then(|s| s.canonical_reason())
            .unwrap_or_default()
            .into();
    }
    match protocol {
        Some(false) => {
            let kind = match e.0 {
                404 => "not_found",
                401 => "unauthorized",
                403 => "forbidden",
                503 => "unavailable",
                500.. => "internal",
                _ => "bad_data",
            };
            (
                StatusCode::from_u16(e.0).unwrap(),
                Json(json!({"error":e.1,"errorType":kind,"status":"error"})),
            )
                .into_response()
        }
        Some(true) => (StatusCode::from_u16(e.0).unwrap(), e.1).into_response(),
        None => e.into_response(),
    }
}

async fn handle(app: Arc<App>, req: Request) -> Response {
    let peer = req
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map_or(SocketAddr::from(([127, 0, 0, 1], 0)), |c| c.0);
    let protocol = req
        .uri()
        .path()
        .strip_prefix("/api/")
        .and_then(query::route)
        .map(|(_, log, _)| log);
    let frameable = req.uri().path().starts_with("/api/status/")
        || req.uri().path().starts_with("/status/")
        || req.uri().path() == "/embed/dashboard";
    let poll = req.uri().path() == "/api/otel/v1/opamp";
    let upload = matches!(
        req.uri().path(),
        "/api/sourcemaps/upload" | "/api/symbols/upload"
    );
    let cors = routes::cors(req.uri().path()).filter(|m| m.contains(req.method().as_str()));
    let ingest = req.uri().path().starts_with("/api/otel/")
        || matches!(
            req.uri().path(),
            "/api/report" | "/api/recordings" | "/api/profiles/ingest"
        );
    let method = req.method().clone();
    let client = app.proxies.client(peer.ip().to_canonical(), req.headers());
    let span = app
        .reporter
        .as_ref()
        .and_then(|r| r.request(&req, peer, client));
    let started = Instant::now();
    let route = match req.uri().path().strip_prefix("/api") {
        // The pattern: a path can carry a token.
        Some(path) => routes::pattern(method.as_str(), path).map(|r| format!("/api{r}")),
        None => Some(req.uri().path().to_owned()),
    };
    let connection = http1::client();
    if let Some(connection) = &connection {
        connection.failed(None);
    }
    let ingest_route = monitoring::INGEST_ROUTES
        .contains(&req.uri().path())
        .then(|| req.uri().path().to_owned());
    let mut res = recovered(monitoring::scoped(span.clone(), async {
        process(app.clone(), client, req)
            .await
            .unwrap_or_else(|e| error_response(protocol, e))
    }))
    .await;
    if let Some(r) = &app.reporter {
        if let Some(route) = ingest_route {
            monitoring::ingest_outcome(&route, res.status().as_u16(), started.elapsed());
        }
        if let Some(s) = span {
            res = r.record(s, res);
        }
    }
    let status = res.status();
    if status.is_server_error()
        && let Some(cause) = connection.and_then(|c| c.failed(None))
    {
        monitoring::log_local(&format!(
            "ERROR: {method} {} answered {} after {} ms: {cause}",
            route.as_deref().unwrap_or("/api/*"),
            status.as_u16(),
            started.elapsed().as_millis()
        ));
    }
    if res.extensions().get::<routes::Bare>().is_some() {
        return res;
    }
    let h = res.headers_mut();
    if frameable {
        if !h.contains_key("content-security-policy") {
            h.insert(
                "content-security-policy",
                "base-uri 'self'; form-action 'self'".parse().unwrap(),
            );
        }
    } else if !h.contains_key("content-security-policy") {
        h.insert("x-frame-options", "DENY".parse().unwrap());
        h.insert(
            "content-security-policy",
            "frame-ancestors 'none'; base-uri 'self'; form-action 'self'"
                .parse()
                .unwrap(),
        );
    }
    h.insert(
        "referrer-policy",
        "strict-origin-when-cross-origin".parse().unwrap(),
    );
    h.insert("x-content-type-options", "nosniff".parse().unwrap());
    if let Some(methods) = cors {
        h.insert("access-control-allow-origin", "*".parse().unwrap());
        h.insert("access-control-allow-methods", methods.parse().unwrap());
        h.insert("access-control-allow-headers","Authorization, Content-Type, Accept, Mcp-Session-Id, Mcp-Protocol-Version, Last-Event-ID".parse().unwrap());
        h.insert("access-control-max-age", "600".parse().unwrap());
        if methods.contains("DELETE") {
            h.insert(
                "access-control-expose-headers",
                "Mcp-Session-Id, WWW-Authenticate".parse().unwrap(),
            );
        }
    }
    let timeout = status == 503 && protocol == Some(false);
    if (status == 429 || status == 503) && !timeout && !h.contains_key("retry-after") {
        h.insert(
            "retry-after",
            (if status == 503 && (upload || ingest && !poll) {
                "2"
            } else {
                "60"
            })
            .parse()
            .unwrap(),
        );
    }
    if ingest && matches!(method.as_str(), "POST" | "OPTIONS") {
        h.insert("access-control-allow-origin", "*".parse().unwrap());
        h.insert(
            "access-control-allow-methods",
            "POST, OPTIONS".parse().unwrap(),
        );
        h.insert(
            "access-control-allow-headers",
            if poll {
                "Content-Type, Content-Encoding, Authorization, OpAMP-Instance-UID"
            } else {
                "Content-Type, Content-Encoding, Authorization"
            }
            .parse()
            .unwrap(),
        );
        h.insert(
            "access-control-expose-headers",
            "Retry-After".parse().unwrap(),
        );
        h.insert("access-control-max-age", "7200".parse().unwrap());
    }
    res
}

// Like Go's net.Listen(":port"): one dual-stack socket, IPv4-only where IPv6 is unavailable. It takes
// no connection before `open`: while the server migrates, a client is refused and tries another
// instance or comes back, instead of waiting for an answer.
fn reserve(port: u16) -> std::io::Result<std::net::TcpListener> {
    use std::os::fd::{AsRawFd, FromRawFd};
    let socket = |family| unsafe {
        libc::socket(
            family,
            libc::SOCK_STREAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
            0,
        )
    };
    let mut fd = socket(libc::AF_INET6);
    let v6 = fd >= 0;
    if !v6 {
        fd = socket(libc::AF_INET);
    }
    if fd < 0 {
        return Err(std::io::Error::last_os_error());
    }
    // SAFETY: a new descriptor nothing else owns.
    let socket = unsafe { std::net::TcpListener::from_raw_fd(fd) };
    let check = |result: libc::c_int| {
        if result < 0 {
            Err(std::io::Error::last_os_error())
        } else {
            Ok(())
        }
    };
    let set = |level, name, value: libc::c_int| {
        check(unsafe {
            libc::setsockopt(
                socket.as_raw_fd(),
                level,
                name,
                (&value as *const libc::c_int).cast(),
                std::mem::size_of::<libc::c_int>() as libc::socklen_t,
            )
        })
    };
    set(libc::SOL_SOCKET, libc::SO_REUSEADDR, 1)?;
    if v6 {
        set(libc::IPPROTO_IPV6, libc::IPV6_V6ONLY, 0)?;
        let mut addr: libc::sockaddr_in6 = unsafe { std::mem::zeroed() };
        addr.sin6_family = libc::AF_INET6 as libc::sa_family_t;
        addr.sin6_port = port.to_be();
        check(unsafe {
            libc::bind(
                socket.as_raw_fd(),
                (&addr as *const libc::sockaddr_in6).cast(),
                std::mem::size_of::<libc::sockaddr_in6>() as libc::socklen_t,
            )
        })?;
    } else {
        let mut addr: libc::sockaddr_in = unsafe { std::mem::zeroed() };
        addr.sin_family = libc::AF_INET as libc::sa_family_t;
        addr.sin_port = port.to_be();
        check(unsafe {
            libc::bind(
                socket.as_raw_fd(),
                (&addr as *const libc::sockaddr_in).cast(),
                std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
            )
        })?;
    }
    Ok(socket)
}

fn open(socket: std::net::TcpListener) -> std::io::Result<tokio::net::TcpListener> {
    use std::os::fd::AsRawFd;
    if unsafe { libc::listen(socket.as_raw_fd(), 1024) } < 0 {
        return Err(std::io::Error::last_os_error());
    }
    tokio::net::TcpListener::from_std(socket)
}

// Go's goroutine stacks grow to 1 GB, so nesting Go reads (10000-deep JSON, a 16 KB query of
// parentheses) never overflows it. Every thread here gets room for the same.
const STACK: usize = 256 << 20;

// A request holds a thread while it waits for a database, so there are more of them than ClickHouse
// connections and the statements waiting for one: pages that need no ClickHouse keep answering.
const BLOCKING: usize = 4096;

/// Half of what the cgroup allows is left to the threads that requests start and to its other processes.
fn blocking_threads() -> usize {
    let own = std::fs::read_to_string("/proc/self/cgroup").unwrap_or_default();
    let own = own.lines().find_map(|l| l.strip_prefix("0::/"));
    std::path::Path::new("/sys/fs/cgroup")
        .join(own.unwrap_or_default())
        .ancestors()
        .filter_map(|dir| std::fs::read_to_string(dir.join("pids.max")).ok())
        .filter_map(|limit| limit.trim().parse::<usize>().ok())
        .fold(BLOCKING, |n, limit| n.min(limit / 2))
        .max(1)
}

// glibc keeps what the threads of finished requests freed, under load more than the server uses.
#[cfg(target_env = "gnu")]
fn return_freed_memory() -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("freed-memory".into())
        .spawn(|| {
            loop {
                std::thread::sleep(Duration::from_secs(10));
                // SAFETY: no arguments to get wrong, and it locks each heap it works on.
                unsafe { libc::malloc_trim(0) };
            }
        })?;
    Ok(())
}

pub fn run(extensions: Extensions) -> anyhow::Result<()> {
    // SAFETY: no other thread exists yet.
    unsafe { dotenv::load() };
    if env::var("RUST_MIN_STACK")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .is_none_or(|n| n < STACK)
    {
        // Safety: no other thread exists yet.
        unsafe { env::set_var("RUST_MIN_STACK", STACK.to_string()) }
    }
    let startup = ext::install(extensions);
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .thread_stack_size(STACK)
        .max_blocking_threads(blocking_threads())
        .build()?
        .block_on(run_async(startup))
}
async fn run_async(startup: Vec<ext::PostStartupHook>) -> anyhow::Result<()> {
    let reporter = monitoring::Reporter::start();
    let result = serve(reporter, startup).await;
    if let Err(e) = &result
        && monitoring::enabled()
    {
        // Go's exitOnMisconfiguration: the reason reaches self-monitoring before the exit.
        monitoring::fatal(&format!("FATAL: {e}"));
        monitoring::stop(Duration::from_secs(5));
    }
    result
}
/// An empty SQLITE_PATH is an unset one, as in the environment reference. SQLite itself takes it for a
/// temporary database, deleted at exit.
#[cfg(not(feature = "pgch"))]
fn sqlite_path() -> String {
    env::var("SQLITE_PATH")
        .ok()
        .filter(|path| !path.is_empty())
        .unwrap_or_else(|| "traceway.db".into())
}
async fn serve(
    reporter: Option<monitoring::Reporter>,
    startup: Vec<ext::PostStartupHook>,
) -> anyhow::Result<()> {
    let proxies = proxies::Proxies::from_env()?;
    symbols::check_settings()?;
    let secret = env::var("JWT_SECRET").map_err(|_| {
        anyhow::anyhow!("JWT_SECRET is required: set a unique value of at least 32 bytes")
    })?;
    monitoring::blocking(storage::init).await??;
    anyhow::ensure!(
        secret.len() >= 32
            && !matches!(
                hex::encode(Sha256::digest(&secret)).as_str(),
                "87710a3651ef56a2d43bfaafce1ee73dc8228c3c071788c8165bcf313e873127"
                    | "e7e45a50bcc0f78bf9cf470d4600937c1eeb0bda41d7eba67e3951a536f39221"
            ),
        "JWT_SECRET must be unique and at least 32 bytes"
    );
    #[cfg(not(feature = "pgch"))]
    let path = sqlite_path();
    let ports = env::var("PORTS")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or("80,8082".into());
    let mut reserved = vec![];
    for value in ports.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        let Ok(port) = value.parse::<u16>() else {
            monitoring::log(&format!("WARNING: not listening on :{value}: invalid port"));
            continue;
        };
        match reserve(port) {
            Ok(socket) => reserved.push(socket),
            Err(e) => monitoring::log(&format!("WARNING: not listening on :{port}: {e}")),
        }
    }
    anyhow::ensure!(
        !reserved.is_empty(),
        "could not listen on any port in PORTS"
    );
    let port = reserved[0].local_addr()?.port();
    let expected = if cfg!(feature = "pgch") {
        "postgres"
    } else {
        "sqlite"
    };
    if let Ok(kind) = env::var("DB_TYPE") {
        anyhow::ensure!(
            kind.is_empty() || kind == expected,
            "This binary requires DB_TYPE={expected}"
        );
    }
    let heartbeat = systemd::migrations();
    #[cfg(feature = "pgch")]
    let (main_db, telemetry_db) = monitoring::blocking(remote::open).await??;
    #[cfg(not(feature = "pgch"))]
    let mut main_db = connect(&path, false)?;
    #[cfg(not(feature = "pgch"))]
    let mut telemetry_db = telemetry::open_store(&path)?;
    #[cfg(not(feature = "pgch"))]
    {
        migrate(&mut main_db, "sqlite", SQLITE)?;
        telemetry::migrate(&mut telemetry_db)?;
    }
    let (slo_wake, wakeups) = std::sync::mpsc::sync_channel(1);
    let (progress, start_progress) = sdk::progress::Progress::new();
    let (recordings, uploads) = recordings::Queue::new();
    let app = App {
        proxies,
        reporter,
        draining: Arc::default(),
        recordings,
        executor: monitor::Executor::default(),
        client_metrics: Mutex::default(),
        client_flush: Mutex::default(),
        client_logs: Mutex::default(),
        client_slots: admission::Admission::client_slots(),
        progress,
        providers: monitoring::blocking(sso::providers).await?,
        health: overview::Health::default(),
        slo_publish: Mutex::default(),
        slo_wake,
        local: format!("http://127.0.0.1:{port}"),
        mcp: mcp::Sessions::default(),
        gate: admission::Admission::from_env(),
        upload_gate: admission::Admission::uploads(),
        polls: admission::Admission::polls(),
        report_limit: env::var("REPORT_MAX_BODY_MB")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .filter(|v| *v > 0)
            .and_then(|v| v.checked_mul(1024 * 1024))
            .unwrap_or(64 * 1024 * 1024),
        main: Mutex::new(main_db),
        #[cfg(feature = "pgch")]
        readers: remote::readers(),
        #[cfg(feature = "pgch")]
        lookups: remote::lookups(),
        #[cfg(not(feature = "pgch"))]
        views: views::open(&telemetry_db, &path)?,
        #[cfg(feature = "duckdb")]
        log_writers: ingest::Writers::new(&telemetry_db)?,
        telemetry: Mutex::new(telemetry_db),
        secret,
        url: origin::configured(),
        limiter: Mutex::default(),
        issue_cooldowns: Mutex::default(),
        late_events: Default::default(),
        histograms: Mutex::default(),
        rotations: Mutex::default(),
        registered: Default::default(),
        known: Known::default(),
    };
    let app = Arc::new(app);
    auth::start_touches(&app);
    backfill::run(&app)?;
    drop(heartbeat);
    bootstrap::apply(&app)?;
    #[cfg(feature = "pgch")]
    unwind::connection(&app.main).share()?;
    let mut listeners = vec![];
    for socket in reserved {
        let addr = socket.local_addr()?;
        match open(socket) {
            Ok(listener) => listeners.push(listener),
            Err(e) => monitoring::log(&format!("WARNING: not listening on {addr}: {e}")),
        }
    }
    anyhow::ensure!(
        !listeners.is_empty(),
        "could not listen on any port in PORTS"
    );
    // Before the workers take leases and claim runs, which only a clean stop hands back.
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut interrupt = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())?;
    monitor::runner::start(&app)?;
    start_progress(&app);
    monitoring::log(if env::var("SMTP_ENABLED").as_deref() == Ok("true") {
        "Email service initialized with SMTP"
    } else {
        "Email service initialized in log-only mode (SMTP disabled)"
    });
    monitor::start(&app);
    ingest::Registry::start(&app);
    slo::start(&app, wakeups);
    retention::start(&app);
    #[cfg(target_env = "gnu")]
    return_freed_memory()?;
    moveover::start(&app);
    let recordings = recordings::start(&app, uploads);
    client_metrics::start(&app);
    monitoring::start(&app);
    for hook in startup {
        hook(ext::Context(app.clone()));
    }
    let weak = Arc::downgrade(&app);
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(60)).await;
            let Some(app) = weak.upgrade() else { break };
            unwind::tick(|| app.mcp.prune());
        }
    });
    let served = app.clone();
    let service = tower::ServiceBuilder::new()
        .layer(axum::extract::DefaultBodyLimit::max(250 << 20))
        .service_fn(move |req: Request| {
            let app = served.clone();
            async move { Ok::<_, std::convert::Infallible>(handle(app, req).await) }
        });
    let mut servers = tokio::task::JoinSet::new();
    let (shutdown, stop) = tokio::sync::watch::channel(false);
    for listener in listeners.iter().skip(1).chain(listeners.first()) {
        if let Ok(addr) = listener.local_addr() {
            monitoring::log(&format!("Starting server on {addr}"));
        }
    }
    for listener in listeners {
        servers.spawn(http1::serve(listener, service.clone(), stop.clone()));
    }
    systemd::ready();
    let signal = tokio::select! {
        _=term.recv()=>Some(libc::SIGTERM),
        _=interrupt.recv()=>Some(libc::SIGINT),
        Some(result)=servers.join_next()=>{result?; None}
    };
    let seconds = env::var("SHUTDOWN_TIMEOUT_SECONDS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|s| (1..=3600).contains(s))
        .unwrap_or(25);
    let deadline = Instant::now() + Duration::from_secs(seconds);
    let stopping = app.clone();
    // The listeners stay open meanwhile: this instance may be its own OTLP collector.
    monitoring::blocking(move || shut_down(&stopping, deadline, recordings)).await?;
    let _ = shutdown.send(true);
    let _ = tokio::time::timeout(Duration::from_secs(1), servers.join_all()).await;
    if let Some(signal) = signal {
        // End exactly as the signal would have without a handler.
        unsafe {
            libc::signal(signal, libc::SIG_DFL);
            libc::raise(signal);
        }
        std::thread::sleep(Duration::from_secs(1));
        std::process::exit(1);
    }
    Ok(())
}

// Go's cmd.Shutdown: hand SLO shards and claimed monitor runs back and save the
// client metric cells, all under one deadline. Self-monitoring keeps exporting
// throughout, with a snapshot halfway, and shuts down last.
fn shut_down(app: &Arc<App>, deadline: Instant, recordings: Option<tokio::task::JoinHandle<()>>) {
    type Work = fn(&App);
    let drain: Work = |app| {
        if let Err(e) = client_metrics::flush(app) {
            monitoring::capture_error("client metrics flush failed", &e.1)
        }
    };
    let (done, finished) = std::sync::mpsc::channel::<()>();
    let start = |work: Box<dyn FnOnce(&App) + Send>| {
        let (app, done) = (app.clone(), done.clone());
        std::thread::spawn(move || {
            work(&app);
            let _ = done.send(());
        });
    };
    #[cfg_attr(not(feature = "pgch"), allow(unused_mut))]
    let mut workers: Vec<Work> = vec![drain, |app| {
        if let Err(e) = app.executor.stop(app) {
            monitoring::capture_error("monitor handoff failed", &e.1)
        }
    }];
    #[cfg(feature = "pgch")]
    workers.push(|app| {
        if let Err(e) = slo::shards::release(app) {
            monitoring::capture_error("SLO handoff failed", &e.1)
        }
    });
    let runtime = tokio::runtime::Handle::current();
    start(Box::new(move |app| {
        *runtime.block_on(app.draining.write()) = true;
        app.recordings.close();
        // The uploads run on Tokio while extensions flush their usage.
        ext::shut_down();
        if let Some(task) = recordings
            && let Err(e) = runtime.block_on(task)
        {
            monitoring::capture(format!("recording batcher failed during shutdown: {e}"));
        }
    }));
    let mut pending = workers.len() + 1;
    for work in workers {
        start(Box::new(work));
    }
    let mut midpoint = app
        .reporter
        .is_some()
        .then(|| Instant::now() + deadline.saturating_duration_since(Instant::now()) / 2);
    let mut final_drain = true;
    while pending > 0 {
        let until = midpoint.unwrap_or(deadline).min(deadline);
        match finished.recv_timeout(until.saturating_duration_since(Instant::now())) {
            Ok(()) => {
                pending -= 1;
                // Ingest can still buffer cells during the handoffs.
                if pending == 0 && final_drain && Instant::now() < deadline {
                    final_drain = false;
                    pending += 1;
                    start(Box::new(drain));
                }
            }
            Err(_) if Instant::now() < deadline && midpoint.take().is_some() => {
                pending += 1;
                start(Box::new(move |app: &App| {
                    if let Some(reporter) = &app.reporter {
                        reporter.flush(deadline.saturating_duration_since(Instant::now()))
                    }
                }));
            }
            Err(_) => {
                monitoring::log("ERROR: shutdown deadline expired with unfinished work");
                break;
            }
        }
    }
    if let Some(reporter) = &app.reporter {
        reporter.stop(deadline.saturating_duration_since(Instant::now()))
    }
}

#[cfg(test)]
mod recovery_tests {
    use super::*;

    #[test]
    fn paths_unescape_like_go() {
        assert_eq!(
            unescape_path("/api/a%2Fb%20c").as_deref(),
            Some("/api/a/b c")
        );
        assert_eq!(unescape_path("/api/%ff").as_deref(), Some("/api/\u{fffd}"));
        for bad in ["/api/%zz", "/api/%4", "/api/%", "/api/%+1"] {
            assert_eq!(unescape_path(bad), None, "{bad}");
        }
    }
    use axum::body::Body;
    use futures_util::StreamExt;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    async fn route(req: Request) -> Response {
        recovered(async move {
            let result: Result<Response> = match req.uri().path() {
                "/async" => panic!("async handler failed"),
                "/blocking" => {
                    blocking(|| -> Result<Response> { panic!("blocking handler failed") })
                        .await
                        .and_then(|r| r)
                }
                "/stream" => Ok(
                    Body::from_stream(futures_util::stream::iter([0, 1]).map(|i| {
                        assert_eq!(i, 0, "stream failed");
                        Ok::<_, std::convert::Infallible>(axum::body::Bytes::from_static(b"first"))
                    }))
                    .into_response(),
                ),
                _ => Ok("OK".into_response()),
            };
            result.unwrap_or_else(|e| error_response(Some(false), e))
        })
        .await
    }

    #[tokio::test]
    async fn a_panicking_handler_answers_500_and_the_connection_keeps_serving() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let (_stop, stopped) = tokio::sync::watch::channel(false);
        let service = tower::service_fn(|req: Request| async move {
            Ok::<_, std::convert::Infallible>(route(req).await)
        });
        tokio::spawn(http1::serve(listener, service, stopped));
        let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
        let mut answers = String::new();
        for (path, end) in [
            ("/async", "\r\n\r\n"),
            ("/blocking", "\r\n\r\n"),
            ("/stream", "first"),
            ("/ok", "OK"),
        ] {
            stream
                .write_all(format!("GET {path} HTTP/1.1\r\nHost: x\r\n\r\n").as_bytes())
                .await
                .unwrap();
            let mut answer = Vec::new();
            while !answer.ends_with(end.as_bytes()) {
                let mut buf = vec![0; 4096];
                let n = tokio::time::timeout(Duration::from_secs(5), stream.read(&mut buf))
                    .await
                    .unwrap()
                    .unwrap();
                assert!(n > 0, "connection closed after {path}");
                answer.extend_from_slice(&buf[..n]);
            }
            answers.push_str(&String::from_utf8_lossy(&answer));
            answers.push('|');
        }
        let parts: Vec<_> = answers.split('|').collect();
        for part in &parts[..2] {
            assert!(part.starts_with("HTTP/1.1 500"), "{part}");
            assert!(part.contains("Content-Length: 0"), "{part}");
            assert!(!part.contains("Connection: close"), "{part}");
        }
        assert!(parts[2].starts_with("HTTP/1.1 200") && parts[2].contains("first"));
        // The part written before the panic is the whole body, as net/http frames it.
        assert!(parts[2].contains("Content-Length: 5\r\n"), "{}", parts[2]);
        assert!(parts[3].starts_with("HTTP/1.1 200") && parts[3].ends_with("OK"));
    }

    /// Like net/http's conn.serve: a panic the handler did not recover ends that connection only.
    #[tokio::test]
    async fn a_panic_past_recovery_closes_only_its_connection() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let (_stop, stopped) = tokio::sync::watch::channel(false);
        let service = tower::service_fn(|req: Request| async move {
            assert_ne!(req.uri().path(), "/server", "server failed");
            Ok::<_, std::convert::Infallible>("OK".into_response())
        });
        tokio::spawn(http1::serve(listener, service, stopped));
        let ask = |path: &'static str| async move {
            let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
            stream
                .write_all(format!("GET {path} HTTP/1.1\r\nHost: x\r\n\r\n").as_bytes())
                .await
                .unwrap();
            let mut answer = Vec::new();
            tokio::time::timeout(Duration::from_secs(5), async {
                let mut buf = vec![0; 4096];
                loop {
                    match stream.read(&mut buf).await {
                        Ok(0) | Err(_) => break,
                        Ok(n) => answer.extend_from_slice(&buf[..n]),
                    }
                    if answer.ends_with(b"OK") {
                        break;
                    }
                }
            })
            .await
            .unwrap();
            String::from_utf8_lossy(&answer).into_owned()
        };
        assert_eq!(ask("/server").await, "");
        assert!(ask("/ok").await.starts_with("HTTP/1.1 200"));
    }
}
