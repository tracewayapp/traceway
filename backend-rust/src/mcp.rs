use super::*;
use crate::http::scope::blocking;
use crate::http::{
    any_origin,
    body::{self, Pace},
    cross_origin,
    extract::BaseUrl,
};
use axum::{
    body::{Body, Bytes},
    extract::State,
    http::{HeaderName, Method, Uri, header},
    routing::get,
};
use std::convert::Infallible;
use tokio::sync::watch;
use traceway_cli::mcp::Server;
/// The version Go's server reports over HTTP, written into Go's own initialize answer.
static SERVER_VERSION: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
    regex::Regex::new(r#"("serverInfo":\{[^{}]*"version":)"[^"]*""#).unwrap()
});

struct Session {
    user: i64,
    write: bool,
    last: Instant,
    busy: usize,
    stream: Arc<()>,
    _closed: watch::Sender<()>,
}
impl Session {
    fn live(&self) -> bool {
        self.busy > 0 || self.last.elapsed() < TIMEOUT
    }
}
#[derive(Default)]
pub struct Sessions(Mutex<HashMap<String, Session>>);
const TIMEOUT: Duration = Duration::from_secs(3600);
const VERSIONS: [&str; 5] = [
    "2026-07-28",
    "2025-11-25",
    "2025-06-18",
    "2025-03-26",
    "2024-11-05",
];
const BODY_LIMIT: usize = 4 << 20;
impl Sessions {
    pub fn prune(&self) {
        self.0.guard().retain(|_, s| s.live())
    }
}

fn metadata(base: &str, path: &str) -> Result<Response> {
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

fn plain(status: u16, text: &str) -> Result<Response> {
    Ok((
        StatusCode::from_u16(status).map_err(internal)?,
        [("content-type", "text/plain; charset=utf-8")],
        format!("{text}\n"),
    )
        .into_response())
}

fn rpc_error(id: Option<&Value>, code: i64, message: &str, data: Option<String>) -> String {
    let mut error = format!("{{\"code\":{code},\"message\":{}", json!(message));
    if let Some(data) = data {
        error += &format!(",\"data\":{data}");
    }
    match id {
        Some(id) => format!("{{\"jsonrpc\":\"2.0\",\"id\":{id},\"error\":{error}}}}}"),
        None => format!("{{\"jsonrpc\":\"2.0\",\"error\":{error}}}}}"),
    }
}

fn rejected(
    id: Option<&Value>,
    code: i64,
    message: &str,
    data: Option<String>,
) -> Result<Response> {
    Ok((
        StatusCode::BAD_REQUEST,
        [("content-type", "application/json")],
        rpc_error(id, code, message, data),
    )
        .into_response())
}

fn quote(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' => out += "\\\"",
            '\\' => out += "\\\\",
            '\n' => out += "\\n",
            '\r' => out += "\\r",
            '\t' => out += "\\t",
            '\u{7}' => out += "\\a",
            '\u{8}' => out += "\\b",
            '\u{c}' => out += "\\f",
            '\u{b}' => out += "\\v",
            c if (c as u32) < 0x20 || c == '\u{7f}' => out += &format!("\\x{:02x}", c as u32),
            c if c.is_control() => out += &format!("\\u{:04x}", c as u32),
            c => out.push(c),
        }
    }
    out + "\""
}

fn loopback(addr: &str) -> bool {
    let host = match addr.rsplit_once(':') {
        Some((host, port))
            if !port.contains(']')
                && (host.starts_with('[') && host.ends_with(']') || !host.contains(':')) =>
        {
            host.trim_start_matches('[').trim_end_matches(']')
        }
        _ => addr.trim_matches(|c| c == '[' || c == ']'),
    };
    host.eq_ignore_ascii_case("localhost")
        || host.parse::<IpAddr>().is_ok_and(|ip| ip.is_loopback())
}

fn accepts(value: &str) -> (bool, bool) {
    let (mut json, mut stream) = (false, false);
    for token in value.split(',') {
        match token
            .split(';')
            .next()
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "application/json" | "application/*" => json = true,
            "text/event-stream" | "text/*" => stream = true,
            "*/*" => (json, stream) = (true, true),
            _ => {}
        }
    }
    (json, stream)
}

fn json_media(value: &str) -> bool {
    let mut parts = value.split(';');
    let base = parts.next().unwrap_or_default().trim();
    let token = |s: &str| {
        !s.is_empty()
            && s.bytes()
                .all(|b| b.is_ascii_graphic() && !b"()<>@,;:\\\"/[]?=".contains(&b))
    };
    let params = parts.all(|p| {
        let p = p.trim();
        p.is_empty() || p.split_once('=').is_some_and(|(k, _)| token(k.trim()))
    });
    params && base.eq_ignore_ascii_case("application/json")
}

enum Message {
    Request {
        id: Option<Value>,
        method: String,
        params: Option<(Vec<u8>, Value)>,
    },
    Reply,
}

const WIRE: Ty = Ty::Struct(
    "jsonrpc2.wireDecode",
    &[
        ("jsonrpc", Ty::Str),
        ("id", Ty::Any),
        ("method", Ty::Any),
        ("params", Ty::Any),
        ("result", Ty::Any),
        (
            "error",
            Ty::Struct(
                "jsonrpc2.WireError",
                &[("code", Ty::I64), ("message", Ty::Str), ("data", Ty::Any)],
            ),
        ),
    ],
);

