use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use openssl::{
    asn1::Asn1Time,
    ssl::{SslConnector, SslMethod},
    x509::X509,
};
use reqwest::blocking::Client;
use reqwest::redirect::Policy;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};

const HTTP: &[(&str, Go)] = &[
    ("url", Go::Text),
    ("method", Go::Text),
    ("headers", Go::Dict),
    (
        "auth",
        Go::Nested(&[
            ("type", Go::Text),
            ("username", Go::Text),
            ("password", Go::Text),
            ("token", Go::Text),
            ("headerName", Go::Text),
            ("headerValue", Go::Text),
        ]),
    ),
    ("body", Go::Text),
    ("bodyContentType", Go::Text),
    ("followRedirects", Go::Flag),
    ("skipTlsVerify", Go::Flag),
    (
        "assertions",
        Go::Nested(&[
            ("statusCodes", Go::Ints),
            ("bodyContains", Go::Text),
            ("bodyRegex", Go::Text),
            ("maxResponseTimeMs", Go::Int),
            ("tlsMinDaysRemaining", Go::Int),
        ]),
    ),
];
const TCP: &[(&str, Go)] = &[
    ("host", Go::Text),
    ("port", Go::Int),
    ("useTls", Go::Flag),
    ("sendPayload", Go::Text),
    ("expectContains", Go::Text),
    ("tlsMinDaysRemaining", Go::Int),
];
const BROWSER: &[(&str, Go)] = &[("script", Go::Text), ("env", Go::Dict)];

pub fn same_probe(saved: &Value, cfg: &Value) -> bool {
    (saved.is_null() || saved.is_object())
        && unfit(saved, HTTP, "").is_none()
        && decoded(saved, HTTP) == decoded(cfg, HTTP)
}

pub fn validate(kind: &str, cfg: &Value, check_host: bool) -> Result<()> {
    let fields = match kind {
        "http" => HTTP,
        "tcp" => TCP,
        "browser" => BROWSER,
        _ => return Err(validation("Check type must be one of: http, tcp, browser.")),
    };
    if !(cfg.is_null() || cfg.is_object()) || unfit(cfg, fields, "").is_some() {
        return Err(validation("The check configuration is not valid JSON."));
    }
    if kind == "http"
        && check_host
        && let Err(message) = host::probe_host(cfg)
    {
        return Err(validation(message));
    }
    if kind == "tcp" {
        if text(cfg, "host").trim().is_empty() {
            return Err(validation("Host is required."));
        }
        if !(1..=65535).contains(&number(cfg, "port")) {
            return Err(validation("Port must be between 1 and 65535."));
        }
    } else if kind == "http" {
        let url = text(cfg, "url").trim();
        if url.is_empty() {
            return Err(validation("URL is required."));
        }
        let Ok(parsed) = url::Url::parse(url) else {
            return Err(validation(
                "The URL must be a valid http:// or https:// address.",
            ));
        };
        if !matches!(parsed.scheme(), "http" | "https") || !parsed.has_host() {
            return Err(validation(
                "The URL must be a valid http:// or https:// address.",
            ));
        }
        if !matches!(
            text(cfg, "method").to_uppercase().as_str(),
            "" | "HEAD" | "GET" | "PUT" | "POST" | "PATCH" | "DELETE" | "OPTIONS"
        ) {
            return Err(validation(
                "Method must be one of: GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS.",
            ));
        }
        let a = &cfg["assertions"];
        if crate::query::go_regex::compile(text(a, "bodyRegex")).is_err() {
            return Err(validation(
                "The body regex is not a valid regular expression.",
            ));
        }
        if a["statusCodes"].as_array().is_some_and(|codes| {
            codes
                .iter()
                .any(|v| !v.as_i64().is_some_and(|n| (100..=599).contains(&n)))
        }) {
            return Err(validation(
                "Expected status codes must be between 100 and 599.",
            ));
        }
        if network::restricted() {
            network::validate(&parsed)?
        }
    } else {
        let script = text(cfg, "script");
        if script.trim().is_empty() {
            return Err(validation("A Playwright test script is required."));
        }
        if script.len() > 100 * 1024 {
            return Err(validation("The test script must be 100KB or smaller."));
        }
    }
    Ok(())
}

