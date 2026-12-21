//! An application that embeds the Go backend and extends it (Traceway Cloud: billing, usage limits,
//! the AI SRE) runs next to this server as its companion, a Go process on a loopback address that
//! shares its databases. The Go half is `backend/app/companion`.
//!
//! - An `/api` path this server does not know is the application's, and is forwarded.
//! - A limit is asked for before the write it may refuse, while no database session is held.
//! - What was ingested is reported once a second, and kept while the companion is down.
//! - A hook that writes becomes a row of `extension_events`, in the transaction it belongs to.
use super::*;
use axum::{
    body::Body,
    http::{HeaderMap, HeaderName, header},
};
use futures_util::StreamExt;
use plan::field;
use serde::Serialize;
use std::cell::RefCell;
use std::collections::HashSet;
use std::sync::OnceLock;

const FRESH: Duration = Duration::from_secs(1);
const USABLE: Duration = Duration::from_secs(60);
const PENDING_STACKS: usize = 32 << 20;
const BUSY: &str = "This part of Traceway is briefly unavailable. Try again in a moment.";

static COMPANION: OnceLock<Companion> = OnceLock::new();

pub struct Companion {
    base: String,
    secret: String,
    http: reqwest::Client,
    runtime: tokio::runtime::Handle,
    client_ip: Option<HeaderName>,
    permissions: Mutex<HashMap<i64, Known>>,
    pending: Mutex<Pending>,
    unsent: tokio::sync::Mutex<Option<Batch>>,
}

/// What an organization may still store.
#[derive(Clone, Copy, Deserialize, Debug, PartialEq)]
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
struct Known {
    value: Permission,
    at: Instant,
    asking: bool,
}

/// Go's hooks.ReportEvent, without the AI traces.
#[derive(Default, Serialize, Debug)]
#[serde(rename_all = "PascalCase")]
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
#[derive(Serialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Exception {
    pub project_id: String,
    pub exception_hash: String,
    pub stack_trace: String,
    pub app_version: String,
    pub is_message: bool,
}
#[derive(Default)]
struct Pending {
    reports: HashMap<String, Report>,
    hashes: HashSet<(String, String)>,
    stacks: usize,
}
struct Batch {
    body: Vec<u8>,
}

pub fn get() -> Option<&'static Companion> {
    COMPANION.get()
}

/// Reads `TRACEWAY_COMPANION_URL`.
pub fn configure(secret: &str) -> anyhow::Result<()> {
    let Some(base) = env::var("TRACEWAY_COMPANION_URL")
        .ok()
        .filter(|s| !s.is_empty())
    else {
        return Ok(());
    };
    anyhow::ensure!(
        cfg!(feature = "pgch"),
        "TRACEWAY_COMPANION_URL needs the pgch build: the companion shares its PostgreSQL"
    );
    let url: url::Url = base
        .parse()
        .map_err(|e| anyhow::anyhow!("invalid TRACEWAY_COMPANION_URL: {e}"))?;
    let loopback = match url.host() {
        Some(url::Host::Ipv4(ip)) => ip.is_loopback(),
        Some(url::Host::Ipv6(ip)) => ip.is_loopback(),
        _ => false,
    };
    // It believes the client address this server names.
    anyhow::ensure!(
        url.scheme() == "http" && loopback && url.path() == "/" && url.query().is_none(),
        "TRACEWAY_COMPANION_URL must be a loopback address such as http://127.0.0.1:8090"
    );
    let companion = Companion::new(url.origin().ascii_serialization(), secret)?;
    monitoring::log(&format!("Companion at {}", companion.base));
    let _ = COMPANION.set(companion);
    tokio::spawn(async {
        loop {
            tokio::time::sleep(FRESH).await;
            if let Some(companion) = get() {
                companion.flush().await;
            }
        }
    });
    Ok(())
}