fn decode(raw: &[u8]) -> std::result::Result<Message, String> {
    let p = Parser::new(raw);
    p.typed(0, &WIRE)
        .map_err(|e| format!("unmarshaling jsonrpc message: {e}"))?;
    let (mut tag, mut id, mut method, mut params) = (String::new(), None, None, None);
    for (key, start, end) in p.fields(0) {
        let value = &raw[start..end];
        match key.as_str() {
            "jsonrpc" if value[0] == b'"' => tag = p.text(start),
            "id" => id = Some(value),
            "method" => method = Some(value),
            "params" => params = Some(value),
            _ => {}
        }
    }
    if tag != "2.0" {
        return Err(format!(
            "invalid message version tag {}; expected \"2.0\"",
            quote(&tag)
        ));
    }
    let id = match id.filter(|v| *v != b"null") {
        None => None,
        Some(v) if v[0] == b'"' => Some(Value::String(Parser::new(v).text(0))),
        Some(v) if v[0] == b'-' || v[0].is_ascii_digit() => {
            let text = String::from_utf8_lossy(v);
            Some(json!(match text.parse::<i64>() {
                Ok(n) => n,
                Err(_) => match text.parse::<f64>() {
                    Ok(f) if f.is_finite() => {
                        if (i64::MIN as f64..-(i64::MIN as f64)).contains(&f) {
                            f as i64
                        } else {
                            i64::MIN
                        }
                    }
                    _ => return Err(format!("parse error: invalid numeric ID {}", quote(&text))),
                },
            }))
        }
        Some(v) => {
            return Err(format!(
                "parse error: invalid ID type {}",
                match v[0] {
                    b'{' => "map[string]interface {}",
                    b'[' => "[]interface {}",
                    _ => "bool",
                }
            ));
        }
    };
    let Some(method) = method else {
        return match id {
            None => Err("invalid request".into()),
            Some(_) => Ok(Message::Reply),
        };
    };
    let method = match method[0] {
        b'n' => String::new(),
        b'"' => Parser::new(method).text(0),
        _ => {
            return Err(format!(
                "unmarshaling jsonrpc message: {}",
                Parser::new(method).mismatch(0, "string")
            ));
        }
    };
    let params = params.map(|raw| (raw.to_vec(), Parser::new(raw).build(0)));
    Ok(Message::Request { id, method, params })
}

fn read_batch(body: &[u8]) -> std::result::Result<(Vec<Message>, bool), String> {
    let (start, end) = unmarshal(body).map_err(|e| format!("unmarshaling jsonrpc message: {e}"))?;
    let raw = &body[start..end];
    match raw[0] {
        b'n' => Err("empty batch".into()),
        b'[' => {
            let p = Parser::new(raw);
            let items = p.items(0);
            if items.is_empty() {
                return Err("empty batch".into());
            }
            let messages = items
                .into_iter()
                .map(|(s, e)| decode(&raw[s..e]))
                .collect::<std::result::Result<_, _>>()?;
            Ok((messages, true))
        }
        _ => Ok((vec![decode(raw)?], false)),
    }
}

/// Go SDK method table: (notification, params may be missing).
fn method_info(method: &str) -> Option<(bool, bool)> {
    Some(match method {
        "completion/complete"
        | "initialize"
        | "prompts/get"
        | "tools/call"
        | "resources/read"
        | "logging/setLevel"
        | "resources/subscribe"
        | "subscriptions/listen"
        | "resources/unsubscribe" => (false, false),
        "server/discover"
        | "ping"
        | "prompts/list"
        | "tools/list"
        | "resources/list"
        | "resources/templates/list"
        | "skills/list"
        | "skills/get" => (false, true),
        "notifications/cancelled"
        | "notifications/initialized"
        | "notifications/roots/list_changed" => (true, true),
        "notifications/progress" => (true, false),
        _ => return None,
    })
}

const META: (&str, Ty) = ("_meta", Ty::MapAny);
const CURSOR: (&str, Ty) = ("cursor", Ty::Str);
const URI: (&str, Ty) = ("uri", Ty::Str);

fn params_type(method: &str) -> Option<Ty> {
    Some(match method {
        "completion/complete" => Ty::Struct(
            "mcp.CompleteParams",
            &[
                META,
                (
                    "argument",
                    Ty::Struct(
                        "mcp.CompleteParamsArgument",
                        &[("name", Ty::Str), ("value", Ty::Str)],
                    ),
                ),
                (
                    "context",
                    Ty::Struct("mcp.CompleteContext", &[("arguments", Ty::MapStr)]),
                ),
                ("ref", Ty::Any),
            ],
        ),
        "prompts/get" => Ty::Struct(
            "mcp.GetPromptParams",
            &[
                META,
                ("arguments", Ty::MapStr),
                ("name", Ty::Str),
                ("inputResponses", Ty::Any),
                ("requestState", Ty::Str),
            ],
        ),
        "tools/call" => Ty::Struct(
            "mcp.CallToolParamsRaw",
            &[
                META,
                ("name", Ty::Str),
                ("arguments", Ty::Any),
                ("inputResponses", Ty::Any),
            ],
        ),
        "resources/read" => Ty::Struct(
            "mcp.ReadResourceParams",
            &[
                META,
                URI,
                ("inputResponses", Ty::Any),
                ("requestState", Ty::Str),
            ],
        ),
        "logging/setLevel" => Ty::Struct("mcp.SetLoggingLevelParams", &[META, ("level", Ty::Str)]),
        "resources/subscribe" => Ty::Struct("mcp.SubscribeParams", &[META, URI]),
        "resources/unsubscribe" => Ty::Struct("mcp.UnsubscribeParams", &[META, URI]),
        "subscriptions/listen" => Ty::Struct(
            "mcp.SubscriptionsListenParams",
            &[
                META,
                (
                    "notifications",
                    Ty::Struct(
                        "mcp.NotificationSubscriptions",
                        &[
                            ("toolsListChanged", Ty::Bool),
                            ("promptsListChanged", Ty::Bool),
                            ("resourcesListChanged", Ty::Bool),
                            ("resourceSubscriptions", Ty::Any),
                        ],
                    ),
                ),
            ],
        ),
        "ping" => Ty::Struct("mcp.PingParams", &[META]),
        "prompts/list" => Ty::Struct("mcp.ListPromptsParams", &[META, CURSOR]),
        "tools/list" => Ty::Struct("mcp.ListToolsParams", &[META, CURSOR]),
        "resources/list" => Ty::Struct("mcp.ListResourcesParams", &[META, CURSOR]),
        "resources/templates/list" => {
            Ty::Struct("mcp.ListResourceTemplatesParams", &[META, CURSOR])
        }
        "skills/list" => Ty::Struct("mcpserver.listSkillsParams", &[META, CURSOR]),
        "skills/get" => Ty::Struct("mcpserver.getSkillParams", &[META, URI]),
        _ => return None,
    })
}

