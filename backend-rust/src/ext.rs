//! In-process extension API for applications built on `traceway_rust` (such as Traceway Cloud).
//!
//! Mirrors the Go backend's extension points: migrations, ingest/ClickHouse defaults, plan limit
//! hooks, post-registration hooks, ingest permission & usage report hooks, alert hooks, startup and
//! shutdown hooks, and custom `/api/*` routes — all compiled into one single Rust binary.
use super::*;
/// Go's `url.Parse`, for a decision that must not depend on how another parser normalizes a URL.
pub use crate::http1::url as go_url;
use axum::http::HeaderMap;
use std::cell::RefCell;
use std::future::Future;
use std::pin::Pin;
use std::sync::OnceLock;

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

/// Authenticated user identity from `Context::authenticate`.
#[derive(Clone, Debug)]
pub struct AuthIdentity {
    pub id: i64,
    pub email: String,
    pub kind: &'static str,
    pub reference: String,
    pub scope: String,
}

impl AuthIdentity {
    pub fn is_agent(&self) -> bool {
        self.kind != "session"
    }
}

impl From<auth::Identity> for AuthIdentity {
    fn from(id: auth::Identity) -> Self {
        Self {
            id: id.id,
            email: id.email,
            kind: id.kind,
            reference: id.reference,
            scope: id.scope,
        }
    }
}

/// The request `Context::agent_write` decides on.
pub struct AgentWrite<'a> {
    pub method: &'a str,
    /// Go's route template, such as `/api/organizations/:organizationId/sre/switch`.
    pub route: &'a str,
    pub path: &'a str,
    /// The `projectId` query parameter.
    pub project: &'a str,
    pub organization: i64,
}

/// Project membership info returned by `Context::check_project_access`.
#[derive(Clone, Debug)]
pub struct ProjectAccess {
    pub project_id: String,
    pub organization_id: i64,
    pub role: String,
    pub readonly: bool,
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
        if e.0 == 422 {
            Self::Exceeded(e.1)
        } else {
            Self::Internal(e.1)
        }
    }
}

pub type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send>>;
pub type LimitHook =
    Arc<dyn Fn(&Connection, i64) -> std::result::Result<(), LimitError> + Send + Sync>;
pub type PostRegistrationHook = Arc<
    dyn Fn(&Connection, &CreatedOrg, &CreatedUser, &str) -> std::result::Result<(), Error>
        + Send
        + Sync,
>;
pub type PermissionHook = Arc<dyn Fn(i64) -> Permission + Send + Sync>;
pub type ReportHook = Arc<dyn Fn(Report) + Send + Sync>;
pub type AlertHook =
    Arc<dyn Fn(&Connection, Alert) -> std::result::Result<(), Error> + Send + Sync>;
pub type PostStartupHook = Box<dyn FnOnce(Context) + Send>;
pub type ShutdownHook = Arc<dyn Fn() + Send + Sync>;
pub type RouteHandler = Arc<
    dyn Fn(Context, IpAddr, Request) -> BoxFuture<std::result::Result<Response, Error>>
        + Send
        + Sync,
>;

/// Extension points wired into `traceway_rust::run`.
#[derive(Default)]
pub struct Extensions {
    /// Method and route pairs whose requests self-monitoring traces, as gin writes them: a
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

struct Registered {
    monitored_routes: &'static [(&'static str, &'static str)],
    ingest_slots_per_cpu: Option<usize>,
    #[cfg_attr(not(feature = "pgch"), allow(dead_code))]
    async_insert_default: Option<bool>,
    #[cfg_attr(not(feature = "pgch"), allow(dead_code))]
    async_insert_connections: Option<usize>,
    #[cfg_attr(not(feature = "pgch"), allow(dead_code))]
    pg_migrations: Vec<MigrationSet>,
    project_limit: Option<LimitHook>,
    member_limit: Option<LimitHook>,
    check_limit: Option<LimitHook>,
    organization_limit: Option<LimitHook>,
    post_registration: Vec<PostRegistrationHook>,
    ingest_permission: Option<PermissionHook>,
    report: Vec<ReportHook>,
    alert: Vec<AlertHook>,
    shutdown: Vec<ShutdownHook>,
    route: Option<RouteHandler>,
}

static EXT: OnceLock<Registered> = OnceLock::new();

pub(crate) fn install(ext: Extensions) -> Vec<PostStartupHook> {
    let startup = ext.post_startup;
    let _ = EXT.set(Registered {
        monitored_routes: ext.monitored_routes,
        ingest_slots_per_cpu: ext.ingest_slots_per_cpu,
        async_insert_default: ext.async_insert_default,
        async_insert_connections: ext.async_insert_connections,
        pg_migrations: ext.pg_migrations,
        project_limit: ext.project_limit,
        member_limit: ext.member_limit,
        check_limit: ext.check_limit,
        organization_limit: ext.organization_limit,
        post_registration: ext.post_registration,
        ingest_permission: ext.ingest_permission,
        report: ext.report,
        alert: ext.alert,
        shutdown: ext.shutdown,
        route: ext.route,
    });
    startup
}

fn get() -> Option<&'static Registered> {
    EXT.get()
}