fn secret(key: &str) -> String {
    use hmac::Mac;
    let mut mac = hmac::Hmac::<Sha256>::new_from_slice(key.as_bytes()).expect("any key length");
    mac.update(b"traceway-companion");
    hex::encode(mac.finalize().into_bytes())
}

/// Headers of one connection, not of the message it carries.
fn hop_by_hop(headers: &mut HeaderMap) {
    let named: Vec<HeaderName> = headers
        .get_all(header::CONNECTION)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|v| v.split(','))
        .filter_map(|name| name.trim().parse().ok())
        .collect();
    for name in named {
        headers.remove(name);
    }
    for name in [
        "connection",
        "keep-alive",
        "proxy-authenticate",
        "proxy-authorization",
        "proxy-connection",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
    ] {
        headers.remove(name);
    }
}

impl Companion {
    fn new(base: String, key: &str) -> anyhow::Result<Self> {
        Ok(Self {
            base,
            secret: secret(key),
            http: reqwest::Client::builder()
                .no_proxy()
                .http1_only()
                .redirect(reqwest::redirect::Policy::none())
                .connect_timeout(Duration::from_secs(2))
                // Go closes an idle connection after two minutes.
                .pool_idle_timeout(Duration::from_secs(60))
                .build()?,
            runtime: tokio::runtime::Handle::current(),
            client_ip: env::var("TRUSTED_PROXY_HEADER")
                .ok()
                .and_then(|s| s.parse().ok()),
            permissions: Mutex::default(),
            pending: Mutex::default(),
            unsent: Default::default(),
        })
    }

    /// Answers a client's request with the companion's response, both streamed.
    pub async fn forward(&self, local: &str, ip: IpAddr, req: Request) -> Result<Response> {
        let (parts, body) = req.into_parts();
        let missing = || err(404, "Not found");
        let target = parts
            .extensions
            .get::<http1::Target>()
            .ok_or_else(missing)?;
        // As the client wrote it: an escaped slash is not a slash to the application's router.
        let path = target.url.escaped_path();
        let query = String::from_utf8_lossy(&target.url.raw_query);
        let mark = if query.is_empty() { "" } else { "?" };
        let url: url::Url = format!("{}{path}{mark}{query}", self.base)
            .replace('#', "%23")
            .parse()
            .map_err(|_| missing())?;
        // Url resolves `..`, also when escaped. No route has such a path.
        if !url.path().starts_with("/api/") || unescape_path(url.path()) != unescape_path(&path) {
            return Err(missing());
        }
        // The server takes Transfer-Encoding out of the headers, like Go's.
        let has_body = http_body::Body::size_hint(&body).exact() != Some(0);
        let mut headers = parts.headers;
        hop_by_hop(&mut headers);
        for name in ["forwarded", "x-real-ip"] {
            headers.remove(name);
        }
        if let Some(name) = &self.client_ip {
            headers.remove(name);
        }
        headers.insert("x-forwarded-for", ip.to_string().parse().map_err(internal)?);
        let local = local.strip_prefix("http://").unwrap_or(local);
        headers.insert("x-traceway-server", local.parse().map_err(internal)?);
        let mut request = self.http.request(parts.method, url).headers(headers);
        if has_body {
            // The companion guards the body's progress. This only keeps the client's connection
            // readable for as long as it may take.
            let client = http1::client();
            let stop = tokio::time::Instant::now() + Duration::from_secs(600);
            request = request.body(reqwest::Body::wrap_stream(body.into_data_stream().inspect(
                move |_| {
                    if let Some(client) = &client {
                        let next = tokio::time::Instant::now() + Duration::from_secs(30);
                        client.set_read_deadline(Some(next.min(stop)));
                    }
                },
            )));
        }
        let answer = request.send().await.map_err(|e| {
            let e = e.without_url();
            if e.is_connect() {
                monitoring::capture_error("companion unreachable", &describe(&e));
                err(503, BUSY)
            } else if e.is_body() {
                err(400, "Could not read request body")
            } else {
                monitoring::capture_error("companion request failed", &describe(&e));
                err(502, BUSY)
            }
        })?;
        let mut response = Response::new(Body::empty());
        *response.status_mut() = answer.status();
        let mut headers = answer.headers().clone();
        hop_by_hop(&mut headers);
        // The connection adds its own.
        if headers
            .get(header::VARY)
            .is_some_and(|v| v == "Accept-Encoding")
        {
            headers.remove(header::VARY);
        }
        *response.headers_mut() = headers;
        *response.body_mut() = Body::from_stream(answer.bytes_stream());
        response.extensions_mut().insert(routes::Bare);
        Ok(response)
    }