/// Queues a run at the user's request, unless one is already waiting or executing.
pub fn enqueue(db: &Connection, project: &str, id: i64, kind: &str) -> Result<()> {
    if db
        .prepare("SELECT 1 FROM check_runs WHERE check_id=?")?
        .exists([id])?
    {
        return Err(validation("A run for this check is already queued."));
    }
    insert_run(db, project, id, kind)
}

fn insert_run(db: &Connection, project: &str, id: i64, kind: &str) -> Result<()> {
    let at = Utc::now();
    let expiry = if cfg!(feature = "pgch") {
        "?1::timestamptz + least(interval_seconds,300) * interval '1 second'"
    } else {
        "strftime('%Y-%m-%dT%H:%M:%fZ',?1,'+'||min(interval_seconds,300)||' seconds')"
    };
    db.execute(&format!("INSERT INTO check_runs(check_id,project_id,check_type,scheduled_for,expires_at,created_at)
        SELECT id,project_id,check_type,?1,{expiry},?1 FROM synthetic_checks
        WHERE id=?2 AND project_id=?3 AND check_type=?4"),
        params![stamp(at),id,project,kind])?;
    Ok(())
}

fn schedule(app: &App) -> Result<bool> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    #[cfg(feature = "pgch")]
    tx.query_row("SELECT pg_advisory_xact_lock(824737004)", [], |_| Ok(()))?;
    let at = Utc::now();
    tx.execute("UPDATE check_runs SET status='queued',claimed_by='',claimed_at=NULL WHERE status='claimed' AND claimed_at<? AND check_type IN ('http','tcp','browser')",[stamp(at-chrono::Duration::minutes(5))])?;
    let expired=tx.prepare("SELECT id,check_id,project_id,check_type,scheduled_for FROM check_runs WHERE status='queued' AND expires_at<=? AND check_type IN ('http','tcp','browser')")?.query_map([stamp(at)],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?,r.get::<_,String>(4)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
    let mut missed = vec![];
    let mut enqueued = 0;
    for item in expired {
        let run = item.0;
        if tx.execute(
            "DELETE FROM check_runs WHERE id=? AND status='queued' AND expires_at<=?",
            params![run, stamp(at)],
        )? == 1
        {
            missed.push(item);
        }
    }
    let due=tx.prepare("SELECT * FROM synthetic_checks WHERE enabled=true AND next_run_at<=? AND check_type IN ('http','tcp','browser') ORDER BY next_run_at LIMIT 500")?.query_map([stamp(at)],|r|row(r,CHECKS))?.collect::<rusqlite::Result<Vec<_>>>()?;
    for check in due {
        let id = number(&check, "id");
        // With browser checks off nothing could claim the run. The check only moves on, so it neither
        // fills the batch nor falls due all at once when they come back.
        if check["checkType"] != "browser" || runner::active() {
            insert_run(
                &tx,
                text(&check, "projectId"),
                id,
                text(&check, "checkType"),
            )?;
            enqueued += 1;
        }
        tx.execute(
            "UPDATE synthetic_checks SET next_run_at=? WHERE id=?",
            params![
                stamp(
                    at + chrono::Duration::seconds(
                        number(&check, "intervalSeconds").clamp(30, 86400)
                    )
                ),
                id
            ],
        )?;
    }
    tx.commit()?;
    drop(db);
    app.health
        .missed
        .fetch_add(missed.len() as u64, std::sync::atomic::Ordering::Relaxed);
    let busy = enqueued > 0 || !missed.is_empty();
    for (run, id, project, kind, scheduled) in missed {
        let stored = app.store()?.execute("INSERT INTO check_results(run_id,check_id,project_id,check_type,recorded_at,executed_at,status,executed_by,tls_days_remaining) VALUES(?,?,?,?,?,?,?,?,?)",telemetry::params![run,id,project,kind,scheduled,stamp(at),"missed","scheduler",-1]);
        if let Err(e) = stored {
            monitoring::capture_error(
                &format!("failed to record a missed synthetic run (check={id})"),
                &e.to_string(),
            );
        }
    }
    Ok(busy)
}

fn remaining(cert: &X509) -> i64 {
    // Certificates use whole seconds. A fractional day left counts as zero.
    Asn1Time::from_unix(Utc::now().timestamp() + 1)
        .and_then(|now| now.diff(cert.not_after()))
        .map_or(-1, |diff| i64::from(diff.days.max(0)))
}

fn expiry(days: i64, minimum: i64, tcp: bool) -> Option<String> {
    if minimum <= 0 || days >= minimum {
        return None;
    }
    Some(if days < 0 {
        if tcp {
            "TLS expiry assertion set but the check does not use TLS".into()
        } else {
            "TLS expiry assertion set but the connection was not TLS".into()
        }
    } else {
        format!("TLS certificate expires in {days} days (minimum {minimum})")
    })
}

/// A socket held to one deadline, however slowly the other side answers (net.Conn.SetDeadline).
#[derive(Debug)]
struct Timed(TcpStream, Instant);
impl Timed {
    fn left(&self) -> std::io::Result<Duration> {
        let left = self.1.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::TimedOut,
                "i/o timeout",
            ));
        }
        Ok(left)
    }
}
impl Read for Timed {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.0.set_read_timeout(Some(self.left()?))?;
        self.0.read(buf)
    }
}
impl Write for Timed {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.0.set_write_timeout(Some(self.left()?))?;
        self.0.write(buf)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.0.flush()
    }
}