fn sse(body: String) -> Body {
    Body::from_stream(futures_util::stream::once(async move {
        Ok::<_, Infallible>(Bytes::from(body))
    }))
}

pub fn routes() -> axum::Router<Arc<App>> {
    let transport = || get(handle).post(handle).delete(handle);
    let discovery = axum::Router::new()
        .route("/.well-known/oauth-{resource}", get(describe))
        .route(
            "/.well-known/oauth-protected-resource/{*path}",
            get(describe),
        );
    let transports = axum::Router::new()
        .route("/mcp", transport())
        .route("/mcp/", transport())
        .route("/mcp/write", transport())
        .route("/mcp/write/", transport());
    let methods = [Method::GET, Method::POST, Method::DELETE];
    let transport_cors = cors(methods).expose_headers([SESSION, header::WWW_AUTHENTICATE]);
    cross_origin(discovery, cors([Method::GET])).merge(cross_origin(transports, transport_cors))
}

const SESSION: HeaderName = HeaderName::from_static("mcp-session-id");

/// Lets a client that runs in a browser connect.
pub fn cors<const M: usize>(methods: [Method; M]) -> tower_http::cors::CorsLayer {
    any_origin(methods)
        .allow_headers([
            header::AUTHORIZATION,
            header::CONTENT_TYPE,
            header::ACCEPT,
            SESSION,
            HeaderName::from_static("mcp-protocol-version"),
            HeaderName::from_static("last-event-id"),
        ])
        .max_age(Duration::from_secs(600))
}

async fn describe(BaseUrl(base): BaseUrl, uri: Uri) -> Result<Response> {
    metadata(&base, uri.path())
}

async fn handle(State(app): State<Arc<App>>, req: Request) -> Result<Response> {
    let (parts, body) = req.into_parts();
    let path = parts.uri.path().trim_end_matches('/');
    let write = path == "/mcp/write";
    let base = origin::issuer(&app.url, &parts.headers);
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
    let (who, token) = blocking(move || (auth::identity(&check, &token), token)).await?;
    let challenge = |status: StatusCode, code: &str, text: &'static str| {
        let headers = [("content-type", "text/plain; charset=utf-8")];
        let mut res = (status, headers, text).into_response();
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
        Err(e) if e.status() == 401 => {
            return challenge(StatusCode::UNAUTHORIZED, "invalid_token", "invalid token\n");
        }
        Err(e) => return Err(e),
    };
    let peer = parts.extensions.get::<ConnectInfo<SocketAddr>>();
    let host = parts
        .headers
        .get("host")
        .and_then(|v| v.to_str().ok())
        .or(parts.uri.authority().map(|a| a.as_str()))
        .unwrap_or_default();
    if peer.is_some_and(|p| p.0.ip().to_canonical().is_loopback()) && !loopback(host) {
        return plain(
            403,
            &format!("Forbidden: invalid Host header {}", quote(host)),
        );
    }
    let version = header("mcp-protocol-version");
    let unsupported = || {
        plain(
            400,
            &format!(
                "Bad Request: Unsupported protocol version (supported versions: {})",
                VERSIONS.join(",")
            ),
        )
    };
    let bad_version = !version.is_empty() && !VERSIONS.contains(&version) && version < VERSIONS[0];
    let session = header("mcp-session-id").to_owned();
    let lookup = || -> std::result::Result<(), Result<Response>> {
        let sessions = app.mcp.0.guard();
        match sessions
            .get(&session)
            .filter(|s| s.write == write && s.live())
        {
            None => Err(plain(404, "session not found")),
            Some(s) if s.user != user => Err(plain(403, "session user mismatch")),
            Some(_) if bad_version => Err(unsupported()),
            Some(_) => Ok(()),
        }
    };
    match parts.method.as_str() {
        "GET" => {
            if !accepts(&header_values(&parts, "accept")).1 {
                return plain(
                    400,
                    "Accept must contain 'text/event-stream' for GET requests",
                );
            }
            if session.is_empty() {
                return plain(400, "Bad Request: GET requires an Mcp-Session-Id header");
            }
            if let Err(res) = lookup() {
                return res;
            }
            if parts.headers.contains_key("last-event-id") {
                let id = header("last-event-id");
                let parsed = id.split('_').collect::<Vec<_>>();
                if parsed.len() != 2 || !parsed[1].parse::<i64>().is_ok_and(|n| n >= 0) {
                    return plain(400, &format!("malformed Last-Event-ID {}", quote(id)));
                }
                return plain(400, "stream replay unsupported");
            }
            let (rx, held) = {
                let sessions = app.mcp.0.guard();
                let Some(s) = sessions.get(&session) else {
                    return plain(404, "session not found");
                };
                if Arc::strong_count(&s.stream) > 1 {
                    return plain(409, "stream ID conflicts with ongoing stream");
                }
                (s._closed.subscribe(), s.stream.clone())
            };
            let stream = futures_util::stream::unfold(
                (rx, held, true),
                |(mut rx, held, first)| async move {
                    if first {
                        return Some((
                            Ok::<_, Infallible>(Bytes::from_static(b": ok\n\n")),
                            (rx, held, false),
                        ));
                    }
                    while rx.changed().await.is_ok() {}
                    None
                },
            );
            return Ok((
                [
                    ("cache-control", "no-cache, no-transform"),
                    ("content-type", "text/event-stream"),
                    ("connection", "keep-alive"),
                ],
                Body::from_stream(stream),
            )
                .into_response());
        }
        "DELETE" => {
            if session.is_empty() {
                return plain(400, "Bad Request: DELETE requires an Mcp-Session-Id header");
            }
            if let Err(res) = lookup() {
                return res;
            }
            app.mcp.0.guard().remove(&session);
            return Ok(StatusCode::NO_CONTENT.into_response());
        }
        _ => {}
    }
    if !json_media(header("content-type")) {
        return plain(415, "Content-Type must be 'application/json'");
    }
    let (json_ok, stream_ok) = accepts(&header_values(&parts, "accept"));
    if !json_ok || !stream_ok {
        return plain(
            400,
            "Accept must contain both 'application/json' and 'text/event-stream'",
        );
    }
    let existing = !session.is_empty();
    if existing {
        if let Err(res) = lookup() {
            return res;
        }
    } else if bad_version {
        return unsupported();
    }
    let key = if existing {
        session.clone()
    } else {
        Uuid::new_v4().simple().to_string()
    };
    if existing && let Some(s) = app.mcp.0.guard().get_mut(&key) {
        s.busy += 1;
    }
    let answer = post(&app, &parts, body, token, write, existing, &key, version).await;
    if existing && let Some(s) = app.mcp.0.guard().get_mut(&key) {
        s.busy -= 1;
        s.last = Instant::now();
    }
    let (res, initialized) = answer?;
    if initialized && !existing {
        app.mcp.0.guard().insert(
            key,
            Session {
                user,
                write,
                last: Instant::now(),
                busy: 0,
                stream: Arc::new(()),
                _closed: watch::channel(()).0,
            },
        );
    }
    Ok(res)
}