    async fn call(
        &self,
        request: reqwest::RequestBuilder,
        limit: Duration,
    ) -> reqwest::Result<reqwest::Response> {
        request
            .bearer_auth(&self.secret)
            .timeout(limit)
            .send()
            .await?
            .error_for_status()
    }

    async fn ask(&self, org: i64) -> reqwest::Result<Permission> {
        let request = self
            .http
            .get(format!("{}/internal/permissions", self.base))
            .query(&[("organizationId", org)]);
        self.call(request, Duration::from_secs(2))
            .await?
            .json()
            .await
    }

    fn learn(&self, org: i64, answer: reqwest::Result<Permission>) -> Permission {
        let mut permissions = self.permissions.guard();
        let known = permissions.entry(org).or_insert(Known {
            value: ALL,
            at: Instant::now(),
            asking: false,
        });
        match answer {
            Ok(value) => known.value = value,
            Err(e) => monitoring::log(&format!(
                "WARNING: companion did not answer for organization {org}, its last known limits apply: {}",
                describe(&e.without_url())
            )),
        }
        known.at = Instant::now();
        known.asking = false;
        known.value
    }

    fn permission(&'static self, org: i64) -> Permission {
        {
            let mut permissions = self.permissions.guard();
            if let Some(known) = permissions.get_mut(&org) {
                let age = known.at.elapsed();
                if age < FRESH || (age < USABLE && known.asking) {
                    return known.value;
                }
                known.asking = true;
                // An old refusal would drop an upload the plan pays for again.
                if age < USABLE && known.value == ALL {
                    let value = known.value;
                    self.runtime
                        .spawn(async move { self.learn(org, self.ask(org).await) });
                    return value;
                }
            }
        }
        self.learn(org, self.runtime.block_on(self.ask(org)))
    }

    fn limit(&self, kind: &str, id: i64, pending: usize) -> Result<()> {
        #[derive(Deserialize)]
        struct Answer {
            message: String,
        }
        let answer: reqwest::Result<Answer> = self.runtime.block_on(async {
            let request = self
                .http
                .post(format!("{}/internal/limits", self.base))
                .json(&json!({"kind":kind,"id":id,"pending":pending}));
            self.call(request, Duration::from_secs(10))
                .await?
                .json()
                .await
        });
        match answer {
            Ok(answer) if answer.message.is_empty() => Ok(()),
            Ok(answer) => Err(validation(&answer.message)),
            Err(e) => {
                monitoring::capture_error(
                    "companion limit check failed",
                    &describe(&e.without_url()),
                );
                Err(err(503, BUSY))
            }
        }
    }

    fn run_events(&self) {
        let request = self.http.post(format!("{}/internal/events", self.base));
        if let Err(e) = self
            .runtime
            .block_on(self.call(request, Duration::from_secs(5)))
        {
            monitoring::log(&format!(
                "WARNING: a new organization is set up later: {}",
                describe(&e.without_url())
            ));
        }
    }