pub(crate) fn ingest_slots_per_cpu() -> Option<usize> {
    get().and_then(|e| e.ingest_slots_per_cpu)
}

pub(crate) fn monitored_route(method: &str, path: &str) -> Option<&'static str> {
    get()?
        .monitored_routes
        .iter()
        .find(|(m, route)| *m == method && matches_route(route, path))
        .map(|(_, route)| *route)
}

fn matches_route(route: &str, path: &str) -> bool {
    let mut segments = path.split('/');
    route.split('/').all(|part| {
        segments
            .next()
            .is_some_and(|s| part == s || (part.starts_with(':') && !s.is_empty()))
    }) && segments.next().is_none()
}

#[cfg(feature = "pgch")]
pub(crate) fn async_insert_default() -> Option<bool> {
    get().and_then(|e| e.async_insert_default)
}

#[cfg(feature = "pgch")]
pub(crate) fn async_insert_connections() -> Option<usize> {
    get().and_then(|e| e.async_insert_connections)
}

#[cfg(feature = "pgch")]
pub(crate) fn pg_migrations() -> &'static [MigrationSet] {
    get().map_or(&[], |e| e.pg_migrations.as_slice())
}

pub(crate) fn has_routes() -> bool {
    get().is_some_and(|e| e.route.is_some())
}

pub(crate) async fn handle_route(app: Arc<App>, ip: IpAddr, req: Request) -> Result<Response> {
    let Some(handler) = get().and_then(|e| e.route.as_ref()) else {
        return Err(err(404, "Not found"));
    };
    handler(Context(app), ip, req).await
}

fn run_limit(hook: Option<&LimitHook>, tx: &Connection, id: i64) -> Result<()> {
    let Some(hook) = hook else {
        return Ok(());
    };
    match hook(tx, id) {
        Ok(()) => Ok(()),
        Err(LimitError::Exceeded(msg)) => Err(validation(&msg)),
        Err(LimitError::Internal(msg)) => Err(internal(msg)),
    }
}

pub(crate) fn limit_project(tx: &Connection, org_id: i64) -> Result<()> {
    run_limit(get().and_then(|e| e.project_limit.as_ref()), tx, org_id)
}

pub(crate) fn limit_member(tx: &Connection, org_id: i64) -> Result<()> {
    run_limit(get().and_then(|e| e.member_limit.as_ref()), tx, org_id)
}

pub(crate) fn limit_check(tx: &Connection, org_id: i64) -> Result<()> {
    run_limit(get().and_then(|e| e.check_limit.as_ref()), tx, org_id)
}

pub(crate) fn limit_organization(tx: &Connection, user_id: i64) -> Result<()> {
    run_limit(
        get().and_then(|e| e.organization_limit.as_ref()),
        tx,
        user_id,
    )
}

pub(crate) fn organization_created(
    tx: &Connection,
    org: CreatedOrg,
    user: CreatedUser,
    cookies: &str,
) -> Result<()> {
    let Some(ext) = get() else {
        return Ok(());
    };
    for hook in &ext.post_registration {
        hook(tx, &org, &user, cookies)?;
    }
    Ok(())
}

