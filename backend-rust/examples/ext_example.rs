//! Minimal application extending `traceway_rust` in-process (one single binary).
//! Driven by `backend-rust/tests/extensions.py`.
use axum::{
    body::{Body, to_bytes},
    http::{HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    net::IpAddr,
    sync::{Arc, Mutex},
    time::Duration,
};
use traceway_rust::{
    Extensions,
    ext::{self, Alert, Connection, Context, LimitError, MigrationSet, Permission, Report, params},
};

const LIMIT: i64 = 2;

const EXAMPLE_MIGRATIONS: &[(&str, &str)] = &[(
    "000001_create_example_ext",
    "CREATE TABLE IF NOT EXISTS example_ext_notes (id BIGSERIAL PRIMARY KEY, note TEXT NOT NULL)",
)];

struct State {
    created: Vec<String>,
    cookies: Vec<String>,
    alerts: Vec<Value>,
    usage: HashMap<String, Value>,
    permission: Permission,
    failing: bool,
}

impl Default for State {
    fn default() -> Self {
        Self {
            created: vec![],
            cookies: vec![],
            alerts: vec![],
            usage: HashMap::new(),
            permission: ext::ALL,
            failing: false,
        }
    }
}

fn counted(what: &'static str, query: &'static str) -> ext::LimitHook {
    Arc::new(move |tx: &Connection, id: i64| {
        let n: i64 = tx.query_row(query, [id], |r| r.get(0))?;
        if n >= LIMIT {
            return Err(LimitError::Exceeded(format!(
                "Your plan includes {LIMIT} {what}."
            )));
        }
        Ok(())
    })
}

fn main() -> anyhow::Result<()> {
    let state = Arc::new(Mutex::new(State::default()));

    let mut ext = Extensions {
        ingest_slots_per_cpu: Some(12),
        async_insert_default: Some(true),
        pg_migrations: vec![MigrationSet {
            table: "schema_migrations_example",
            files: EXAMPLE_MIGRATIONS,
        }],
        project_limit: Some(counted(
            "projects",
            "SELECT count(*) FROM projects WHERE organization_id = ?",
        )),
        member_limit: Some(counted(
            "members",
            "SELECT (SELECT count(*) FROM organization_users WHERE organization_id = ?) + (SELECT count(*) FROM invitations WHERE organization_id = ?1 AND status = 'pending')",
        )),
        check_limit: Some(counted(
            "monitors",
            "SELECT count(*) FROM synthetic_checks c JOIN projects p ON p.id = c.project_id WHERE p.organization_id = ?",
        )),
        organization_limit: Some(counted(
            "organizations",
            "SELECT count(*) FROM organization_users WHERE user_id = ? AND role = 'owner'",
        )),
        ..Default::default()
    };

    let s = state.clone();
    ext.post_registration
        .push(Arc::new(move |tx, org, user, cookies| {
            let mut st = s.lock().unwrap();
            if st.failing {
                return Err(Context::err(500, "the billing provider is down"));
            }
            if org.name == "Careless" {
                let _ = tx.execute("INSERT INTO no_such_table VALUES (1)", []);
            }
            // Prove we are inside the registration transaction and extension migrations ran.
            tx.execute(
                "INSERT INTO example_ext_notes(note) VALUES (?)",
                params![format!("org:{}", org.id)],
            )?;
            st.created.push(format!("{} by {}", org.name, user.email));
            st.cookies.push(cookies.to_string());
            Ok(())
        }));

    let s = state.clone();
    ext.alert.push(Arc::new(move |tx, alert: Alert| {
        if alert.subject.contains("HookPanic") || alert.body.contains("HookPanic") {
            tx.execute("INSERT INTO example_ext_notes(note) VALUES ('panic')", [])?;
            panic!("the alert hook panicked");
        }
        if alert.subject.contains("HookFailure") || alert.body.contains("HookFailure") {
            tx.execute("INSERT INTO example_ext_notes(note) VALUES ('failure')", [])?;
            tx.execute("INSERT INTO no_such_table VALUES (1)", [])?;
        }
        let mut st = s.lock().unwrap();
        st.alerts.push(json!({
            "ProjectID": alert.project_id,
            "RuleID": alert.rule_id,
            "DeliveryID": alert.delivery_id,
            "RuleType": alert.rule_type,
            "IssueHash": alert.issue_hash,
            "Subject": alert.subject,
            "Body": alert.body,
        }));
        Ok(())
    }));

    let s = state.clone();
    ext.report.push(Arc::new(move |event: Report| {
        let mut st = s.lock().unwrap();
        let entry = st.usage.entry(event.project_id.clone()).or_insert_with(|| {
            json!({
                "OrganizationId": event.organization_id,
                "ProjectId": event.project_id,
                "EndpointCount": 0,
                "ErrorCount": 0,
                "TaskCount": 0,
                "RecordingCount": 0,
                "TelemetryBytes": 0,
                "RecordingBytes": 0,
                "Exceptions": [],
            })
        });
        entry["EndpointCount"] =
            json!(entry["EndpointCount"].as_u64().unwrap_or(0) + event.endpoint_count as u64);
        entry["ErrorCount"] =
            json!(entry["ErrorCount"].as_u64().unwrap_or(0) + event.error_count as u64);
        entry["TaskCount"] =
            json!(entry["TaskCount"].as_u64().unwrap_or(0) + event.task_count as u64);
        entry["RecordingCount"] =
            json!(entry["RecordingCount"].as_u64().unwrap_or(0) + event.recording_count as u64);
        entry["TelemetryBytes"] =
            json!(entry["TelemetryBytes"].as_u64().unwrap_or(0) + event.telemetry_bytes as u64);
        entry["RecordingBytes"] =
            json!(entry["RecordingBytes"].as_u64().unwrap_or(0) + event.recording_bytes as u64);
        if let Some(arr) = entry["Exceptions"].as_array_mut() {
            for ex in event.exceptions {
                arr.push(json!({
                    "projectId": ex.project_id,
                    "exceptionHash": ex.exception_hash,
                    "stackTrace": ex.stack_trace,
                    "appVersion": ex.app_version,
                    "isMessage": ex.is_message,
                }));
            }
        }
    }));

    let s = state.clone();
    ext.ingest_permission = Some(Arc::new(move |_org_id| s.lock().unwrap().permission));

    let s = state.clone();
    ext.route = Some(Arc::new(move |ctx: Context, ip: IpAddr, req| {
        let state = s.clone();
        Box::pin(async move { handle(ctx, state, ip, req).await })
    }));

    traceway_rust::run(ext)
}

async fn handle(
    ctx: Context,
    state: Arc<Mutex<State>>,
    ip: IpAddr,
    req: axum::extract::Request,
) -> ext::Result<Response> {
    let method = req.method().as_str().to_owned();
    let (decoded_path, raw_query) = Context::raw_target(&req).unwrap_or_else(|| {
        (
            req.uri().path().to_owned(),
            req.uri().query().unwrap_or_default().to_owned(),
        )
    });
    let uri_str = if raw_query.is_empty() {
        decoded_path.clone()
    } else {
        format!("{decoded_path}?{raw_query}")
    };

    if decoded_path == "/api/example/state" {
        if method == "GET" {
            let st = state.lock().unwrap();
            let notes: i64 =
                ctx.read()?
                    .query_row("SELECT count(*) FROM example_ext_notes", [], |r| r.get(0))?;
            return Ok(axum::Json(json!({
                "created": st.created,
                "cookies": st.cookies,
                "alerts": st.alerts,
                "usage": st.usage,
                "notes": notes,
            }))
            .into_response());
        }
        if method == "PUT" {
            let bytes = to_bytes(req.into_body(), 1 << 20)
                .await
                .map_err(|_| Context::invalid())?;
            let v: Value = serde_json::from_slice(&bytes).map_err(|_| Context::invalid())?;
            let mut st = state.lock().unwrap();
            st.permission = Permission {
                exceptions: v["exceptions"].as_bool().unwrap_or(true),
                data: v["data"].as_bool().unwrap_or(true),
                replay: v["replay"].as_bool().unwrap_or(true),
            };
            st.failing = v["failing"].as_bool().unwrap_or(false);
            return Ok(StatusCode::NO_CONTENT.into_response());
        }
    }

    if decoded_path == "/api/example/me" && method == "GET" {
        let user = ctx.authenticate(req.headers())?;
        return Ok(axum::Json(json!({"user": user.id, "email": user.email})).into_response());
    }

    if let Some(rest) = decoded_path.strip_prefix("/api/organizations/")
        && let Some(org_id) = rest.strip_suffix("/sre/status")
        && method == "GET"
    {
        let _ = ctx.authenticate_read(req.headers())?;
        return Ok(axum::Json(json!({
            "organizationId": 1,
            "on": true,
            "state": "on",
            "slackChannel": format!("#{org_id}"),
            "projects": [],
            "working": [],
            "pageUrl": "https://cloud.tracewayapp.com/sre",
        }))
        .into_response());
    }

    if let Some(rest) = decoded_path.strip_prefix("/api/organizations/")
        && let Some(org_id) = rest.strip_suffix("/sre/switch")
        && method == "POST"
    {
        let headers = req.headers().clone();
        let project = raw_query.strip_prefix("projectId=").unwrap_or_default();
        return ctx
            .agent_write(
                &headers,
                ext::AgentWrite {
                    method: &method,
                    route: "/api/organizations/:organizationId/sre/switch",
                    path: &decoded_path,
                    project,
                    organization: org_id.parse().unwrap_or_default(),
                },
                |_| async { Err(Context::err(409, "Resume AI SRE first")) },
            )
            .await;
    }

    if decoded_path == "/api/example/slow" {
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        state.lock().unwrap().created.push("slow".into());
        return Ok(StatusCode::NO_CONTENT.into_response());
    }

    if decoded_path.starts_with("/api/example/echo/") {
        let host = req
            .headers()
            .get("host")
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_owned();
        let mut headers_map: HashMap<String, Vec<String>> = HashMap::new();
        for (k, v) in req.headers() {
            if let Ok(s) = v.to_str() {
                headers_map
                    .entry(k.as_str().to_owned())
                    .or_default()
                    .push(s.to_owned());
            }
        }
        let body = to_bytes(req.into_body(), 16 << 20)
            .await
            .map_err(|_| Context::invalid())?;
        let mut res = (
            StatusCode::IM_A_TEAPOT,
            axum::Json(json!({
                "method": method,
                "uri": uri_str,
                "host": host,
                "ip": ip.to_string(),
                "headers": headers_map,
                "body": String::from_utf8_lossy(&body),
            })),
        )
            .into_response();
        res.headers_mut()
            .insert("x-example", HeaderValue::from_static("one"));
        res.headers_mut()
            .append(header::SET_COOKIE, HeaderValue::from_static("a=1"));
        res.headers_mut()
            .append(header::SET_COOKIE, HeaderValue::from_static("b=2"));
        return Ok(res);
    }

    if decoded_path == "/api/example/core" && method == "GET" {
        let auth = req
            .headers()
            .get("authorization")
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_owned();
        let url = format!("{}/api/projects", ctx.local_addr());
        let resp = reqwest::Client::new()
            .get(url)
            .header("Authorization", auth)
            .send()
            .await
            .map_err(Context::internal)?;
        let status =
            StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
        let body = resp.bytes().await.map_err(Context::internal)?;
        return Ok((status, [(header::CONTENT_TYPE, "application/json")], body).into_response());
    }

    if decoded_path == "/api/example/large" && method == "GET" {
        return Ok((StatusCode::OK, "traceway ".repeat(100_000)).into_response());
    }

    if decoded_path == "/api/example/stream" && method == "GET" {
        let s = state.clone();
        struct DropMark(Arc<Mutex<State>>);
        impl Drop for DropMark {
            fn drop(&mut self) {
                self.0
                    .lock()
                    .unwrap()
                    .cookies
                    .push("left the stream".into());
            }
        }
        let stream = futures_util::stream::unfold((0u64, DropMark(s)), |(i, guard)| async move {
            if i > 0 {
                tokio::time::sleep(Duration::from_millis(200)).await;
            }
            Some((
                Ok::<_, std::convert::Infallible>(axum::body::Bytes::from(format!(
                    "data: {i}\n\n"
                ))),
                (i + 1, guard),
            ))
        });
        let mut res = Response::new(Body::from_stream(stream));
        res.headers_mut().insert(
            header::CONTENT_TYPE,
            HeaderValue::from_static("text/event-stream"),
        );
        return Ok(res);
    }

    if decoded_path == "/api/example/redirect" && method == "GET" {
        let mut res = StatusCode::FOUND.into_response();
        res.headers_mut().insert(
            header::LOCATION,
            HeaderValue::from_static("https://example.com/next?a=b"),
        );
        return Ok(res);
    }

    Err(Context::err(404, "Not found"))
}