fn header_values(parts: &axum::http::request::Parts, name: &str) -> String {
    parts
        .headers
        .get_all(name)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .collect::<Vec<_>>()
        .join(",")
}

#[allow(clippy::too_many_arguments)]
async fn post(
    app: &Arc<App>,
    parts: &axum::http::request::Parts,
    body: Body,
    token: String,
    write: bool,
    existing: bool,
    key: &str,
    version: &str,
) -> Result<(Response, bool)> {
    let done = |res: Result<Response>| res.map(|r| (r, false));
    if parts.headers.contains_key("last-event-id") {
        return done(plain(400, "can't send Last-Event-ID for POST request"));
    }
    let body = match body::read(body, BODY_LIMIT, Pace::DASHBOARD).await {
        Ok(body) => body,
        Err(e) if e.status() == 413 => {
            return done(plain(
                413,
                &format!("request body exceeds {BODY_LIMIT} bytes"),
            ));
        }
        Err(_) => return done(plain(400, "failed to read body")),
    };
    if body.is_empty() {
        return done(plain(400, "POST requires a non-empty body"));
    }
    let (messages, batch) = match read_batch(&body) {
        Ok(read) => read,
        Err(e) => return done(plain(400, &format!("malformed payload: {e}"))),
    };
    let effective = if version.is_empty() {
        "2025-03-26"
    } else {
        version
    };
    if batch && effective >= "2025-06-18" {
        return done(plain(
            400,
            &format!(
                "JSON-RPC batching is not supported in 2025-06-18 and later (request version: {effective})"
            ),
        ));
    }
    let mut calls = 0;
    let mut initialize = false;
    for message in &messages {
        let Message::Request { id, method, params } = message else {
            continue;
        };
        let check = match method_info(method) {
            None => Err(format!(
                "JSON RPC not handled: {} unsupported",
                quote(method)
            )),
            Some((true, _)) if id.is_some() => Err(format!(
                "invalid request: unexpected id for {}",
                quote(method)
            )),
            Some((false, _)) if id.is_none() => {
                Err(format!("invalid request: missing id for {}", quote(method)))
            }
            Some((_, false)) if params.is_none() => {
                Err("invalid request: missing required \"params\"".into())
            }
            Some(_) => Ok(()),
        };
        if let Err(e) = check {
            if effective >= VERSIONS[0] && method_info(method).is_none() && id.is_some() {
                return done(Ok((
                    StatusCode::NOT_FOUND,
                    [("content-type", "application/json")],
                    rpc_error(id.as_ref(), -32601, &e, None),
                )
                    .into_response()));
            }
            return done(plain(400, &e));
        }
        initialize |= method == "initialize";
        let meta = params
            .as_ref()
            .and_then(|p| p.1["_meta"]["io.modelcontextprotocol/protocolVersion"].as_str())
            .unwrap_or_default();
        if id.is_some() && effective >= VERSIONS[0] || !meta.is_empty() {
            if method != "server/discover" {
                let data = format!(
                    "{{\"supported\":{},\"requested\":{}}}",
                    json!(&VERSIONS[1..]),
                    json!(effective)
                );
                return done(rejected(
                    id.as_ref(),
                    -32022,
                    &format!(
                        "protocol version {} is not supported by this server",
                        quote(effective)
                    ),
                    Some(data),
                ));
            }
            if version.is_empty() {
                return done(rejected(
                    id.as_ref(),
                    -32020,
                    "Mcp-Protocol-Version header is required for requests carrying \"io.modelcontextprotocol/protocolVersion\"",
                    None,
                ));
            }
            if meta.is_empty() {
                return done(rejected(
                    id.as_ref(),
                    -32602,
                    "missing or invalid _meta field \"io.modelcontextprotocol/protocolVersion\"",
                    None,
                ));
            }
            if version != meta {
                return done(rejected(
                    id.as_ref(),
                    -32020,
                    &format!(
                        "Mcp-Protocol-Version header {} does not match request io.modelcontextprotocol/protocolVersion {}",
                        quote(version),
                        quote(meta)
                    ),
                    None,
                ));
            }
        }
        if id.is_some() {
            calls += 1;
        }
    }
    if let [Message::Request { id, method, .. }] = &messages[..]
        && !batch
        && version >= VERSIONS[0]
    {
        let named = parts
            .headers
            .get("mcp-method")
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default();
        let mismatch = if named.is_empty() {
            id.is_some()
                .then(|| "missing required Mcp-Method header".to_string())
        } else {
            (named != method).then(|| format!("header mismatch: Mcp-Method header value '{named}' does not match body value '{method}'"))
        };
        if let Some(e) = mismatch {
            return done(rejected(id.as_ref(), -32020, &e, None));
        }
    }
    if calls == 0 {
        return done(Ok(StatusCode::ACCEPTED.into_response()));
    }
    let local = app.local.clone();
    let base = origin::issuer(&app.url, &parts.headers);
    let (text, initialized) = blocking(move || {
        let mut server = Server::bearer(local, base, token, String::new(), write)?;
        let mut ready = existing;
        let mut text = String::new();
        for message in &messages {
            let Message::Request {
                id: Some(id),
                method,
                params,
            } = message
            else {
                continue;
            };
            let method = method.as_str();
            let missing = params.as_ref().is_none_or(|p| p.1.is_null());
            let failed = |code, message: &str| (None, Some((code, message.to_string(), None)));
            let (result, error) = if method == "initialize" && ready {
                failed(-32603, "duplicate \"initialize\" received")
            } else if method == "server/discover" {
                failed(-32601, "method not found: \"server/discover\"")
            } else if !ready && !matches!(method, "initialize" | "ping") {
                failed(
                    -32600,
                    &format!(
                        "method {} is invalid during session initialization",
                        quote(method)
                    ),
                )
            } else if let Some(((raw, _), Ty::Struct(kind, _))) =
                params.as_ref().zip(params_type(method))
                && let Err(e) = Parser::new(raw).typed(0, &params_type(method).unwrap_or(Ty::Any))
            {
                failed(
                    -32602,
                    &format!(
                        "handling '{method}': invalid params: unmarshaling {} into a *{kind}: {e}",
                        quote_bytes(raw)
                    ),
                )
            } else if method == "initialize" && missing {
                failed(0, "handling 'initialize': missing required \"params\"")
            } else if missing && method_info(method) == Some((false, false)) {
                failed(
                    -32600,
                    &format!("handling '{method}': invalid request: missing required \"params\""),
                )
            } else if matches!(
                method,
                "completion/complete" | "resources/subscribe" | "resources/unsubscribe"
            ) {
                failed(-32601, &format!("method not found: {}", quote(method)))
            } else if method == "logging/setLevel" {
                (Some("{}".to_string()), None)
            } else if method == "subscriptions/listen" {
                failed(
                    -32602,
                    "invalid params: missing required 'notifications' field",
                )
            } else {
                let (raw, p) = params
                    .as_ref()
                    .map_or((&b"null"[..], &Value::Null), |p| (&p.0[..], &p.1));
                match server.answer(method, raw, p) {
                    traceway_cli::mcp::Answer::Result(text) if method == "initialize" => (
                        Some(
                            SERVER_VERSION
                                .replace_all(&text, "${1}\"0.0.1\"")
                                .into_owned(),
                        ),
                        None,
                    ),
                    traceway_cli::mcp::Answer::Result(text) => (Some(text), None),
                    traceway_cli::mcp::Answer::Error(code, message, data) => {
                        (None, Some((code, message, data)))
                    }
                }
            };
            let data = match (result, error) {
                (Some(result), _) => {
                    ready |= method == "initialize";
                    format!("{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{result}}}")
                }
                (None, Some((code, message, data))) => rpc_error(Some(id), code, &message, data),
                (None, None) => continue,
            };
            text += &format!("event: message\ndata: {data}\n\n");
        }
        Ok::<_, reqwest::Error>((text, ready && !existing))
    })
    .await?
    .map_err(internal)?;
    let mut res = (
        [
            ("cache-control", "no-cache, no-transform"),
            ("content-type", "text/event-stream"),
            ("connection", "keep-alive"),
            ("x-accel-buffering", "no"),
        ],
        sse(text),
    )
        .into_response();
    if initialize {
        res.headers_mut()
            .insert("mcp-session-id", key.parse().map_err(internal)?);
    }
    Ok((res, initialized))
}