fn exchange(
    mut sock: impl Read + Write,
    cfg: &Value,
    deadline: Instant,
) -> std::result::Result<(), String> {
    sock.write_all(text(cfg, "sendPayload").as_bytes())
        .map_err(|e| format!("write failed: {e}"))?;
    let expected = text(cfg, "expectContains");
    if expected.is_empty() {
        return Ok(());
    }
    let mut buf = [0; 4096];
    let mut received = Vec::new();
    while received.len() < 65536 && Instant::now() < deadline {
        let Ok(n) = sock.read(&mut buf) else { break };
        if n == 0 {
            break;
        }
        received.extend_from_slice(&buf[..n]);
        if String::from_utf8_lossy(&received).contains(expected) {
            return Ok(());
        }
    }
    let preview = String::from_utf8_lossy(&received[..received.len().min(200)]);
    Err(format!(
        "response does not contain {expected:?} (got {preview:?})"
    ))
}

fn millis(since: Instant) -> f64 {
    since.elapsed().as_micros() as f64 / 1000.
}
/// Runs a probe. Like Go, the latency is timed from the dial or the request to the end of the
/// response, and stays 0 when the probe stops before it sends anything.
fn probe(
    check: &Value,
    code: &mut u16,
    days: &mut i64,
    latency: &mut f64,
) -> std::result::Result<(), String> {
    let cfg = &check["config"];
    let kind = text(check, "checkType");
    validate(kind, cfg, false).map_err(|e| e.message().to_owned())?;
    let timeout = Duration::from_secs(number(check, "timeoutSeconds").clamp(1, 120) as u64);
    let start = Instant::now();
    if kind == "tcp" {
        let result = tcp(cfg, timeout, start, days);
        *latency = millis(start);
        return result;
    }
    let method = text(cfg, "method").to_uppercase();
    let method = if method.is_empty() { "GET" } else { &method };
    let host = host::probe_host(cfg).map_err(str::to_owned)?;
    let follow = cfg["followRedirects"] == true;
    // The probe follows redirects itself, hop by hop, with Go's rules.
    let mut builder = egress::trusted(Client::builder())
        .tls_info(true)
        .http1_title_case_headers()
        .no_proxy()
        .timeout(timeout)
        .redirect(Policy::none())
        .danger_accept_invalid_certs(cfg["skipTlsVerify"] == true);
    if network::restricted() {
        builder = builder.dns_resolver(Arc::new(network::PublicDns));
    } else {
        // Honor the proxy environment like Go's transport, so probes work where egress needs a proxy.
        builder = builder.proxy(egress::proxy());
    }
    let client = builder.build().map_err(|e| e.to_string())?;
    let mut req = client.request(
        method.parse().map_err(|_| "invalid method")?,
        text(cfg, "url").trim(),
    );
    // Header.Set semantics: a later value replaces an earlier one under the same name.
    let overridden = |name: &str| host.is_some() && name.eq_ignore_ascii_case("host");
    let mut headers = reqwest::header::HeaderMap::new();
    let mut set = |name: &str, value: &str| set_header(&mut headers, name, value);
    if let Some(fields) = cfg["headers"].as_object() {
        for (k, v) in fields {
            if !k.trim().is_empty() && !overridden(k) {
                set(k, v.as_str().unwrap_or_default())?;
            }
        }
    }
    let auth = &cfg["auth"];
    match text(auth, "type") {
        "basic" => {
            let user = format!("{}:{}", text(auth, "username"), text(auth, "password"));
            set("Authorization", &format!("Basic {}", STANDARD.encode(user)))?
        }
        "bearer" => set("Authorization", &format!("Bearer {}", text(auth, "token")))?,
        "header"
            if !text(auth, "headerName").is_empty() && !overridden(text(auth, "headerName")) =>
        {
            set(text(auth, "headerName"), text(auth, "headerValue"))?
        }
        _ => (),
    }
    let body = text(cfg, "body");
    let content_type = text(cfg, "bodyContentType");
    let empty =
        |headers: &reqwest::header::HeaderMap, name| headers.get(name).is_none_or(|v| v.is_empty());
    if !body.is_empty() && !content_type.is_empty() && empty(&headers, "content-type") {
        set_header(&mut headers, "Content-Type", content_type)?;
    }
    if empty(&headers, "user-agent") {
        set_header(&mut headers, "User-Agent", "Traceway-Synthetics/1.0")?;
    }
    set_header(&mut headers, "X-Traceway-Synthetics", "1")?;
    // DisableKeepAlives: one connection per probe, closed after the response.
    set_header(&mut headers, "Connection", "close")?;
    req = req.headers(headers);
    if !body.is_empty() {
        req = req.body(body.to_owned());
    }
    if host.is_none()
        && !network::restricted()
        && let Ok(target) = url::Url::parse(text(cfg, "url").trim())
        && let Some(proxy) = crate::egress::env_proxy(&target)
        && !proxy.has_host()
        && !matches!(proxy.scheme(), "http" | "https" | "socks5" | "socks5h")
    {
        // Go's transport dials a host-less proxy at ":0".
        let m = method.to_ascii_uppercase();
        return Err(format!(
            "{}{} {:?}: proxyconnect tcp: dial tcp :0: connect: connection refused",
            &m[..1],
            m[1..].to_ascii_lowercase(),
            target.as_str()
        ));
    }
    let sent = Instant::now();
    let response = req
        .build()
        .map_err(|e| e.without_url().to_string())
        .and_then(|base| {
            let skip = cfg["skipTlsVerify"] == true;
            host::send(
                &client,
                base,
                host.as_deref(),
                follow,
                skip,
                start + timeout,
            )
        })
        .inspect_err(|_| *latency = millis(sent))?;
    *code = response.status().as_u16();
    if let Some(der) = response
        .extensions()
        .get::<reqwest::tls::TlsInfo>()
        .and_then(|info| info.peer_certificate())
        && let Ok(cert) = X509::from_der(der)
    {
        *days = remaining(&cert);
    }
    let mut bytes = vec![];
    let close_delimited = matches!(
        response.version(),
        reqwest::Version::HTTP_10 | reqwest::Version::HTTP_11
    ) && !response.headers().contains_key("transfer-encoding")
        && !response.headers().contains_key("content-length");
    let read = response.take(1 << 20).read_to_end(&mut bytes);
    *latency = millis(sent);
    if let Err(e) = read {
        // Go treats a TLS close without close_notify as EOF on a close-delimited body.
        // Never accept a short fixed-length body or a truncated chunked transfer.
        let error = anyhow::Error::new(e);
        if !close_delimited
            || !error.chain().any(|e| {
                e.downcast_ref::<std::io::Error>()
                    .is_some_and(|e| e.kind() == std::io::ErrorKind::UnexpectedEof)
            })
        {
            return Err(format!(
                "failed to read response body: {}",
                super::failure::body(error.as_ref())
            ));
        }
    }
    let body = String::from_utf8_lossy(&bytes);
    let a = &cfg["assertions"];
    let mut failures = vec![];
    if let Some(codes) = a["statusCodes"].as_array().filter(|v| !v.is_empty()) {
        if !codes.contains(&json!(*code)) {
            failures.push(format!(
                "status code {code} not in expected set {}",
                a["statusCodes"]
            ))
        }
    } else if *code >= 400 {
        failures.push(format!("status code {code}"))
    }
    let contains = text(a, "bodyContains");
    if !body.contains(contains) {
        failures.push(format!("body does not contain {contains:?}"))
    }
    let pattern = text(a, "bodyRegex");
    if !pattern.is_empty()
        && !crate::query::go_regex::compile(pattern).is_ok_and(|r| r.is_match(&body))
    {
        failures.push(format!("body does not match regex {pattern:?}"))
    }
    let elapsed = *latency;
    let limit = number(a, "maxResponseTimeMs");
    if limit > 0 && elapsed > limit as f64 {
        failures.push(format!("response time {elapsed:.0}ms exceeds {limit}ms"))
    }
    if let Some(error) = expiry(*days, number(a, "tlsMinDaysRemaining"), false) {
        failures.push(error)
    }
    if failures.is_empty() {
        Ok(())
    } else {
        Err(failures.join("; "))
    }
}
fn set_header(
    headers: &mut reqwest::header::HeaderMap,
    name: &str,
    value: &str,
) -> std::result::Result<(), String> {
    let key = reqwest::header::HeaderName::from_bytes(name.as_bytes())
        .map_err(|_| format!("net/http: invalid header field name {name:?}"))?;
    let value = reqwest::header::HeaderValue::from_str(value)
        .map_err(|_| format!("net/http: invalid header field value for {name:?}"))?;
    headers.insert(key, value);
    Ok(())
}