    /// Sends what was stored since the last call. A batch the companion did not confirm is sent
    /// again as it was, so it can tell a repeat.
    pub async fn flush(&self) {
        let mut unsent = self.unsent.lock().await;
        if unsent.is_none() {
            let pending = std::mem::take(&mut *self.pending.guard());
            if pending.reports.is_empty() {
                return;
            }
            let reports: Vec<&Report> = pending.reports.values().collect();
            match serde_json::to_vec(&json!({"id":Uuid::new_v4(),"reports":reports})) {
                Ok(body) => *unsent = Some(Batch { body }),
                Err(e) => return monitoring::capture_error("usage report", &e.to_string()),
            }
        }
        let Some(batch) = &*unsent else { return };
        let request = self
            .http
            .post(format!("{}/internal/reports", self.base))
            .header(header::CONTENT_TYPE, "application/json")
            .body(batch.body.clone());
        match self.call(request, Duration::from_secs(10)).await {
            Ok(_) => *unsent = None,
            Err(e) => {
                let refused = e.status().is_some_and(|s| matches!(s.as_u16(), 400 | 413));
                let reason = describe(&e.without_url());
                if refused {
                    monitoring::capture_error("companion refused a usage report", &reason);
                    *unsent = None;
                } else {
                    monitoring::log(&format!(
                        "WARNING: usage report not delivered, trying again: {reason}"
                    ));
                }
            }
        }
    }

    fn add(&self, mut report: Report) {
        let mut pending = self.pending.guard();
        let exceptions = std::mem::take(&mut report.exceptions);
        let project = report.project_id.clone();
        let mut kept = vec![];
        for exception in exceptions {
            let size = exception.stack_trace.len();
            if pending.stacks + size <= PENDING_STACKS
                && pending
                    .hashes
                    .insert((project.clone(), exception.exception_hash.clone()))
            {
                pending.stacks += size;
                kept.push(exception);
            }
        }
        let all = pending.reports.entry(project).or_default();
        all.organization_id = report.organization_id;
        all.project_id = report.project_id;
        all.endpoint_count += report.endpoint_count;
        all.error_count += report.error_count;
        all.task_count += report.task_count;
        all.recording_count += report.recording_count;
        all.telemetry_bytes += report.telemetry_bytes;
        all.recording_bytes += report.recording_bytes;
        all.exceptions.extend(kept);
    }
}

fn describe(e: &reqwest::Error) -> String {
    let mut text = e.to_string();
    let mut cause = std::error::Error::source(e);
    while let Some(e) = cause {
        text.push_str(&format!(": {e}"));
        cause = e.source();
    }
    text
}

/// Go's IngestPermissionFor, up to a second old. Call it from a blocking thread.
pub fn permission(org: Option<i64>) -> Permission {
    match (get(), org) {
        (Some(companion), Some(org)) => companion.permission(org),
        _ => ALL,
    }
}

/// Go's limit hooks: refuses with 422 what the plan does not include. Call it from a blocking
/// thread that holds no database session; `pending` counts projects about to be created before
/// this one.
pub fn limit(kind: &str, id: i64, pending: usize) -> Result<()> {
    get().map_or(Ok(()), |companion| companion.limit(kind, id, pending))
}