/// The Go SDK decodes JSON-RPC with segmentio/encoding/json; this follows its parser,
/// so a body is accepted, refused and described exactly as there.
#[derive(Clone, Copy)]
enum Ty {
    Str,
    I64,
    Bool,
    Any,
    MapAny,
    MapStr,
    Struct(&'static str, &'static [(&'static str, Ty)]),
}

struct TypeError {
    value: String,
    kind: String,
    parent: String,
    field: String,
}

impl std::fmt::Display for TypeError {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        if self.parent.is_empty() && self.field.is_empty() {
            write!(
                f,
                "json: cannot unmarshal {} into Go value of type {}",
                self.value, self.kind
            )
        } else {
            write!(
                f,
                "json: cannot unmarshal {} into Go struct field {}.{} of type {}",
                self.value, self.parent, self.field, self.kind
            )
        }
    }
}

fn prefix(b: &[u8]) -> &[u8] {
    &b[..b.len().min(32)]
}

fn shown(b: &[u8]) -> String {
    let mut s = String::from_utf8_lossy(prefix(b)).into_owned();
    if b.len() >= 32 {
        s += "...";
    }
    s
}

fn quoted(b: &[u8]) -> String {
    let mut v = prefix(b).to_vec();
    if b.len() >= 32 {
        v.extend_from_slice(b"...");
    }
    quote_bytes(&v)
}

fn quote_bytes(b: &[u8]) -> String {
    let mut out = String::new();
    for chunk in b.utf8_chunks() {
        let q = quote(chunk.valid());
        out += &q[1..q.len() - 1];
        for byte in chunk.invalid() {
            out += &format!("\\x{byte:02x}");
        }
    }
    format!("\"{out}\"")
}

fn space(c: u8) -> bool {
    matches!(c, b' ' | b'\t' | b'\n' | b'\r')
}

fn unmarshal(data: &[u8]) -> std::result::Result<(usize, usize), String> {
    let mut depth = 0usize;
    let (mut string, mut escaped) = (false, false);
    for &b in data {
        if string {
            match b {
                _ if escaped => escaped = false,
                b'\\' => escaped = true,
                b'"' => string = false,
                _ => {}
            }
            continue;
        }
        match b {
            b'"' => string = true,
            b'{' | b'[' => {
                depth += 1;
                if depth > 1000 {
                    return Err("json: exceeded maximum nesting depth of 1000".into());
                }
            }
            b'}' | b']' => depth = depth.saturating_sub(1),
            _ => {}
        }
    }
    let p = Parser::new(data);
    let start = p.skip(0);
    if start == data.len() {
        return Err("EOF".into());
    }
    match p.value(start) {
        Ok(end) => Ok((start, end)),
        Err((_, rest)) if rest == data.len() => Err("unexpected EOF".into()),
        Err((message, _)) => Err(message),
    }
}

struct Parser<'a> {
    b: &'a [u8],
    plain: bool,
    printable: bool,
}

type Parsed = std::result::Result<usize, (String, usize)>;

impl<'a> Parser<'a> {
    fn new(b: &'a [u8]) -> Self {
        let mut s = b;
        while let [c, rest @ ..] = s
            && space(*c)
        {
            s = rest;
        }
        while let [rest @ .., c] = s
            && space(*c)
        {
            s = rest;
        }
        Parser {
            b,
            plain: !s.contains(&b'\\'),
            printable: s.iter().all(|c| (0x20..0x7f).contains(c)),
        }
    }