fn tcp(
    cfg: &Value,
    timeout: Duration,
    start: Instant,
    days: &mut i64,
) -> std::result::Result<(), String> {
    let host = (text(cfg, "host"), number(cfg, "port") as u16);
    let addresses = host
        .to_socket_addrs()
        .map_err(|_| format!("dial tcp: lookup {}: no such host", host.0))?
        .collect::<Vec<_>>();
    if network::restricted() && addresses.iter().any(|addr| network::private(addr.ip())) {
        return Err(format!(
            "destination {:?} resolves to a private address",
            host.0
        ));
    }
    let mut failure = None;
    let sock = addresses
        .into_iter()
        .find_map(|addr| {
            let left = timeout.saturating_sub(start.elapsed());
            TcpStream::connect_timeout(&addr, left)
                .map_err(|e| {
                    failure.get_or_insert_with(|| super::failure::dial(&addr, &e));
                })
                .ok()
        })
        .ok_or_else(|| failure.unwrap_or_else(|| "connection failed".into()))?;
    let deadline = start + timeout;
    let sock = Timed(sock, deadline);
    if cfg["useTls"] == true {
        let tls = SslConnector::builder(SslMethod::tls_client())
            .map_err(|e| e.to_string())?
            .build();
        let stream = tls
            .connect(host.0, sock)
            .map_err(|e| format!("TLS handshake failed: {e}"))?;
        if let Some(cert) = stream.ssl().peer_certificate() {
            *days = remaining(&cert)
        }
        exchange(stream, cfg, deadline)?;
    } else {
        exchange(sock, cfg, deadline)?;
    }
    if let Some(error) = expiry(*days, number(cfg, "tlsMinDaysRemaining"), true) {
        return Err(error);
    }
    Ok(())
}

