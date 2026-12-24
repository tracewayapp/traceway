//! What the routes and tasks of an extension may ask of the server.
use crate::{
    Connection,
    app::App,
    auth,
    error::{Error, Result, err, internal, invalid, validation},
    http::{
        Bare,
        endpoint::{Access, Agent, Role, Target},
        extract::{self, bearer},
    },
    monitor, monitoring, origin,
    peers::changed,
    time::{display_date, now, stamp},
};
#[cfg(feature = "pgch")]
use crate::{pool, remote};
use axum::{
    extract::Request,
    http::{HeaderMap, StatusCode},
    response::Response,
};
use chrono::{DateTime, Utc};
use rusqlite::{OptionalExtension, params};
use serde_json::Value;
use std::{
    env,
    net::IpAddr,
    sync::{Arc, MutexGuard},
    time::Duration,
};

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
    /// The route, such as `/api/organizations/:organizationId/sre/switch`.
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

/// Handle given to extension route handlers and startup tasks to interact with core.
#[derive(Clone)]
pub struct Context(pub(crate) Arc<App>);

impl Context {
    /// Main database writer connection (serialized; keep transactions short).
    pub fn db(&self) -> Result<MutexGuard<'_, Connection>> {
        self.0.db()
    }

    /// Main database read-only pooled connection (on `pgch`) or main connection (on SQLite).
    #[cfg(feature = "pgch")]
    pub fn read(&self) -> Result<pool::Leased<'_, Connection>> {
        self.0.read()
    }

    #[cfg(not(feature = "pgch"))]
    pub fn read(&self) -> Result<MutexGuard<'_, Connection>> {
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
    /// tokens, the CLI, MCP clients). A route agents may call uses `authenticate_read` or
    /// `agent_write`.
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
        auth::identity(&self.0, bearer(headers))
    }

    /// Reads a JSON object, in which a `null` member is one the client left out.
    pub fn decode_json<T: serde::de::DeserializeOwned>(data: &[u8]) -> Result<T> {
        extract::json(data)
    }

    /// Runs a write route agents may call: the agent gate in front of `handler`, and a row in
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
        let target = Target {
            method: write.method.into(),
            route: write.route.into(),
            path: write.path.into(),
            project: Some(write.project.into()),
            organization: Some(write.organization.to_string()),
        };
        let access = Access {
            agent: Agent::Write,
            role: Role::User,
        };
        let session = auth::admit(&self.0, bearer(headers), &target, access)?;
        let answer = handler(session.user.clone().into()).await;
        if session.agent_write {
            let status = match &answer {
                Ok(response) => response.status().as_u16(),
                Err(error) => error.status(),
            };
            auth::record_agent_write(&self.0, &session, &target, status);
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
        self.0.limits.check(format!("{ip} {bucket}"), max, window)
    }

    /// Checks a per-user rate limit window.
    pub fn rate_limit_user(
        &self,
        user_id: i64,
        bucket: &str,
        max: u32,
        window: Duration,
    ) -> Result<()> {
        self.0
            .limits
            .check(format!("u:{user_id} {bucket}"), max, window)
    }

    /// Verifies a Cloudflare Turnstile token if `TURNSTILE_SECRET_KEY` is configured.
    pub fn verify_turnstile(&self, token: &str, ip: IpAddr) -> Result<()> {
        match env::var("TURNSTILE_SECRET_KEY") {
            Ok(secret) if !secret.is_empty() => auth::verify_captcha(&secret, token, ip),
            _ => Ok(()),
        }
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

    /// Leaves the headers of `res` as the extension set them, without the server's security headers.
    pub fn mark_bare(res: &mut Response) {
        res.extensions_mut().insert(Bare);
    }

    /// The path of `req` with its escapes decoded, unless they are not UTF-8, and its query as it
    /// was sent.
    pub fn raw_target(req: &Request) -> Option<(String, String)> {
        let path = percent_encoding::percent_decode_str(req.uri().path()).decode_utf8();
        let query = req.uri().query().unwrap_or_default();
        Some((path.ok()?.into_owned(), query.to_owned()))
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

    /// An error answered with this JSON document instead of `{"error": message}`.
    pub fn error_body(status: StatusCode, body: Value) -> Error {
        Error::json(status, body)
    }
}