    fn skip(&self, mut i: usize) -> usize {
        while i < self.b.len() && space(self.b[i]) {
            i += 1
        }
        i
    }

    fn fail(&self, at: usize, message: &str, rest: usize) -> Parsed {
        Err((format!("json: {message}: {}", shown(&self.b[at..])), rest))
    }

    fn value(&self, i: usize) -> Parsed {
        let b = self.b;
        let end = b.len();
        if i == end {
            return self.fail(i, "unexpected end of JSON input", i);
        }
        match b[i] {
            b'{' => self.composite(i, b'}'),
            b'[' => self.composite(i, b']'),
            b'"' => self.string(i),
            c @ (b'n' | b't' | b'f') => {
                let word: &[u8] = match c {
                    b'n' => b"null",
                    b't' => b"true",
                    _ => b"false",
                };
                if b[i..].starts_with(word) {
                    Ok(i + word.len())
                } else if end - i < word.len() {
                    self.fail(i, "unexpected end of JSON input", end)
                } else {
                    let word = String::from_utf8_lossy(word);
                    self.fail(i, &format!("expected '{word}' but found invalid token"), i)
                }
            }
            b'-' | b'0'..=b'9' => self.number(i),
            c => self.fail(
                i,
                &format!(
                    "invalid character '{}' looking for beginning of value",
                    c as char
                ),
                i,
            ),
        }
    }

    fn number(&self, start: usize) -> Parsed {
        let b = self.b;
        let end = b.len();
        let digit = |j: usize| j < end && b[j].is_ascii_digit();
        let mut i = start;
        if b[i] == b'-' {
            i += 1;
        }
        if i == end {
            return self.fail(start, "missing number value after sign", end);
        }
        if !b[i].is_ascii_digit() {
            return self.fail(
                start,
                &format!("expected digit but got '{}'", b[i] as char),
                i,
            );
        }
        if b[i] == b'0' {
            i += 1;
            if i == end || !matches!(b[i], b'.' | b'e' | b'E') {
                return Ok(i);
            }
        }
        while digit(i) {
            i += 1
        }
        if i < end && b[i] == b'.' {
            i += 1;
            if i == end {
                return self.fail(start, "expected decimal part after '.'", end);
            }
            if !b[i].is_ascii_digit() {
                return self.fail(
                    start,
                    &format!("expected digit but found '{}'", b[i] as char),
                    i,
                );
            }
            while digit(i) {
                i += 1
            }
        }
        if i < end && matches!(b[i], b'e' | b'E') {
            i += 1;
            if i < end && matches!(b[i], b'+' | b'-') {
                i += 1;
            }
            if i == end {
                return self.fail(start, "missing exponent in number", end);
            }
            if !b[i].is_ascii_digit() {
                return self.fail(
                    start,
                    &format!("expected digit but found '{}'", b[i] as char),
                    end,
                );
            }
            while digit(i) {
                i += 1
            }
        }
        Ok(i)
    }