fn execute(app: &App, owner: &str) -> Result<bool> {
    let Some(_attempt) = app.executor.enter() else {
        return Ok(false);
    };
    let (run, scheduled, check) = {
        let db = app.db()?;
        if app.executor.stopped() {
            return Ok(false);
        }
        let Some((run,scheduled,check))=db.query_row("SELECT c.*,r.id AS run,r.scheduled_for FROM check_runs r JOIN synthetic_checks c ON c.id=r.check_id AND c.project_id=r.project_id WHERE r.status='queued' AND c.enabled=true AND r.expires_at>? AND r.check_type IN ('http','tcp') ORDER BY r.scheduled_for LIMIT 1",[now()],|r|Ok((r.get::<_,i64>("run")?,r.get::<_,String>("scheduled_for")?,row(r,CHECKS)?))).optional()?else{return Ok(false)};
        let method = text(&check["config"], "method").to_uppercase();
        let replay = check["checkType"] == "tcp"
            || matches!(method.as_str(), "" | "GET" | "HEAD" | "OPTIONS");
        if db.execute("UPDATE check_runs SET status='claimed',claimed_by=?,claimed_at=?,expires_at=CASE WHEN ? THEN expires_at ELSE created_at END WHERE id=? AND status='queued' AND expires_at>? AND EXISTS(SELECT 1 FROM synthetic_checks WHERE id=check_runs.check_id AND enabled=true)",params![owner,now(),replay,run,now()])?!=1{return Ok(false)}
        (run, scheduled, check)
    };
    let id = number(&check, "id");
    let project = text(&check, "projectId");
    let mut code = 0;
    let mut days = -1;
    let mut latency = 0.;
    let err = probe(&check, &mut code, &mut days, &mut latency)
        .err()
        .unwrap_or_default();
    let ok = err.is_empty();
    finish(
        app,
        Outcome {
            owner,
            run,
            scheduled: &scheduled,
            id,
            project,
            code,
            days,
            latency,
            ok,
            error: &err,
            executor: "embedded",
            screenshot: "",
            output: "",
        },
    )
}
pub(super) struct Outcome<'a> {
    pub owner: &'a str,
    pub run: i64,
    pub scheduled: &'a str,
    pub id: i64,
    pub project: &'a str,
    pub code: u16,
    pub days: i64,
    pub latency: f64,
    pub ok: bool,
    pub error: &'a str,
    pub executor: &'a str,
    pub screenshot: &'a str,
    pub output: &'a str,
}
pub(super) fn finish(app: &App, outcome: Outcome<'_>) -> Result<bool> {
    let Outcome {
        owner,
        run,
        scheduled,
        id,
        project,
        code,
        days,
        latency,
        ok,
        error: err,
        executor,
        screenshot,
        output,
    } = outcome;
    let at = now();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    // The monitor is locked before its run, as pausing does: the other order deadlocks with it.
    #[cfg(feature = "pgch")]
    if !tx
        .prepare("SELECT id FROM synthetic_checks WHERE project_id=? AND id=? FOR NO KEY UPDATE")?
        .exists(params![project, id])?
    {
        return Ok(false);
    }
    if tx.execute(
        "DELETE FROM check_runs WHERE id=? AND claimed_by=? AND claimed_by<>'' AND status IN ('claimed','queued')",
        params![run, owner],
    )? == 0
    {
        return Ok(false);
    }
    let check = one(&tx, CHECKS, project, id)?;
    let old = text(&check, "currentStatus");
    let failures = if ok {
        0
    } else {
        number(&check, "consecutiveFailures") + 1
    };
    let new = if ok {
        "up"
    } else if failures >= number(&check, "failureThreshold") {
        "down"
    } else {
        old
    };
    tx.execute("UPDATE synthetic_checks SET last_run_at=?1,consecutive_failures=?2,last_state_change_at=CASE WHEN current_status!=?3 THEN ?1 ELSE last_state_change_at END,current_status=?3 WHERE id=?4",params![at,failures,new,id])?;
    let history = if old != new && (new == "down" || old == "down") {
        let open = tx.query_row("SELECT id FROM check_incidents WHERE check_id=? AND resolved_at IS NULL ORDER BY id DESC LIMIT 1",[id],|r|r.get::<_,i64>(0)).optional()?;
        let incident = match (new, open) {
            ("down", Some(_)) => None,
            ("down", None) => {
                tx.execute("INSERT INTO check_incidents(project_id,check_id,started_at,error_message) VALUES(?,?,?,?)",params![project,id,at,err])?;
                Some(tx.last_insert_rowid())
            }
            (_, open) => {
                if let Some(open) = open {
                    tx.execute(
                        "UPDATE check_incidents SET resolved_at=? WHERE id=?",
                        params![at, open],
                    )?;
                }
                open
            }
        };
        if let Some(incident) = incident {
            tx.execute(
                "INSERT INTO incident_updates(incident_id,status,created_at) VALUES(?,?,?)",
                params![incident, if ok { "resolved" } else { "investigating" }, at],
            )?;
        }
        delivery::queue(&tx, &check, &app.url, failures, err)?
    } else {
        Vec::new()
    };
    tx.commit()?;
    drop(db);
    wake();
    for item in history {
        if let Err(e) = item.record(app, project) {
            monitoring::capture_error("failed to record fired notification", &e.message());
        }
    }
    app.health
        .executed
        .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    app.store()?.execute("INSERT INTO check_results(project_id,check_id,run_id,check_type,recorded_at,executed_at,status,latency_ms,status_code,error_message,executed_by,tls_days_remaining,screenshot_key,output_key) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",telemetry::params![project,id,run,text(&check,"checkType"),scheduled,at,if ok{"up"}else{"down"},latency,code,err,executor,days,screenshot,output])?;
    Ok(true)
}