pub(crate) fn alert_fired(
    tx: &Connection,
    project: &str,
    rule: i64,
    delivery: &str,
    msg: &Value,
) -> Result<()> {
    let Some(ext) = get() else {
        return Ok(());
    };
    if ext.alert.is_empty() || msg["Recovered"] == true {
        return Ok(());
    }
    let alert = Alert {
        project_id: project.into(),
        rule_id: rule,
        delivery_id: delivery.into(),
        rule_type: plan::field(msg, "RuleType").into(),
        issue_hash: plan::field(&msg["Email"]["Exception"], "Hash").into(),
        subject: plan::field(msg, "Subject").into(),
        body: plan::field(msg, "Body").into(),
    };
    for hook in &ext.alert {
        run_alert_hook(tx, hook, &alert)?;
    }
    Ok(())
}

/// A failing hook undoes its own work and never the customer's alert: Postgres aborts the whole
/// transaction on a failed statement until it is rolled back to a savepoint. The number keeps a
/// hook that opens a savepoint of the same name from taking the rollback of its own failure.
fn run_alert_hook(tx: &Connection, hook: &AlertHook, alert: &Alert) -> Result<()> {
    static CALLS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let call = CALLS.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let savepoint = format!("alert_hook_{call}");
    let run = |sql: &str| tx.execute(&format!("{sql} {savepoint}"), []).map(|_| ());
    run("SAVEPOINT")?;
    let failure = match unwind::tick(|| hook(tx, alert.clone())) {
        Some(Ok(())) => match run("RELEASE SAVEPOINT") {
            Ok(()) => return Ok(()),
            Err(e) => e.to_string(),
        },
        Some(Err(e)) => e.1.to_string(),
        None => "alert hook panicked".into(),
    };
    monitoring::capture_error(
        &format!(
            "alert hook failed (delivery={}, rule={})",
            alert.delivery_id, alert.rule_id
        ),
        &failure,
    );
    run("ROLLBACK TO SAVEPOINT")?;
    run("RELEASE SAVEPOINT")?;
    Ok(())
}

pub(crate) fn permission(org: Option<i64>) -> Permission {
    match (get().and_then(|e| e.ingest_permission.as_ref()), org) {
        (Some(hook), Some(org)) => hook(org),
        _ => ALL,
    }
}

pub(crate) fn shut_down() {
    let Some(ext) = get() else {
        return;
    };
    for hook in &ext.shutdown {
        let _ = unwind::tick(|| hook());
    }
}

/// Tracks what one ingest upload may store and reports it to registered report hooks on commit.
pub struct Upload {
    pub allowed: Permission,
    report: Option<RefCell<Report>>,
}

impl Upload {
    pub fn new(org: Option<i64>, project: &str) -> Self {
        let has_hooks =
            get().is_some_and(|e| !e.report.is_empty() || e.ingest_permission.is_some());
        Self {
            allowed: permission(org),
            report: org.filter(|_| has_hooks).map(|organization_id| {
                RefCell::new(Report {
                    organization_id,
                    project_id: project.into(),
                    ..Default::default()
                })
            }),
        }
    }
    fn note(&self, f: impl FnOnce(&mut Report)) {
        if let Some(report) = &self.report {
            f(&mut report.borrow_mut())
        }
    }
    pub fn limited(&self) {
        if let Some(report) = &self.report {
            monitoring::count(
                "traceway.ingest.rate_limited",
                1,
                &[("org_id", &report.borrow().organization_id.to_string())],
            );
        }
    }
    pub fn endpoint(&self) {
        self.note(|r| r.endpoint_count += 1)
    }
    pub fn task(&self) {
        self.note(|r| r.task_count += 1)
    }
    pub fn recording(&self, bytes: usize) {
        self.note(|r| {
            r.recording_count += 1;
            r.recording_bytes += bytes;
        })
    }
    pub fn exception(&self, hash: &str, stack: &str, version: &str, message: bool) {
        self.note(|r| {
            r.error_count += 1;
            r.exceptions.push(Exception {
                project_id: r.project_id.clone(),
                exception_hash: hash.into(),
                stack_trace: stack.into(),
                app_version: version.into(),
                is_message: message,
            })
        })
    }
    pub fn stored(self, telemetry_bytes: usize) {
        let Some(ext) = get() else {
            return;
        };
        if ext.report.is_empty() {
            return;
        }
        let Some(report) = self.report else {
            return;
        };
        let mut report = report.into_inner();
        if self.allowed.data {
            report.telemetry_bytes = telemetry_bytes;
        }
        if report.telemetry_bytes > 0 || report.error_count > 0 || report.recording_count > 0 {
            for hook in &ext.report {
                let r = report.clone();
                let _ = unwind::tick(|| hook(r));
            }
        }
    }
}