    fn unicode(&self, k: usize) -> std::result::Result<(), (String, usize)> {
        let b = self.b;
        if b.len() - k < 4 {
            return Err((
                format!(
                    "json: unicode code point must have at least 4 characters: {}",
                    shown(&b[k..])
                ),
                b.len() - k,
            ));
        }
        let hex = &b[k..k + 4];
        if !hex[0].is_ascii_hexdigit() {
            let inner = format!(
                "json: expected hexadecimal digit but found '{}': {}",
                hex[0] as char,
                shown(hex)
            );
            return Err((
                format!(
                    "json: parsing unicode code point: {inner}: {}",
                    shown(&b[k..])
                ),
                4,
            ));
        }
        if !hex.iter().all(u8::is_ascii_hexdigit) {
            return Err((
                format!("json: invalid unicode code point: {}", shown(&b[k..])),
                4,
            ));
        }
        Ok(())
    }

    fn string(&self, i: usize) -> Parsed {
        let b = self.b;
        let end = b.len();
        if end - i < 2 {
            return self.fail(i, "unexpected end of JSON input", end);
        }
        if b[i] != b'"' {
            return self.fail(i, "expected '\"' at the beginning of a string value", i);
        }
        let Some(n) = b[i + 1..].iter().position(|&c| c == b'"') else {
            return self.fail(i, "missing '\"' at the end of a string value", end);
        };
        let inner = &b[i + 1..i + 1 + n];
        if (self.plain || !inner.contains(&b'\\'))
            && (self.printable || inner.iter().all(|c| (0x20..0x7f).contains(c)))
        {
            return Ok(i + n + 2);
        }
        let mut j = i + 1;
        while j < end {
            match b[j] {
                b'\\' => {
                    j += 1;
                    if j < end {
                        match b[j] {
                            b'"' | b'\\' | b'/' | b'n' | b'r' | b't' | b'f' | b'b' => {}
                            b'u' => {
                                if let Err((message, n)) = self.unicode(j + 1) {
                                    return Err((message, j + 1 + n));
                                }
                                j += 4;
                            }
                            c => {
                                return self.fail(
                                    i,
                                    &format!(
                                        "invalid character '{}' in string escape code",
                                        c as char
                                    ),
                                    i,
                                );
                            }
                        }
                    }
                }
                b'"' => return Ok(j + 1),
                c if c < 0x20 => {
                    return self.fail(
                        i,
                        &format!("invalid character '{}' in string escape code", c as char),
                        i,
                    );
                }
                _ => {}
            }
            j += 1;
        }
        self.fail(i, "missing '\"' at the end of a string value", end)
    }

    fn composite(&self, i: usize, close: u8) -> Parsed {
        let b = self.b;
        let end = b.len();
        let object = close == b'}';
        if end - i < 2 {
            return self.fail(i, "unexpected end of JSON input", end);
        }
        let mut j = i + 1;
        let mut count = 0;
        loop {
            j = self.skip(j);
            if j == end {
                let message = if object {
                    "cannot decode object from empty input"
                } else {
                    "missing closing ']' after array value"
                };
                return self.fail(j, message, j);
            }
            if b[j] == close {
                return Ok(j + 1);
            }
            if count != 0 {
                if b[j] != b',' {
                    let what = if object {
                        "object field value"
                    } else {
                        "array element"
                    };
                    return self.fail(
                        j,
                        &format!("expected ',' after {what} but found '{}'", b[j] as char),
                        j,
                    );
                }
                j = self.skip(j + 1);
                if j == end {
                    return self.fail(j, "unexpected end of JSON input", j);
                }
                if b[j] == close {
                    return self.fail(j, "unexpected trailing comma after object field", j);
                }
            }
            if object {
                j = self.skip(self.string(j)?);
                if j == end {
                    return self.fail(j, "unexpected EOF after object field key", j);
                }
                if b[j] != b':' {
                    return self.fail(
                        j,
                        &format!(
                            "expected ':' after object field key but found '{}'",
                            b[j] as char
                        ),
                        j,
                    );
                }
                j = self.skip(j + 1);
            }
            j = self.value(j)?;
            count += 1;
        }
    }

    fn text(&self, i: usize) -> String {
        let end = self.string(i).unwrap_or(i + 1);
        let s = &self.b[i + 1..end.saturating_sub(1).max(i + 1)];
        let mut out: Vec<u8> = Vec::with_capacity(s.len());
        let mut k = 0;
        let hex = |k: usize| {
            s.get(k..k + 4)
                .filter(|h| h.iter().all(u8::is_ascii_hexdigit))
                .and_then(|h| std::str::from_utf8(h).ok())
                .and_then(|h| u32::from_str_radix(h, 16).ok())
        };
        while k < s.len() {
            if s[k] != b'\\' || k + 1 >= s.len() {
                out.push(s[k]);
                k += 1;
                continue;
            }
            k += 1;
            let c = match s[k] {
                b'n' => b'\n',
                b'r' => b'\r',
                b't' => b'\t',
                b'b' => 8,
                b'f' => 12,
                b'u' => {
                    let mut r = hex(k + 1).unwrap_or(0xfffd);
                    k += 5;
                    if (0xd800..0xe000).contains(&r) {
                        r = match s.get(k..k + 2) == Some(b"\\u") {
                            false => 0xfffd,
                            true => match hex(k + 2) {
                                Some(low @ 0xdc00..0xe000) if r < 0xdc00 => {
                                    k += 6;
                                    0x10000 + ((r - 0xd800) << 10) + (low - 0xdc00)
                                }
                                _ => 0xfffd,
                            },
                        };
                    }
                    let c = char::from_u32(r).unwrap_or('\u{fffd}');
                    out.extend_from_slice(c.encode_utf8(&mut [0; 4]).as_bytes());
                    continue;
                }
                c => c,
            };
            out.push(c);
            k += 1;
        }
        String::from_utf8_lossy(&out).into_owned()
    }