/// How many deliveries one process sends at a time, as in Go.
const SENDERS: usize = 8;

pub fn start(app: &Arc<App>) {
    rules::start(app);
    events::start(app);
    let period = env::var("SYNTHETICS_POLL_SECONDS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|n| *n >= 5)
        .unwrap_or(15);
    let mode = runner::mode();
    let sandbox = match env::var("SYNTHETICS_BROWSER_SANDBOX").as_deref() {
        Ok("bwrap") if mode == "embedded" => "bwrap",
        _ => "off",
    };
    monitoring::log(&format!(
        "Starting synthetics scheduler (interval: {}, browser mode: {mode}, sandbox: {sandbox})",
        monitoring::go_millis(Duration::from_secs(period))
    ));
    let n = env::var("SYNTHETICS_HTTP_CONCURRENCY")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .filter(|n| *n >= 1)
        .unwrap_or(8)
        .min(128);
    let weak = Arc::downgrade(app);
    for _ in 0..n {
        let app = weak.clone();
        std::thread::spawn(move || {
            while let Some(state) = app.upgrade() {
                if state.executor.stopped() {
                    break;
                }
                let pass = || {
                    execute(&state, &state.executor.owner).unwrap_or_else(|e| {
                        monitoring::capture_error(
                            "failed to execute a synthetic run",
                            &e.message(),
                        );
                        false
                    })
                };
                if !crate::unwind::tick(pass).unwrap_or(false) {
                    std::thread::sleep(Duration::from_millis(150))
                }
            }
        });
    }
    let pager = weak.clone();
    let escalation = rules::poll_seconds("ONCALL_POLL_SECONDS", 30);
    std::thread::spawn(move || {
        while let Some(state) = pager.upgrade() {
            crate::unwind::tick(|| {
                monitoring::task("oncall.escalate", |t| t.outcome(&paging::tick(&state)))
            });
            drop(state);
            ESCALATOR.wait(Duration::from_secs(escalation));
        }
    });
    let drain = rules::poll_seconds("OUTBOX_POLL_SECONDS", 15);
    for _ in 0..SENDERS {
        let sender = weak.clone();
        std::thread::spawn(move || {
            while let Some(state) = sender.upgrade() {
                let pass = || {
                    monitoring::task("outbox.drain", |t| {
                        let result = delivery::drain(&state);
                        t.outcome(&result);
                        result
                    })
                    .unwrap_or(false)
                };
                while crate::unwind::tick(pass).unwrap_or(false) {}
                drop(state);
                OUTBOX.wait(Duration::from_secs(drain));
            }
        });
    }
    std::thread::spawn(move || {
        while let Some(state) = weak.upgrade() {
            drop(state);
            std::thread::sleep(Duration::from_secs(period));
            let Some(state) = weak.upgrade() else { break };
            if state.executor.stopped() {
                break;
            }
            crate::unwind::tick(|| {
                monitoring::task("synthetics.schedule", |t| t.outcome(&schedule(&state)))
            });
        }
    });
}