/// What one upload may store, and what it did: Go's IngestPermissionFor and BroadcastReport.
pub struct Upload {
    pub allowed: Permission,
    report: Option<RefCell<Report>>,
}
impl Upload {
    /// Call it from a blocking thread that holds no database session.
    pub fn new(org: Option<i64>, project: &str) -> Self {
        Self {
            allowed: permission(org),
            report: org.filter(|_| get().is_some()).map(|organization_id| {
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
    /// Counts an upload the plan kept something of from being stored.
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
    /// Reports what is in the store now. An upload that failed reports nothing.
    pub fn stored(self, telemetry_bytes: usize) {
        if let (Some(companion), Some(report)) = (get(), self.report) {
            let mut report = report.into_inner();
            if self.allowed.data {
                report.telemetry_bytes = telemetry_bytes;
            }
            if report.telemetry_bytes > 0 || report.error_count > 0 || report.recording_count > 0 {
                companion.add(report)
            }
        }
    }
}

/// The last report of a server that stops. Call it from a thread outside the runtime.
pub fn finish() {
    if let Some(companion) = get() {
        companion.runtime.block_on(companion.flush())
    }
}

/// Go's post-registration hooks, run by the companion once this transaction has committed.
pub fn organization_created(tx: &Connection, org: i64, user: i64, cookie: &str) -> Result<()> {
    if get().is_none() {
        return Ok(());
    }
    event(
        tx,
        "organization.created",
        json!({"organizationId":org,"userId":user,"cookie":cookie}),
    )
}

/// Waits until those hooks ran, for the page that follows a registration. Call it after the commit and
/// without the main DB. A companion that is down or slow runs them later and fails nothing.
pub fn organization_ready() {
    if let Some(companion) = get() {
        companion.run_events()
    }
}

/// Go's hooks.AlertFired for a notification that is not a recovery.
pub fn alert_fired(
    tx: &Connection,
    project: &str,
    rule: i64,
    delivery: &str,
    msg: &Value,
) -> Result<()> {
    if get().is_none() || msg["Recovered"] == true {
        return Ok(());
    }
    event(
        tx,
        "alert.fired",
        json!({"ProjectID":project,"RuleID":rule,"DeliveryID":delivery,"RuleType":field(msg,"RuleType"),
            "IssueHash":field(&msg["Email"]["Exception"],"Hash"),"Subject":field(msg,"Subject"),"Body":field(msg,"Body")}),
    )
}

fn event(tx: &Connection, kind: &str, payload: Value) -> Result<()> {
    tx.execute(
        "INSERT INTO extension_events(kind,payload) VALUES(?,?)",
        params![kind, payload],
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn report_of(project: &str, hash: &str, stack: &str) -> Report {
        Report {
            organization_id: 1,
            project_id: project.into(),
            error_count: 1,
            telemetry_bytes: 10,
            exceptions: vec![Exception {
                project_id: project.into(),
                exception_hash: hash.into(),
                stack_trace: stack.into(),
                app_version: String::new(),
                is_message: false,
            }],
            ..Default::default()
        }
    }

    #[test]
    fn secret_matches_go() {
        assert_eq!(
            secret("a secret of the companion tests, long enough"),
            "551d2641c47a6be0e582a80a1b2e768e5404bf290e9e2d74c5fcea76f5b5241c"
        );
    }

    #[tokio::test]
    async fn reports_merge_and_stay_bounded() {
        let companion = Companion::new("http://127.0.0.1:1".into(), "key").unwrap();
        for _ in 0..3 {
            companion.add(report_of("a", "one", "boom"));
        }
        companion.add(report_of("a", "two", "boom"));
        companion.add(report_of("b", "one", "boom"));
        companion.add(report_of("b", "big", &"x".repeat(PENDING_STACKS)));
        {
            let pending = companion.pending.guard();
            let (a, b) = (&pending.reports["a"], &pending.reports["b"]);
            assert_eq!(
                (a.error_count, a.exceptions.len(), a.telemetry_bytes),
                (4, 2, 40)
            );
            assert_eq!((b.error_count, b.exceptions.len()), (2, 1));
        }
        // Nobody listens there: the batch waits, and what comes next is kept apart from it.
        companion.flush().await;
        companion.add(report_of("a", "one", "boom"));
        companion.flush().await;
        assert!(companion.unsent.lock().await.is_some());
        assert_eq!(companion.pending.guard().reports["a"].error_count, 1);
    }

    #[test]
    fn connection_headers_stay_behind() {
        let mut headers = HeaderMap::new();
        for (name, value) in [
            ("connection", "close, X-Once"),
            ("x-once", "1"),
            ("transfer-encoding", "chunked"),
            ("cookie", "a=b"),
        ] {
            headers.insert(name, value.parse().unwrap());
        }
        hop_by_hop(&mut headers);
        assert_eq!(headers.len(), 1);
        assert_eq!(headers["cookie"], "a=b");
    }
}
