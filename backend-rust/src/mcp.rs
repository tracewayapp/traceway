use super::*;
use axum::response::{
    Sse,
    sse::{Event, KeepAlive},
};
use tokio::sync::watch;
use traceway_cli::mcp::Server;

struct Session {
    user: i64,
    write: bool,
    last: Instant,
    _stream: watch::Sender<()>,
}
#[derive(Default)]
pub struct Sessions(Mutex<HashMap<String, Session>>);
const TIMEOUT: Duration = Duration::from_secs(3600);
impl Sessions {
    pub fn prune(&self) {
        if let Ok(mut map) = self.0.lock() {
            map.retain(|_, s| s.last.elapsed() < TIMEOUT)
        }
    }
}

fn metadata(app: &App, path: &str) -> Result<Response> {
    let base = app.url.trim_end_matches('/');
    let scopes = ["traceway:read", "traceway:write"];
    let key = path.trim_start_matches("/.well-known/oauth-");
    let value = match key {
        "authorization-server" => json!({
            "issuer":base,"authorization_endpoint":format!("{base}/oauth/authorize"),
            "token_endpoint":format!("{base}/api/auth/token"),
            "device_authorization_endpoint":format!("{base}/api/auth/device/authorize"),
            "registration_endpoint":format!("{base}/api/oauth/register"),
            "grant_types_supported":["authorization_code","urn:ietf:params:oauth:grant-type:device_code","refresh_token"],
            "response_types_supported":["code"],"code_challenge_methods_supported":["S256"],
            "token_endpoint_auth_methods_supported":["none"],"scopes_supported":scopes
        }),
        "protected-resource" | "protected-resource/mcp" | "protected-resource/mcp/write" => {
            let suffix = key.trim_start_matches("protected-resource");
            json!({"resource":format!("{base}{suffix}"),"authorization_servers":[base],"scopes_supported":match suffix{
                "/mcp"=>&scopes[..1],"/mcp/write"=>&scopes[1..],_=>&scopes[..]
            }})
        }
        _ => return Err(err(404, "")),
    };
    Ok(Json(value).into_response())
}

pub async fn handle(app: Arc<App>, req: Request) -> Result<Response> {
    let (parts, body) = req.into_parts();
    let path = parts.uri.path().trim_end_matches('/');
    if path.starts_with("/.well-known/oauth-") && parts.method == "GET" {
        return metadata(&app, path);
    }
    let write = path == "/mcp/write";
    let header = |k: &str| {
        parts
            .headers
            .get(k)
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
    };
    let fields: Vec<_> = header("authorization").split_whitespace().collect();
    let bearer = fields.len() == 2 && fields[0].eq_ignore_ascii_case("bearer");
    let token = if bearer { fields[1] } else { "" }.to_string();
    let check = app.clone();
    let (who, token) = tokio::task::spawn_blocking(move || (auth::identity(&check, &token), token))
        .await
        .map_err(internal)?;
    let challenge = |status: StatusCode, code: &str, text: &'static str| {
        let headers = [("content-type", "text/plain; charset=utf-8")];
        let mut res = (status, headers, text).into_response();
        let base = app.url.trim_end_matches('/');
        let mut value = "Bearer ".to_string();
        if !code.is_empty() {
            value += &format!("error=\"{code}\", ");
        }
        value +=
            &format!("resource_metadata=\"{base}/.well-known/oauth-protected-resource{path}\"");
        if write {
            value += ", scope=\"traceway:write\"";
        }
        if let Ok(value) = value.parse() {
            res.headers_mut().insert("www-authenticate", value);
        }
        Ok(res)
    };
    let user = match who {
        _ if !bearer => return challenge(StatusCode::UNAUTHORIZED, "", "no bearer token\n"),
        Ok(user) if write && (user.kind == "session" || user.scope != "traceway:write") => {
            return challenge(
                StatusCode::FORBIDDEN,
                "insufficient_scope",
                "insufficient scope\n",
            );
        }
        Ok(user) => user.id,
        Err(Error(401, ..)) => {
            return challenge(StatusCode::UNAUTHORIZED, "invalid_token", "invalid token\n");
        }
        Err(e) => return Err(e),
    };
    let session = header("mcp-session-id").to_owned();
    let stream = {
        let mut sessions = app.mcp.0.lock().map_err(internal)?;
        if session.is_empty() {
            None
        } else {
            let s = sessions
                .get_mut(&session)
                .filter(|s| s.write == write && s.user == user && s.last.elapsed() < TIMEOUT)
                .ok_or(err(404, "Session not found"))?;
            match parts.method.as_str() {
                "DELETE" => {
                    sessions.remove(&session);
                    return Ok(StatusCode::NO_CONTENT.into_response());
                }
                "GET" => Some(s._stream.subscribe()),
                "POST" => {
                    s.last = Instant::now();
                    None
                }
                _ => return Err(err(405, "")),
            }
        }
    };
    if let Some(rx) = stream {
        let idle = futures_util::stream::unfold(rx, |mut rx| async move {
            rx.changed().await.ok()?;
            Some((
                Ok::<Event, std::convert::Infallible>(Event::default().comment("keepalive")),
                rx,
            ))
        });
        return Ok(Sse::new(idle)
            .keep_alive(KeepAlive::default())
            .into_response());
    }
    if parts.method != "POST" {
        return Err(err(400, "Session id required"));
    }
    if !header("content-type").starts_with("application/json") {
        return Err(err(415, ""));
    }
    let accept = header("accept");
    if !accept.contains("application/json") || !accept.contains("text/event-stream") {
        return Err(err(406, ""));
    }
    let request: Value = parse(&body::read(body, "mcp", 8 << 20, false).await?)?;
    let init = request["method"] == "initialize";
    if session.is_empty() && !init {
        return Err(err(400, "Session id required"));
    }
    let local = app.local.clone();
    let base = app.url.clone();
    let reply = tokio::task::spawn_blocking(move || {
        Server::bearer(local, base, token, String::new(), write)
            .map(|mut server| server.rpc(&request))
    })
    .await
    .map_err(internal)?
    .map_err(internal)?;
    let Some(mut reply) = reply else {
        return Ok(StatusCode::ACCEPTED.into_response());
    };
    if let Some(info) = reply.pointer_mut("/result/serverInfo/version") {
        *info = "0.0.1".into();
    }
    let mut res = (
        [
            ("content-type", "text/event-stream"),
            ("cache-control", "no-cache"),
        ],
        format!("event: message\ndata: {reply}\n\n"),
    )
        .into_response();
    if init {
        let key = Uuid::new_v4().simple().to_string();
        app.mcp.0.lock().map_err(internal)?.insert(
            key.clone(),
            Session {
                user,
                write,
                last: Instant::now(),
                _stream: watch::channel(()).0,
            },
        );
        res.headers_mut()
            .insert("mcp-session-id", key.parse().map_err(internal)?);
    }
    Ok(res)
}