    fn fields(&self, i: usize) -> Vec<(String, usize, usize)> {
        let mut out = vec![];
        if self.b.get(i) != Some(&b'{') {
            return out;
        }
        let mut j = self.skip(i + 1);
        while j < self.b.len() && self.b[j] == b'"' {
            let key = self.text(j);
            let Ok(after) = self.string(j) else { break };
            let start = self.skip(self.skip(after) + 1);
            let Ok(end) = self.value(start) else { break };
            out.push((key, start, end));
            j = self.skip(end);
            if self.b.get(j) == Some(&b',') {
                j = self.skip(j + 1);
            }
        }
        out
    }

    fn items(&self, i: usize) -> Vec<(usize, usize)> {
        let mut out = vec![];
        let mut j = self.skip(i + 1);
        while j < self.b.len() && self.b[j] != b']' {
            let Ok(end) = self.value(j) else { break };
            out.push((j, end));
            j = self.skip(end);
            if self.b.get(j) == Some(&b',') {
                j = self.skip(j + 1);
            }
        }
        out
    }

    fn build(&self, i: usize) -> Value {
        match self.b.get(i) {
            Some(b'{') => Value::Object(
                self.fields(i)
                    .into_iter()
                    .map(|(k, s, _)| (k, self.build(s)))
                    .collect(),
            ),
            Some(b'[') => Value::Array(
                self.items(i)
                    .into_iter()
                    .map(|(s, _)| self.build(s))
                    .collect(),
            ),
            Some(b'"') => Value::String(self.text(i)),
            Some(b't') => Value::Bool(true),
            Some(b'f') => Value::Bool(false),
            Some(b'-' | b'0'..=b'9') => self
                .number(i)
                .ok()
                .and_then(|end| serde_json::from_slice(&self.b[i..end]).ok())
                .unwrap_or(Value::Null),
            _ => Value::Null,
        }
    }

    fn mismatch(&self, i: usize, kind: &str) -> TypeError {
        TypeError {
            value: quoted(&self.b[i..]),
            kind: kind.into(),
            parent: String::new(),
            field: String::new(),
        }
    }

    fn typed(&self, i: usize, ty: &Ty) -> std::result::Result<(), TypeError> {
        let b = &self.b[i..];
        if b.starts_with(b"null") {
            return Ok(());
        }
        match *ty {
            Ty::Any => Ok(()),
            Ty::Str if b[0] == b'"' => Ok(()),
            Ty::Str => Err(self.mismatch(i, "string")),
            Ty::Bool if b.starts_with(b"true") || b.starts_with(b"false") => Ok(()),
            Ty::Bool => Err(self.mismatch(i, "bool")),
            Ty::I64 => self.int(i),
            Ty::MapAny | Ty::MapStr | Ty::Struct(..) if b.len() < 2 || b[0] != b'{' => Err(self
                .mismatch(
                    i,
                    match *ty {
                        Ty::MapAny => "map[string]interface {}",
                        Ty::MapStr => "map[string]string",
                        Ty::Struct(name, _) => name,
                        _ => "",
                    },
                )),
            Ty::MapAny => Ok(()),
            Ty::MapStr | Ty::Struct(..) => {
                for (key, start, _) in self.fields(i) {
                    let (parent, field) = match *ty {
                        Ty::Struct(name, fields) => match fields.iter().find(|f| f.0 == key) {
                            Some(f) => (name, f.1),
                            None => continue,
                        },
                        _ => ("map[string]string", Ty::Str),
                    };
                    if let Err(mut e) = self.typed(start, &field) {
                        e.parent = format!("{parent}{}", e.parent);
                        e.field = if e.field.is_empty() {
                            key
                        } else {
                            format!("{key}.{}", e.field)
                        };
                        return Err(e);
                    }
                }
                Ok(())
            }
        }
    }

    fn int(&self, i: usize) -> std::result::Result<(), TypeError> {
        let b = &self.b[i..];
        let overflow = || TypeError {
            value: format!("number {} overflows", shown(b)),
            kind: "int64".into(),
            parent: String::new(),
            field: String::new(),
        };
        let mut value: i64 = 0;
        let mut count = 0;
        if b[0] == b'-' {
            let lim = i64::MIN / 10;
            for &c in &b[1..] {
                if !c.is_ascii_digit() {
                    if count == 0 {
                        return Err(self.mismatch(i, "int64"));
                    }
                    break;
                }
                if value < lim {
                    return Err(overflow());
                }
                value = value.wrapping_mul(10);
                let x = (c - b'0') as i64;
                if value < i64::MIN.wrapping_add(x) {
                    return Err(overflow());
                }
                value -= x;
                count += 1;
            }
            count += 1;
        } else {
            while count < b.len() && b[count].is_ascii_digit() {
                let next = value
                    .wrapping_mul(10)
                    .wrapping_add((b[count] - b'0') as i64);
                if next < value {
                    return Err(overflow());
                }
                value = next;
                count += 1;
            }
            if count == 0 {
                return Err(self.mismatch(i, "int64"));
            }
        }
        if count < b.len() && matches!(b[count], b'.' | b'e' | b'E') {
            let end = self.number(i).unwrap_or(i + count + 1);
            return Err(TypeError {
                value: quoted(&self.b[i..end]),
                kind: "int64".into(),
                parent: String::new(),
                field: String::new(),
            });
        }
        Ok(())
    }
}
