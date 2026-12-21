use super::*;
use axum::body::{Body, Bytes};
use std::convert::Infallible;
use tokio::sync::watch;
use traceway_cli::mcp::Server;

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
        if let Ok(mut map) = self.0.lock() {
            map.retain(|_, s| s.live())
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
        params: Option<Value>,
    },
    Reply,
}

fn decode(value: &Value) -> std::result::Result<Message, String> {
    let wire = "unmarshaling jsonrpc message: json: cannot unmarshal";
    let empty = serde_json::Map::new();
    let object = match value {
        Value::Object(map) => map,
        Value::Null => &empty,
        v => {
            return Err(format!(
                "{wire} {} into Go value of type jsonrpc2.wireDecode",
                quote(&v.to_string())
            ));
        }
    };
    let tag = match object.get("jsonrpc") {
        None | Some(Value::Null) => "",
        Some(Value::String(s)) => s,
        Some(v) => {
            return Err(format!(
                "{wire} {} into Go struct field jsonrpc2.wireDecode.jsonrpc of type string",
                quote(&v.to_string())
            ));
        }
    };
    if tag != "2.0" {
        return Err(format!(
            "invalid message version tag {}; expected \"2.0\"",
            quote(tag)
        ));
    }
    let id = match object.get("id") {
        None | Some(Value::Null) => None,
        Some(Value::Number(n)) => Some(json!(
            n.as_i64()
                .unwrap_or_else(|| n.as_f64().unwrap_or_default() as i64)
        )),
        Some(Value::String(s)) => Some(json!(s)),
        Some(Value::Bool(_)) => return Err("parse error: invalid ID type bool".into()),
        Some(Value::Object(_)) => {
            return Err("parse error: invalid ID type map[string]interface {}".into());
        }
        Some(Value::Array(_)) => return Err("parse error: invalid ID type []interface {}".into()),
    };
    match object.get("method") {
        Some(method) => Ok(Message::Request {
            id,
            method: match method {
                Value::Null => String::new(),
                Value::String(s) => s.clone(),
                v => {
                    return Err(format!(
                        "{wire} {} into Go value of type string",
                        quote(&v.to_string())
                    ));
                }
            },
            params: object.get("params").cloned(),
        }),
        None if id.is_none() => Err("invalid request".into()),
        None => Ok(Message::Reply),
    }
}

fn read_batch(body: &[u8]) -> std::result::Result<(Vec<Message>, bool), String> {
    let mut depth = 0usize;
    let (mut string, mut escaped) = (false, false);
    for &b in body {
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
                    return Err("unmarshaling jsonrpc message: json: exceeded maximum nesting depth of 1000".into());
                }
            }
            b'}' | b']' => depth = depth.saturating_sub(1),
            _ => {}
        }
    }
    let value = match serde_json::Deserializer::from_slice(body)
        .into_iter::<Value>()
        .next()
    {
        Some(Ok(value)) => value,
        Some(Err(e)) if !e.is_eof() => {
            let rest = String::from_utf8_lossy(body).trim().to_string();
            return Err(match rest.as_bytes().first() {
                Some(b'n') => format!(
                    "unmarshaling jsonrpc message: json: expected 'null' but found invalid token: {rest}"
                ),
                Some(b't') => format!(
                    "unmarshaling jsonrpc message: json: expected 'true' but found invalid token: {rest}"
                ),
                Some(b'f') => format!(
                    "unmarshaling jsonrpc message: json: expected 'false' but found invalid token: {rest}"
                ),
                _ => format!("unmarshaling jsonrpc message: json: {e}"),
            });
        }
        _ => return Err("unmarshaling jsonrpc message: unexpected EOF".into()),
    };
    match value {
        Value::Array(items) if items.is_empty() => Err("empty batch".into()),
        Value::Null => Err("empty batch".into()),
        Value::Array(items) => Ok((
            items
                .iter()
                .map(decode)
                .collect::<std::result::Result<_, _>>()?,
            true,
        )),
        value => Ok((vec![decode(&value)?], false)),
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

fn params_type(method: &str) -> Option<&'static str> {
    Some(match method {
        "completion/complete" => "mcp.CompleteParams",
        "prompts/get" => "mcp.GetPromptParams",
        "tools/call" => "mcp.CallToolParamsRaw",
        "resources/read" => "mcp.ReadResourceParams",
        "logging/setLevel" => "mcp.SetLoggingLevelParams",
        "resources/subscribe" => "mcp.SubscribeParams",
        "resources/unsubscribe" => "mcp.UnsubscribeParams",
        "subscriptions/listen" => "mcp.SubscriptionsListenParams",
        "ping" => "mcp.PingParams",
        "prompts/list" => "mcp.ListPromptsParams",
        "tools/list" => "mcp.ListToolsParams",
        "resources/list" => "mcp.ListResourcesParams",
        "resources/templates/list" => "mcp.ListResourceTemplatesParams",
        "skills/list" => "mcpserver.listSkillsParams",
        "skills/get" => "mcpserver.getSkillParams",
        _ => return None,
    })
}