/// Handle given to extension route handlers and startup tasks to interact with core.
#[derive(Clone)]
pub struct Context(pub(crate) Arc<App>);

impl Context {
    /// Main database writer connection (serialized; keep transactions short).
    pub fn db(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.0.db()
    }

    /// Main database read-only pooled connection (on `pgch`) or main connection (on SQLite).
    #[cfg(feature = "pgch")]
    pub fn read(&self) -> Result<pool::Leased<'_, Connection>> {
        self.0.read()
    }

    #[cfg(not(feature = "pgch"))]
    pub fn read(&self) -> Result<std::sync::MutexGuard<'_, Connection>> {
        self.0.read()
    }

    /// ClickHouse telemetry store (on `pgch`).
    #[cfg(feature = "pgch")]
    pub fn telemetry(&self) -> Result<remote::Lease> {
        self.0.store()
    }

    /// Loopback HTTP origin of the server's first listener, e.g. `http://127.0.0.1:80`.
    pub fn local_addr(&self) -> &str {
        &self.0.local
    }

    /// Configured `APP_BASE_URL` without trailing slash, or empty string.
    pub fn base_url(&self) -> &str {
        &self.0.url
    }

    /// Public base URL: configured `APP_BASE_URL`, else derived from `X-Forwarded-*` / `Host`.
    pub fn issuer_base_url(&self, headers: &HeaderMap) -> String {
        origin::issuer(&self.0.url, headers)
    }

    /// Public base URL for background emails (`APP_BASE_URL`, else `http://localhost:5173`).
    pub fn public_base_url() -> String {
        origin::public()
    }

    /// Core JWT signing secret.
    pub fn jwt_secret(&self) -> &str {
        &self.0.secret
    }

    /// Authenticates a dashboard session and refuses every agent credential (personal access
    /// tokens, the CLI, MCP clients), which is what Go's `UseAppAuth` does for a route outside
    /// `agentRoutes`. A route agents may call uses `authenticate_read` or `agent_write`.
    pub fn authenticate(&self, headers: &HeaderMap) -> Result<AuthIdentity> {
        let user = self.authenticate_read(headers)?;
        if user.is_agent() {
            return Err(err(403, auth::AGENT_FORBIDDEN));
        }
        Ok(user)
    }

    /// Authenticates any credential, for a read route agents may call.
    pub fn authenticate_read(&self, headers: &HeaderMap) -> Result<AuthIdentity> {
        Ok(self.identity(headers)?.into())
    }

    fn identity(&self, headers: &HeaderMap) -> Result<auth::Identity> {
        let token = headers
            .get("authorization")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.strip_prefix("Bearer "))
            .unwrap_or_default();
        auth::identity(&self.0, token)
    }

    /// Reads the first JSON value the way Go's `json.Decoder` and gin's binder read it into a
    /// struct: null leaves a field at its zero, keys match ignoring case, unpaired surrogates and
    /// invalid UTF-8 become U+FFFD.
    pub fn decode_json<T: serde::de::DeserializeOwned>(data: &[u8]) -> serde_json::Result<T> {
        decode(data)
    }

    /// `decode_json` that refuses anything after the value, like `json.Unmarshal`.
    pub fn unmarshal_json<T: serde::de::DeserializeOwned>(data: &[u8]) -> serde_json::Result<T> {
        let readable = gobind::readable(data);
        serde_json::from_slice::<serde::de::IgnoredAny>(readable.as_deref().unwrap_or(data))?;
        decode(data)
    }

    /// Runs a write route agents may call: Go's agent gate in front of `handler`, and a row in
    /// `agent_write_events` with the status it answered. Dashboard sessions skip both.
    pub async fn agent_write<F>(
        &self,
        headers: &HeaderMap,
        write: AgentWrite<'_>,
        handler: impl FnOnce(AuthIdentity) -> F,
    ) -> Result<Response>
    where
        F: Future<Output = Result<Response>>,
    {
        let user = self.identity(headers)?;
        if user.kind == "session" {
            return handler(user.into()).await;
        }
        if user.scope != "traceway:write" {
            return Err(err(403, auth::SCOPE_REQUIRED));
        }
        let project = Uuid::parse_str(write.project)
            .ok()
            .filter(|v| !v.is_nil())
            .ok_or_else(|| err(400, "projectId is required"))?
            .to_string();
        let (org, enabled) = {
            let db = self.read()?;
            let access = self
                .check_project_access(&db, &project, user.id)?
                .ok_or_else(|| err(403, "You do not have access to this project"))?;
            let enabled: bool = db.query_row(
                "SELECT agent_write_enabled FROM organizations WHERE id=?",
                [access.organization_id],
                |r| r.get(0),
            )?;
            (access.organization_id, enabled)
        };
        let answer = if write.organization != org {
            Err(err(403, auth::OTHER_ORGANIZATION))
        } else if !enabled {
            Err(err(403, auth::AGENT_WRITES_OFF))
        } else {
            handler(user.clone().into()).await
        };
        let status = match &answer {
            Ok(r) => r.status().as_u16(),
            Err(e) => e.0,
        };
        if let Err(e) = auth::record_agent_write(
            &self.0,
            &user,
            (org, &project),
            (write.method, write.route, write.path),
            status,
        ) {
            monitoring::capture_error("failed to record agent write", &e.1);
        }
        answer
    }

    /// Signs a 7-day dashboard session JWT for `user_id` and `email`.
    pub fn generate_session_token(&self, user_id: i64, email: &str) -> Result<String> {
        auth::sign_token(&self.0, user_id, email, "", "", 604800)
    }

    /// Signs a short-lived scoped access JWT (e.g. for internal MCP tool calls).
    pub fn generate_access_token(
        &self,
        user_id: i64,
        email: &str,
        scope: &str,
        client_id: &str,
        ttl: Duration,
    ) -> Result<String> {
        auth::sign_token(
            &self.0,
            user_id,
            email,
            scope,
            client_id,
            ttl.as_secs() as i64,
        )
    }

    /// Checks a per-IP rate limit window.
    pub fn rate_limit_ip(
        &self,
        ip: IpAddr,
        bucket: &str,
        max: u32,
        window: Duration,
    ) -> Result<()> {
        self.0
            .limit_key(format!("{ip} {bucket}"), max, window.as_secs().max(1))
    }

    /// Checks a per-user rate limit window.
    pub fn rate_limit_user(
        &self,
        user_id: i64,
        bucket: &str,
        max: u32,
        window: Duration,
    ) -> Result<()> {
        self.0.limit_key(
            format!("u:{user_id} {bucket}"),
            max,
            window.as_secs().max(1),
        )
    }

    /// Verifies a Cloudflare Turnstile token if `TURNSTILE_SECRET_KEY` is configured.
    pub fn verify_turnstile(&self, token: &str, ip: IpAddr) -> Result<()> {
        if let Some(secret) = env::var("TURNSTILE_SECRET_KEY")
            .ok()
            .filter(|s| !s.is_empty())
        {
            auth::verify_captcha(&secret, token, ip)?;
        }
        Ok(())
    }

    /// Sends an email using core's SMTP configuration (or logs in log-only mode).
    pub fn send_email(to: &[&str], subject: &str, html: &str, plain: &str) -> anyhow::Result<()> {
        monitor::mail::send_raw(to, subject, html, plain, None)
    }

    pub fn send_email_with_reply_to(
        to: &[&str],
        subject: &str,
        html: &str,
        plain: &str,
        reply_to: &str,
    ) -> anyhow::Result<()> {
        monitor::mail::send_raw(to, subject, html, plain, Some(reply_to))
    }

    /// Looks up a user's role in an organization (`owner`, `admin`, `user`, `readonly`).
    pub fn check_org_role(
        &self,
        db: &Connection,
        org_id: i64,
        user_id: i64,
    ) -> Result<Option<String>> {
        Ok(db
            .query_row(
                "SELECT role FROM organization_users WHERE organization_id=? AND user_id=?",
                params![org_id, user_id],
                |r| r.get(0),
            )
            .optional()?)
    }

    /// Looks up a user's effective access to a project.
    pub fn check_project_access(
        &self,
        db: &Connection,
        project_id: &str,
        user_id: i64,
    ) -> Result<Option<ProjectAccess>> {
        let row = db
            .query_row(
                "SELECT p.organization_id, m.role, r.role \
                 FROM projects p \
                 JOIN organization_users m ON m.organization_id = p.organization_id AND m.user_id = ? \
                 LEFT JOIN project_user_roles r ON r.project_id = p.id AND r.user_id = m.user_id \
                 WHERE p.id = ?",
                params![user_id, project_id],
                |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?,
                    ))
                },
            )
            .optional()?;
        Ok(row.map(|(org_id, org_role, override_role)| {
            let role = if matches!(org_role.as_str(), "owner" | "admin") {
                org_role
            } else {
                override_role.unwrap_or(org_role)
            };
            let readonly = role == "readonly";
            ProjectAccess {
                project_id: project_id.into(),
                organization_id: org_id,
                role,
                readonly,
            }
        }))
    }

    pub fn hash_password(password: &str) -> Result<String> {
        bcrypt::hash(password, 12).map_err(internal)
    }

    pub fn notify_project_cache_changed(db: &Connection, project_id: &str) -> Result<()> {
        changed(db, "project_cache_changed", project_id)
    }

    pub fn log(msg: &str) {
        monitoring::log(msg);
    }

    pub fn capture_error(context: &str, message: &str) {
        monitoring::capture_error(context, message);
    }

    /// Runs a blocking closure on Tokio's blocking pool while preserving self-monitoring span context.
    pub async fn blocking<F, T>(f: F) -> Result<T>
    where
        F: FnOnce() -> Result<T> + Send + 'static,
        T: Send + 'static,
    {
        monitoring::blocking(f).await.map_err(internal)?
    }

    pub fn stamp(at: DateTime<Utc>) -> String {
        stamp(at)
    }

    pub fn now_str() -> String {
        now()
    }

    pub fn display_date(s: String) -> String {
        display_date(s)
    }

    /// Marks a response so core's outer security-header wrapper does not alter its headers.
    pub fn mark_bare(res: &mut Response) {
        res.extensions_mut().insert(routes::Bare);
    }

    /// Returns the raw decoded path + raw query from core's HTTP/1 target (if present).
    pub fn raw_target(req: &Request) -> Option<(String, String)> {
        req.extensions().get::<http1::Target>().map(|t| {
            (
                String::from_utf8_lossy(&t.url.path).into_owned(),
                String::from_utf8_lossy(&t.url.raw_query).into_owned(),
            )
        })
    }

    /// Returns the core's `Error` constructors for extension handlers.
    pub fn err(status: u16, message: &str) -> Error {
        err(status, message)
    }

    pub fn validation(message: &str) -> Error {
        validation(message)
    }

    pub fn invalid() -> Error {
        invalid()
    }

    pub fn internal(e: impl std::fmt::Display) -> Error {
        internal(e)
    }

    pub fn error_body(status: u16, body: Value) -> Error {
        error_body(status, body)
    }
}

pub use crate::monitoring::otel::ClientSpan;
#[cfg(feature = "pgch")]
pub use crate::remote::preflight_connections;
pub use crate::{Connection, Error, Result};
pub use rusqlite::{OptionalExtension, params, params_from_iter};

#[cfg(test)]
mod tests {
    use super::matches_route;

    #[test]
    fn a_route_matches_whole_segments() {
        let billing = "/api/organizations/:organizationId/billing";
        assert!(matches_route(billing, "/api/organizations/7/billing"));
        assert!(matches_route(
            "/api/webhooks/stripe",
            "/api/webhooks/stripe"
        ));
        for path in [
            "/api/organizations//billing",
            "/api/organizations/7/billing/portal",
            "/api/organizations/7",
            "/api/organizations/7/x/billing",
        ] {
            assert!(!matches_route(billing, path), "{path}");
        }
    }
}