fn sse(body: String) -> Body {
    Body::from_stream(futures_util::stream::once(async move {
        Ok::<_, Infallible>(Bytes::from(body))
    }))
}

pub async fn handle(app: Arc<App>, req: Request) -> Result<Response> {
    let (parts, body) = req.into_parts();
    let path = parts.uri.path().trim_end_matches('/');
    if path.starts_with("/.well-known/oauth-") && parts.method == "GET" {
        return metadata(&app, path);
    }
    if !matches!(parts.method.as_str(), "GET" | "POST" | "DELETE") {
        return Err(err(404, "Not found"));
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
        let sessions = app.mcp.0.lock().map_err(|e| Err(internal(e)))?;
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
                let sessions = app.mcp.0.lock().map_err(internal)?;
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
            app.mcp.0.lock().map_err(internal)?.remove(&session);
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
    if existing && let Some(s) = app.mcp.0.lock().map_err(internal)?.get_mut(&key) {
        s.busy += 1;
    }
    let answer = post(&app, &parts, body, token, write, existing, &key, version).await;
    if existing && let Some(s) = app.mcp.0.lock().map_err(internal)?.get_mut(&key) {
        s.busy -= 1;
        s.last = Instant::now();
    }
    let (res, initialized) = answer?;
    if initialized && !existing {
        app.mcp.0.lock().map_err(internal)?.insert(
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
    let body = match body::read(body, "mcp", BODY_LIMIT, false).await {
        Ok(body) => body,
        Err(Error(413, ..)) => {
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
            .and_then(|p| p["_meta"]["io.modelcontextprotocol/protocolVersion"].as_str())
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
    let base = app.url.clone();
    let (text, initialized) = tokio::task::spawn_blocking(move || {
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
            let missing = params.as_ref().is_none_or(Value::is_null);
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
            } else if let Some(kind) = params
                .as_ref()
                .filter(|p| !p.is_object() && !p.is_null())
                .and(params_type(method))
            {
                let raw = quote(&params.as_ref().map(Value::to_string).unwrap_or_default());
                failed(
                    -32602,
                    &format!(
                        "handling '{method}': invalid params: unmarshaling {raw} into a *{kind}: json: cannot unmarshal {raw} into Go value of type {kind}"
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
                (Some(json!({})), None)
            } else if method == "subscriptions/listen" {
                failed(
                    -32602,
                    "invalid params: missing required 'notifications' field",
                )
            } else {
                let request = json!({"jsonrpc":"2.0","id":id,"method":method,"params":params});
                let mut reply = server.rpc(&request).unwrap_or_default();
                if let Some(info) = reply.pointer_mut("/result/serverInfo/version") {
                    *info = "0.0.1".into();
                }
                match reply.get("error") {
                    Some(e) => (
                        None,
                        Some((
                            e["code"].as_i64().unwrap_or_default(),
                            e["message"].as_str().unwrap_or_default().to_string(),
                            e.get("data").map(Value::to_string),
                        )),
                    ),
                    None => (Some(reply["result"].clone()), None),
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
    .await
    .map_err(internal)?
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
