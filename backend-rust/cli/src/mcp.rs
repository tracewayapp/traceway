mod validate;
mod wire;
use super::*;
use plan::field;
use reqwest::blocking::Client;
use std::io::{Read, Write};
use std::sync::LazyLock;
use std::time::Duration;

static CATALOG: LazyLock<Value> = LazyLock::new(|| {
    serde_json::from_reader(flate2::read::GzDecoder::new(
        &include_bytes!("catalog.json.gz")[..],
    ))
    .expect("embedded MCP catalog")
});
static PARSED: LazyLock<Value> = LazyLock::new(|| {
    let mut out = json!({});
    for (edition, meta) in CATALOG.as_object().into_iter().flatten() {
        if edition == "operations" {
            continue;
        }
        for key in ["tools/list", "prompts/list"] {
            out[edition][key] = serde_json::from_str(meta[key].as_str().unwrap_or("null"))
                .expect("embedded MCP catalog");
        }
    }
    out
});

enum Access {
    Profile(Box<Session>),
    Bearer {
        client: Client,
        endpoint: String,
        token: String,
    },
}
pub struct Server {
    access: Access,
    base: String,
    project: String,
    write: bool,
    auth_hint: String,
    initialized: bool,
    version: String,
    listening: Option<String>,
}
pub enum Answer {
    Result(String),
    Error(i64, String, Option<String>),
}
const VERSIONS: [&str; 5] = [
    "2026-07-28",
    "2025-11-25",
    "2025-06-18",
    "2025-03-26",
    "2024-11-05",
];
const CANCELLED: wire::Ty = wire::Ty::Struct(
    "mcp.CancelledParams",
    &[
        ("_meta", wire::Ty::MapAny),
        ("requestId", wire::Ty::Any),
        ("reason", wire::Ty::Str),
    ],
);
const COMPLETE_REF: wire::Ty = wire::Ty::Struct(
    "mcp.wireCompleteReference",
    &[
        ("type", wire::Ty::Str),
        ("name", wire::Ty::Str),
        ("uri", wire::Ty::Str),
    ],
);
const INITIALIZE: wire::Ty = wire::Ty::Struct(
    "mcp.initializeParamsV2",
    &[
        ("_meta", wire::Ty::MapAny),
        ("protocolVersion", wire::Ty::Str),
        (
            "capabilities",
            wire::Ty::Struct("mcp.clientCapabilitiesV2", &[]),
        ),
        (
            "clientInfo",
            wire::Ty::Struct(
                "mcp.Implementation",
                &[
                    ("name", wire::Ty::Str),
                    ("title", wire::Ty::Str),
                    ("version", wire::Ty::Str),
                    ("websiteUrl", wire::Ty::Str),
                    ("description", wire::Ty::Str),
                ],
            ),
        ),
    ],
);
/// A JSON string as the Go SDK's JSON-RPC encoder writes it: no HTML escaping.
fn text(s: &str) -> String {
    serde_json::to_string(s)
        .unwrap()
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029")
}
fn inner(s: &str) -> String {
    let t = text(s);
    t[1..t.len() - 1].to_owned()
}
fn failure(message: &str) -> String {
    format!(
        "{{\"content\":[{{\"type\":\"text\",\"text\":{}}}],\"isError\":true}}",
        marshal(&json!(message))
    )
}
fn listened(id: &str) -> String {
    format!(
        "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{{\"_meta\":{{\"io.modelcontextprotocol/subscriptionId\":{id}}}}}}}"
    )
}
fn reply_error(id: &str, code: i64, message: &str, data: Option<String>) -> String {
    let data = data.map(|d| format!(",\"data\":{d}")).unwrap_or_default();
    format!(
        "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"error\":{{\"code\":{code},\"message\":{}{data}}}}}",
        text(message)
    )
}
/// Go's `json.Marshal` of a value decoded into `any`: keys sorted, HTML characters escaped and
/// every number a float64.
pub(crate) fn marshal(v: &Value) -> String {
    match v {
        Value::Object(map) => format!(
            "{{{}}}",
            map.iter()
                .map(|(k, v)| format!("{}:{}", marshal(&json!(k)), marshal(v)))
                .collect::<Vec<_>>()
                .join(",")
        ),
        Value::Array(items) => format!(
            "[{}]",
            items.iter().map(marshal).collect::<Vec<_>>().join(",")
        ),
        Value::String(s) => text(s)
            .replace('<', "\\u003c")
            .replace('>', "\\u003e")
            .replace('&', "\\u0026"),
        Value::Number(n) => match n.as_f64() {
            Some(f) => float(f),
            None => n.to_string(),
        },
        _ => v.to_string(),
    }
}
fn float(f: f64) -> String {
    let abs = f.abs();
    if abs != 0. && !(1e-6..1e21).contains(&abs) {
        let e = format!("{f:e}");
        let (mantissa, exponent) = e.split_once('e').unwrap();
        return match exponent.strip_prefix('-') {
            Some(x) => format!("{mantissa}e-{x}"),
            None => format!("{mantissa}e+{exponent}"),
        };
    }
    if f == f.trunc() && abs < 1e21 {
        return format!("{f:.0}");
    }
    let e = format!("{f:e}");
    let (mantissa, exponent) = e.split_once('e').unwrap();
    let exponent: i32 = exponent.parse().unwrap();
    let (sign, digits) = match mantissa.strip_prefix('-') {
        Some(m) => ("-", m.replace('.', "")),
        None => ("", mantissa.replace('.', "")),
    };
    let point = exponent + 1;
    if point <= 0 {
        format!("{sign}0.{}{digits}", "0".repeat(-point as usize))
    } else if point as usize >= digits.len() {
        format!(
            "{sign}{digits}{}",
            "0".repeat(point as usize - digits.len())
        )
    } else {
        format!(
            "{sign}{}.{}",
            &digits[..point as usize],
            &digits[point as usize..]
        )
    }
}
impl Server {
    pub fn bearer(
        endpoint: String,
        base: String,
        token: String,
        project: String,
        write: bool,
    ) -> std::result::Result<Self, reqwest::Error> {
        let client = Client::builder()
            .timeout(Duration::from_secs(40))
            .redirect(reqwest::redirect::Policy::none())
            .build()?;
        Ok(Self {
            access: Access::Bearer {
                client,
                endpoint,
                token,
            },
            base,
            project,
            write,
            auth_hint: "the access token was rejected; re-authenticate this MCP connection from your client (OAuth clients refresh automatically; PAT setups need a new token)".into(),
            initialized: false,
            version: String::new(),
            listening: None,
        })
    }
    fn request(
        &mut self,
        method: &str,
        path: &str,
        params: &[(&str, &str)],
        body: Option<Value>,
    ) -> Result {
        match &mut self.access {
            Access::Profile(s) => s.method(method, path, params, body),
            Access::Bearer {
                client,
                endpoint,
                token,
            } => session::send_method(client, endpoint, path, token, params, body.as_ref(), method),
        }
    }
    fn edition(&self) -> String {
        let mode = if self.write { "write" } else { "read" };
        let host = if sre::is_cloud(&self.base) {
            "cloud"
        } else {
            "self"
        };
        format!("{mode}-{host}")
    }
    fn raw(&self, key: &str) -> Option<&'static str> {
        CATALOG[self.edition()][key].as_str()
    }
    fn listed(&self, key: &str) -> &'static Value {
        &PARSED[self.edition()][key]
    }
    /// What the Go server answers to a request that passed the protocol checks: the result
    /// exactly as Go writes it, or the error.
    pub fn answer(&mut self, method: &str, raw: &[u8], p: &Value) -> Answer {
        let failed = |message: String| Answer::Error(-32602, message, None);
        let fixed = |key: &str| {
            Answer::Result(
                CATALOG[self.edition()][key]
                    .as_str()
                    .unwrap_or("{}")
                    .to_owned(),
            )
        };
        match method {
            "initialize" => {
                let asked = field(p, "protocolVersion");
                let version = if VERSIONS[1..].contains(&asked) {
                    asked
                } else {
                    VERSIONS[1]
                };
                let captured = if sre::is_cloud(&self.base) {
                    "https://cloud.tracewayapp.com"
                } else {
                    "http://traceway.invalid"
                };
                let text = self
                    .raw(method)
                    .unwrap_or("{}")
                    .replace(captured, &inner(&self.base));
                Answer::Result(text.replace(
                    "\"protocolVersion\":\"2025-11-25\"",
                    &format!("\"protocolVersion\":\"{version}\""),
                ))
            }
            "ping" | "logging/setLevel" => Answer::Result("{}".into()),
            "skills/list" if !field(p, "cursor").is_empty() => {
                failed("invalid cursor: skills/list returns every skill in one page".into())
            }
            "tools/list" | "prompts/list" | "resources/list" | "resources/templates/list"
                if !field(p, "cursor").is_empty() =>
            {
                failed("invalid params".into())
            }
            "tools/list"
            | "prompts/list"
            | "resources/list"
            | "resources/templates/list"
            | "skills/list" => fixed(method),
            "skills/get" => {
                let uri = field(p, "uri");
                match CATALOG[self.edition()]["skills"][uri].as_str() {
                    _ if uri.is_empty() => failed("missing required uri".into()),
                    Some(text) => Answer::Result(text.into()),
                    None => failed(format!("No skill is served at {uri}")),
                }
            }
            "resources/read" => {
                let uri = field(p, "uri");
                match CATALOG[self.edition()]["documents"][uri].as_str() {
                    Some(text) => Answer::Result(text.into()),
                    None => Answer::Error(
                        -32602,
                        "Resource not found".into(),
                        Some(format!("{{\"uri\":{}}}", marshal(&json!(uri)))),
                    ),
                }
            }
            "prompts/get" => {
                let name = field(p, "name");
                let Some(text) = CATALOG[self.edition()]["prompts"][name].as_str() else {
                    return failed(format!("unknown prompt {}", wire::quote(name)));
                };
                let prompt = self.listed("prompts/list")["prompts"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .find(|x| x["name"] == name);
                let argument = prompt.map(|x| &x["arguments"][0]).unwrap_or(&Value::Null);
                let key = field(argument, "name");
                let given = p["arguments"].get(key);
                if argument["required"] == true && given.is_none() {
                    return failed(format!(
                        "invalid params: missing required argument {} for prompt {}",
                        wire::quote(key),
                        wire::quote(name)
                    ));
                }
                let mut value = given.and_then(Value::as_str).unwrap_or_default();
                if name == "whats_broken" && value.is_empty() {
                    value = "1h"
                }
                let value = marshal(&json!(value));
                Answer::Result(text.replace("__MCP_AGENT_ARGUMENT__", &value[1..value.len() - 1]))
            }
            "tools/call" => {
                let name = field(p, "name");
                let Some(tool) = self.listed("tools/list")["tools"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .find(|t| t["name"] == name)
                else {
                    return failed(format!("unknown tool {}", wire::quote(name)));
                };
                let empty = json!({});
                let a = p
                    .get("arguments")
                    .filter(|v| !v.is_null())
                    .unwrap_or(&empty);
                if !a.is_object() {
                    let given = wire::Parser::new(raw)
                        .fields(0)
                        .into_iter()
                        .rfind(|f| f.0 == "arguments")
                        .map_or(&b""[..], |(_, start, end)| &raw[start..end]);
                    return Answer::Result(failure(&format!(
                        "validating \"arguments\": unmarshaling arguments: json: cannot unmarshal {} into Go value of type map[string]interface {{}}",
                        wire::quoted(given)
                    )));
                }
                if let Err(message) = validate::arguments(&tool["inputSchema"], a) {
                    return Answer::Result(failure(&message));
                }
                Answer::Result(match self.tool(name, a) {
                    Ok(result) => {
                        let out = marshal(&crate::gotypes::sorted_all(result));
                        format!(
                            "{{\"content\":[{{\"type\":\"text\",\"text\":{}}}],\"structuredContent\":{out}}}",
                            marshal(&json!(out))
                        )
                    }
                    Err(e) => {
                        let hint = match e.kind {
                            "token_expired" => &self.auth_hint,
                            "connection_failed" => &e.hint,
                            _ => "",
                        };
                        let kind = if e.kind == "usage_error" {
                            "invalid_argument"
                        } else {
                            e.kind
                        };
                        let mut message = format!("error={kind}: {}", e.message);
                        if !hint.is_empty() {
                            message += &format!(". Hint: {hint}")
                        }
                        failure(&message)
                    }
                })
            }
            _ => Answer::Error(
                -32601,
                format!("method not found: {}", wire::quote(method)),
                None,
            ),
        }
    }
    pub fn rpc(&mut self, request: &Value) -> Option<Value> {
        let id = request.get("id")?;
        let p = &request["params"];
        let line = match self.answer(field(request, "method"), p.to_string().as_bytes(), p) {
            Answer::Result(result) => {
                format!("{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{result}}}")
            }
            Answer::Error(code, message, data) => {
                reply_error(&id.to_string(), code, &message, data)
            }
        };
        crate::gojson::value(line.as_bytes()).ok()
    }
    /// One message of the stdio stream, checked and answered the way the Go SDK's stdio
    /// transport and server session do. An `Err` ends the session.
    fn serve(&mut self, raw: &[u8]) -> std::result::Result<Vec<String>, String> {
        let (messages, batch) = wire::read_batch(raw)?;
        if batch && self.version.as_str() >= "2025-06-18" {
            return Err(format!(
                "JSON-RPC batching is not supported in 2025-06-18 and later (request version: {})",
                self.version
            ));
        }
        let (mut lines, mut replies) = (vec![], vec![]);
        for message in messages {
            let wire::Message::Request { id, method, params } = message else {
                continue;
            };
            let Some(id) = id else {
                if method == "notifications/cancelled"
                    && let Some(listen) = &self.listening
                    && params.as_ref().is_some_and(|p| {
                        serde_json::from_str::<Value>(listen).is_ok_and(|id| id == p.1["requestId"])
                    })
                {
                    lines.push(listened(listen));
                    self.listening = None;
                }
                continue;
            };
            let id = id.to_string();
            let (notes, reply) = self.call(&id, &method, params.as_ref());
            lines.extend(notes);
            replies.extend(reply);
        }
        if !batch {
            lines.extend(replies);
        } else if !replies.is_empty() {
            lines.push(
                format!("[{}]", replies.join(","))
                    .replace('<', "\\u003c")
                    .replace('>', "\\u003e")
                    .replace('&', "\\u0026"),
            );
        }
        Ok(lines)
    }
    fn call(
        &mut self,
        id: &str,
        method: &str,
        params: Option<&(Vec<u8>, Value)>,
    ) -> (Vec<String>, Option<String>) {
        let error = |code: i64, message: &str| (vec![], Some(reply_error(id, code, message, None)));
        let quoted = wire::quote(method);
        let (raw, p) = params.map_or((&b""[..], &Value::Null), |(r, v)| (r.as_slice(), v));
        if method == "notifications/cancelled" {
            return match params {
                None => error(0, "EOF"),
                Some(_) => match wire::Parser::new(raw).typed(0, &CANCELLED) {
                    Err(e) => error(0, &e.to_string()),
                    Ok(()) => error(
                        -32600,
                        &format!("invalid request: unexpected id for {quoted}"),
                    ),
                },
            };
        }
        let requested = p["_meta"]["io.modelcontextprotocol/protocolVersion"]
            .as_str()
            .unwrap_or_default();
        if !requested.is_empty() && !VERSIONS.contains(&requested) {
            let data = format!(
                "{{\"supported\":{},\"requested\":{}}}",
                marshal(&json!(VERSIONS)),
                marshal(&json!(requested))
            );
            return (
                vec![],
                Some(reply_error(
                    id,
                    -32022,
                    "unsupported protocol version",
                    Some(data),
                )),
            );
        }
        if method == "server/discover" {
            return error(-32601, &format!("method not found: {quoted}"));
        }
        if !self.initialized && !matches!(method, "initialize" | "ping") {
            return error(
                -32600,
                &format!("method {quoted} is invalid during session initialization"),
            );
        }
        let Some((notification, optional)) = wire::method_info(method) else {
            return error(-32601, &format!("method not found: {quoted}"));
        };
        if notification {
            return error(
                -32600,
                &format!("invalid request: unexpected id for {quoted}"),
            );
        }
        if params.is_none() && !optional {
            return error(-32600, "invalid request: missing required \"params\"");
        }
        if method == "completion/complete"
            && let Some((_, start, end)) = wire::Parser::new(raw)
                .fields(0)
                .into_iter()
                .rfind(|f| f.0 == "ref")
            && raw[start] == b'{'
            && let Err(e) = wire::Parser::new(&raw[start..end]).typed(0, &COMPLETE_REF)
        {
            return error(
                -32602,
                &format!(
                    "handling 'completion/complete': invalid params: unmarshaling {} into a *mcp.CompleteParams: {}",
                    wire::quote_bytes(raw),
                    e.to_string().replace(
                        "Go struct field mcp.wireCompleteReference.",
                        "Go struct field mcp.CompleteParamsmcp.wireCompleteReference.ref."
                    )
                ),
            );
        }
        if method == "completion/complete"
            && let Some((_, start, end)) = wire::Parser::new(raw)
                .fields(0)
                .into_iter()
                .rfind(|f| f.0 == "ref")
            && !matches!(raw[start], b'{' | b'n')
        {
            return error(
                -32602,
                &format!(
                    "handling 'completion/complete': invalid params: unmarshaling {} into a *mcp.CompleteParams: json: cannot unmarshal {} into Go struct field mcp.CompleteParams.ref of type mcp.wireCompleteReference",
                    wire::quote_bytes(raw),
                    wire::quoted(&raw[start..end])
                ),
            );
        }
        let ty = if method == "initialize" {
            Some(INITIALIZE)
        } else {
            wire::params_type(method)
        };
        if let (Some(_), Some(ty)) = (params, ty)
            && let Err(e) = wire::Parser::new(raw).typed(0, &ty)
        {
            let wire::Ty::Struct(kind, _) = ty else {
                unreachable!()
            };
            let shown = wire::quote_bytes(raw);
            return if method == "initialize" {
                error(
                    0,
                    &format!("handling 'initialize': unmarshaling {shown} into a *{kind}: {e}"),
                )
            } else {
                error(
                    -32602,
                    &format!(
                        "handling '{method}': invalid params: unmarshaling {shown} into a *{kind}: {e}"
                    ),
                )
            };
        }
        if p.is_null() && !optional {
            return if method == "initialize" {
                error(0, "handling 'initialize': missing required \"params\"")
            } else {
                error(
                    -32600,
                    &format!("handling '{method}': invalid request: missing required \"params\""),
                )
            };
        }
        match method {
            "initialize" if self.initialized => {
                return error(-32603, "duplicate \"initialize\" received");
            }
            "completion/complete" => {
                let kind = field(&p["ref"], "type");
                return if p["ref"].is_null() {
                    error(-32602, "invalid params: missing required 'ref' field")
                } else if !matches!(kind, "ref/prompt" | "ref/resource") {
                    error(
                        -32602,
                        &format!(
                            "handling 'completion/complete': invalid params: unmarshaling {} into a *mcp.CompleteParams: unrecognized content type {}",
                            wire::quote_bytes(raw),
                            wire::quote(kind)
                        ),
                    )
                } else if field(&p["argument"], "name").is_empty() {
                    error(
                        -32602,
                        "invalid params: missing required 'argument.name' field",
                    )
                } else {
                    error(-32601, &format!("method not found: {quoted}"))
                };
            }
            "resources/subscribe" | "resources/unsubscribe" => {
                return error(-32601, &format!("method not found: {quoted}"));
            }
            "subscriptions/listen" => {
                let wanted = &p["notifications"];
                if wanted.is_null() {
                    return error(
                        -32602,
                        "invalid params: missing required 'notifications' field",
                    );
                }
                let mut shown = vec![];
                for key in [
                    "toolsListChanged",
                    "promptsListChanged",
                    "resourcesListChanged",
                ] {
                    if wanted[key] == true {
                        shown.push(format!("\"{key}\":true"))
                    }
                }
                let previous = if shown.is_empty() {
                    None
                } else {
                    self.listening.replace(id.to_owned())
                };
                let ack = format!(
                    "{{\"jsonrpc\":\"2.0\",\"method\":\"notifications/subscriptions/acknowledged\",\"params\":{{\"_meta\":{{\"io.modelcontextprotocol/subscriptionId\":{id}}},\"notifications\":{{{}}}}}}}",
                    shown.join(",")
                );
                return (
                    previous.iter().map(|p| listened(p)).chain([ack]).collect(),
                    shown.is_empty().then(|| listened(id)),
                );
            }
            _ => {}
        }
        match self.answer(method, raw, p) {
            Answer::Result(result) => {
                if method == "initialize" {
                    self.initialized = true;
                    let asked = field(p, "protocolVersion");
                    self.version = if VERSIONS[1..].contains(&asked) {
                        asked
                    } else {
                        VERSIONS[1]
                    }
                    .into();
                }
                (
                    vec![],
                    Some(format!(
                        "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{result}}}"
                    )),
                )
            }
            Answer::Error(code, message, data) => {
                (vec![], Some(reply_error(id, code, &message, data)))
            }
        }
    }

    fn tool(&mut self, name: &str, a: &Value) -> Result {
        let project = a["project_id"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or(&self.project)
            .to_string();
        let mut query = vec![];
        let org = || {
            a["organization_id"]
                .as_i64()
                .filter(|n| *n > 0)
                .ok_or_else(|| usage("organizationId must be a positive integer"))
        };
        if name == "list_projects" {
            let mut rows = self.request("GET", "projects", &[], None)?;
            for row in rows.as_array_mut().into_iter().flatten() {
                select(row, &["id", "name"])
            }
            let mut v = json!({"projects":rows});
            if !project.is_empty() {
                v["defaultProjectId"] = json!(project)
            }
            return Ok(v);
        }
        if name == "list_organization_members" {
            return self
                .request(
                    "GET",
                    &format!("organizations/{}/members", org()?),
                    &[],
                    None,
                )
                .map(|data| json!({"data":data}));
        }
        if name == "list_personal_access_tokens" {
            return self
                .request("GET", "personal-access-tokens", &[], None)
                .map(|data| json!({"data":data}));
        }
        let write = self.write;
        let no_project = || {
            fail(
                2,
                "no_project",
                format!(
                    "no project selected. Hint: pass project_id (find ids with list_projects) or set a default with '{} projects use <id>' on the host",
                    if write { "traceway-write" } else { "traceway" }
                ),
            )
        };
        let call = &mut |method: &str, path: &str, params: &[(&str, &str)], body| {
            self.request(method, path, params, body)
        };
        if let Some(out) = sre::tool(call, name, a, &project, no_project) {
            return out;
        }
        if let Some(pair) = CATALOG["operations"][name].as_str() {
            let scoped = operations::mcp_scoped(pair);
            if scoped && project.is_empty() {
                return Err(no_project());
            }
            let (method, path, body) = operations::mcp(pair, a)?;
            if name == "get_oncall_timeline" {
                query.push(("from", field(a, "from")))
            }
            query.push((
                "projectId",
                if scoped {
                    project.as_str()
                } else {
                    field(a, "project_id")
                },
            ));
            if name == "get_oncall_timeline" {
                query.push(("to", field(a, "to")))
            }
            return self.request(method, &path, &query, body);
        }
        if !matches!(name, "dashboard_library" | "get_trace") {
            if project.is_empty() {
                return Err(no_project());
            }
            query.push(("projectId", project.as_str()))
        }
        let id = || {
            a["id"]
                .as_i64()
                .filter(|n| *n > 0)
                .ok_or_else(|| usage("id must be a positive integer"))
        };
        let page = a["page"].as_i64().filter(|n| *n != 0).unwrap_or(1);
        let size = a["page_size"].as_i64().filter(|n| *n != 0).unwrap_or(20);
        if page < 1 {
            return Err(usage("page must be 1 or greater"));
        }
        if !(1..=100).contains(&size) {
            return Err(usage("page_size must be between 1 and 100"));
        }
        let pagination = json!({"page":page,"pageSize":size});
        let from_range = || Range::from_mcp(a).resolve_mcp();
        let page_str = page.to_string();
        let size_str = size.to_string();
        let mut method = "GET";
        let mut body = None;
        let mut input = camel(a);
        let path: String = match name {
            "list_checks" => "synthetics/checks".into(),
            "list_notification_rules" => "notification-rules".into(),
            "list_dashboards" => "dashboards".into(),
            "dashboard_library" => "dashboards/library".into(),
            "export_dashboard" => format!("dashboards/{}/export", id()?),
            "get_check" => format!("synthetics/checks/{}", id()?),
            "get_page" => format!("pages/{}", id()?),
            "list_sdk_config_rules" => "sdk-config/rules".into(),
            "get_post_mortem" => format!("post-mortems/{}", id()?),
            "get_slow_endpoint_config" => {
                query.push(("endpoint", field(a, "endpoint")));
                "endpoints/slow".into()
            }
            "list_post_mortems" => {
                query.extend([
                    ("page", page_str.as_str()),
                    ("pageSize", size_str.as_str()),
                    ("search", field(a, "search")),
                ]);
                for tag in a["tags"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                {
                    query.push(("tag", tag))
                }
                "post-mortems".into()
            }
            "get_trace"
            | "get_task"
            | "get_ai_trace"
            | "get_endpoint_request"
            | "get_session"
            | "get_exception_occurrence" => {
                let key = field(a, "id");
                if key.is_empty() || !key.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
                    return Err(usage("Invalid id"));
                }
                let base = match name {
                    "get_trace" => "distributed-traces",
                    "get_task" => "tasks",
                    "get_ai_trace" => "ai-traces",
                    "get_endpoint_request" => "endpoints",
                    "get_session" => "sessions",
                    _ => "exception-stack-traces/by-id",
                };
                if name != "get_session" && field(a, "recorded_at").is_empty() {
                    return Err(usage("recorded_at is required"));
                }
                if name == "get_session" && field(a, "started_at").trim().is_empty() {
                    let list = |body| self.request("POST", "sessions", &query, Some(body));
                    let Some(start) = session_start(key, list)? else {
                        return Err(usage(format!(
                            "no session {key} started in the last 30 days: pass started_at for an older session, or check project_id"
                        )));
                    };
                    input["startedAt"] = start;
                }
                input.as_object_mut().unwrap().shift_remove("id");
                body = Some(input);
                format!("{base}/{key}")
            }
            "get_exception" => {
                let hash = field(a, "hash");
                if hash.len() != 16
                    || !hash
                        .bytes()
                        .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
                {
                    return Err(usage("Invalid exception hash"));
                }
                body = Some(json!({"pagination":pagination}));
                format!("exception-stack-traces/{hash}")
            }
            "list_pages" => {
                body = Some(
                    json!({"status":a["status"].as_str().unwrap_or("active"),"pagination":pagination}),
                );
                "pages".into()
            }
            "query_metrics" => {
                let (from, to) = from_range()?;
                let mut items = vec![];
                for item in a["queries"]
                    .as_array()
                    .ok_or_else(|| usage("Missing queries"))?
                {
                    let mut q = camel(item);
                    if let Some(expr) = item["promql"].as_str() {
                        q = json!({"type":"promql","query":expr,"tagFilters":q["tagFilters"]})
                    }
                    items.push(q)
                }
                input["queries"] = json!(items);
                input["from"] = json!(from);
                input["to"] = json!(to);
                body = Some(input);
                "metrics/query".into()
            }
            "discover_metrics" => {
                let (from, to) = from_range()?;
                query.extend([("from", from.as_str()), ("to", to.as_str())]);
                let metric = field(a, "name");
                let tag = field(a, "key");
                if metric.is_empty() != tag.is_empty() {
                    return Err(usage("supply both name and key for tag-value discovery"));
                }
                if !metric.is_empty() {
                    query.extend([("name", metric), ("key", tag)]);
                    return self.request("GET", "metrics/discover/tags", &query, None);
                }
                return self.request("GET", "metrics/discover", &query, None);
            }
            "query_logs"
            | "list_endpoint_requests"
            | "list_endpoints"
            | "endpoints_chart"
            | "list_exceptions"
            | "list_sessions" => {
                let (from, to) = from_range()?;
                input["fromDate"] = json!(from);
                input["toDate"] = json!(to);
                input["pagination"] = pagination;
                let path = match name {
                    "query_logs" => "logs",
                    "list_endpoint_requests" => {
                        query.push(("endpoint", field(a, "endpoint")));
                        "endpoints/endpoint"
                    }
                    "list_endpoints" => "endpoints/grouped",
                    "endpoints_chart" => "endpoints/chart",
                    "list_sessions" => "sessions",
                    _ => {
                        input["orderBy"] = json!(match field(a, "order_by") {
                            "firstSeen" => "first_seen",
                            "count" => "count",
                            _ => "last_seen",
                        });
                        "exception-stack-traces"
                    }
                };
                body = Some(input);
                path.into()
            }
            "preview_sdk_config" => {
                body = Some(input);
                "sdk-config/preview".into()
            }
            "reorder_sdk_config_rules" => {
                if a["ids"]
                    .as_array()
                    .is_some_and(|ids| ids.iter().any(|id| id.as_i64().is_none_or(|n| n < 1)))
                {
                    return Err(usage("ids must be a positive integer"));
                }
                method = "PUT";
                body = Some(input);
                "sdk-config/rules/reorder".into()
            }
            "delete_sdk_config_rule" => {
                method = "DELETE";
                format!("sdk-config/rules/{}", id()?)
            }
            "update_sdk_config_rule" => {
                let id = id()?;
                sdk_rule(a)?;
                chrono::DateTime::parse_from_rfc3339(field(&input,"expectedUpdatedAt"))
                    .map_err(|_| usage("expected_updated_at must be the updatedAt timestamp from list_sdk_config_rules"))?;
                input.as_object_mut().unwrap().shift_remove("id");
                method = "PUT";
                body = Some(input);
                format!("sdk-config/rules/{id}")
            }
            "update_post_mortem" => {
                let path = format!("post-mortems/{}", id()?);
                if !a["content_md"].is_null() && field(a, "expected_updated_at").is_empty() {
                    return Err(usage(
                        "content_md replaces the whole body, so expected_updated_at is required: pass the updatedAt from the get_post_mortem your revision is based on",
                    ));
                }
                if a["unlink_incident"] == true
                    && a["incident_id"].as_i64().is_some_and(|id| id > 0)
                {
                    return Err(usage("pass incident_id or unlink_incident, not both"));
                }
                let mut doc = self.request("GET", &path, &query, None)?;
                post_mortem(&doc)?;
                doc["expectedUpdatedAt"] = doc["updatedAt"].clone();
                for (k, v) in input.as_object().unwrap() {
                    doc[k] = v.clone()
                }
                if a["unlink_incident"] == true {
                    doc["incidentId"] = Value::Null
                }
                method = "PUT";
                select(
                    &mut doc,
                    &[
                        "title",
                        "contentMd",
                        "tags",
                        "incidentId",
                        "expectedUpdatedAt",
                    ],
                );
                body = Some(doc);
                path
            }
            "create_dashboard_embed" => {
                let id = id()?;
                let mut stamps = vec![];
                for key in ["from", "to", "expires_at"] {
                    let raw = field(a, key);
                    stamps.push(match raw {
                        "" => None,
                        raw => Some(go_time(raw).ok_or_else(|| {
                            usage(format!(
                                "{key} must be an RFC 3339 timestamp such as 2026-06-23T14:30:00Z"
                            ))
                        })?),
                    })
                }
                let embed = documents::Embed {
                    timeframe: field(a, "timeframe").into(),
                    theme: field(a, "theme").into(),
                    tags: a["tag_filters"].as_object().cloned().unwrap_or_default(),
                    from: stamps[0],
                    to: stamps[1],
                    expires_at: stamps[2],
                    days: a["expires_in_days"].as_i64().unwrap_or_default(),
                };
                body = Some(embed.check()?);
                for (k, _) in embed.query() {
                    query.push((k, field(a, k)))
                }
                format!("dashboards/{id}/embed-token")
            }

            _ => {
                let path = match name {
                    "archive_exceptions" => "exception-stack-traces/archive".into(),
                    "unarchive_exceptions" => "exception-stack-traces/unarchive".into(),
                    "create_read_token" => {
                        let name = field(a, "name").trim();
                        if name.is_empty() {
                            return Err(usage("a token name is required"));
                        }
                        if name.chars().count() > 100 {
                            return Err(usage("the token name must be 100 characters or fewer"));
                        }
                        let days = a["expires_in_days"].as_i64().unwrap_or(0);
                        if !(0..=3650).contains(&days) {
                            return Err(usage(
                                "the expiry must be between 1 and 3650 days, or 0 for none",
                            ));
                        }
                        input = json!({"name":name,"scope":"read"});
                        if days > 0 {
                            input["expiresInDays"] = json!(days)
                        }
                        "personal-access-tokens".into()
                    }
                    "create_post_mortem" if field(a, "title").is_empty() => {
                        return Err(usage("title is required"));
                    }
                    "create_post_mortem" => "post-mortems".into(),
                    "create_sdk_config_rule" => {
                        sdk_rule(a)?;
                        "sdk-config/rules".into()
                    }
                    "import_dashboards" => {
                        let mode = a["mode"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .unwrap_or("create");
                        documents::validate_import(&a["data"], mode)?;
                        input["mode"] = json!(mode);
                        "dashboards/import".into()
                    }
                    "set_slow_endpoint" => {
                        if field(a, "endpoint").is_empty() {
                            return Err(usage("endpoint is required"));
                        }
                        "endpoints/slow".into()
                    }
                    "resolve_page" => format!("pages/{}/resolve", id()?),
                    "acknowledge_page" => format!("pages/{}/acknowledge", id()?),
                    "set_notification_rule_enabled" => {
                        format!("notification-rules/{}/toggle", id()?)
                    }
                    "snooze_notification_rule" => {
                        let id = id()?;
                        if a["duration_minutes"].as_i64().is_some_and(|n| n < 0) {
                            return Err(usage("duration_minutes must be 0 or greater"));
                        }
                        format!("notification-rules/{id}/snooze")
                    }
                    "run_check" => format!("synthetics/checks/{}/run", id()?),
                    _ => return Err(usage("Unknown tool")),
                };
                body = Some(input);
                path
            }
        };
        if body.is_some() && method == "GET" {
            method = "POST"
        }
        let mut out = self.request(method, &path, &query, body)?;
        // Older servers toggle unconditionally, even when the requested state already held.
        if name == "set_notification_rule_enabled"
            && out["enabled"].is_boolean()
            && out["enabled"] != a["enabled"]
        {
            out = self.request(method, &path, &query, Some(json!({"enabled":a["enabled"]})))?;
            if out["enabled"].is_boolean() && out["enabled"] != a["enabled"] {
                return Err(fail(
                    7,
                    "server_error",
                    "Alert rule changed concurrently, check its state",
                ));
            }
        }
        match name {
            "acknowledge_page" => out = json!({"status":"acknowledged","id":a["id"]}),
            "resolve_page" => {
                out = json!({"status":"resolved","id":a["id"],"archivedIssue":a["archive_issue"]==true})
            }
            "archive_exceptions" | "unarchive_exceptions" => {
                out = json!({"status":if name=="archive_exceptions"{"archived"}else{"unarchived"},"hashes":a["hashes"]})
            }
            "delete_sdk_config_rule" => out = json!({"status":"deleted","id":a["id"]}),
            "reorder_sdk_config_rules" => out = json!({"status":"reordered","ids":a["ids"]}),
            "set_slow_endpoint" => {
                out = json!({"status":"updated","endpoint":a["endpoint"],"offsetMs":a["offset_ms"]})
            }
            "get_exception_occurrence" => issues::filter(&mut out["exception"]),
            "get_exception" => issues::group(&mut out),
            "get_ai_trace" => ai_detail(&mut out),
            "query_logs" => log_page(&mut out),
            "list_endpoints" => endpoint_page(&mut out),
            "create_dashboard_embed" => {
                out["url"] = json!(format!(
                    "{}{}",
                    self.base.trim_end_matches('/'),
                    field(&out, "embedPath")
                ))
            }
            _ => {}
        }
        Ok(out)
    }
}
fn sdk_rule(a: &Value) -> Result<()> {
    if field(a, "name").trim().is_empty()
        || !a["conditions"].is_object()
        || !a["settings"].is_object()
    {
        return Err(usage(
            "name, conditions and settings are required; use {} conditions for all clients",
        ));
    }
    Ok(())
}
fn camel(a: &Value) -> Value {
    let mut out = json!({});
    for (k, v) in a.as_object().into_iter().flatten() {
        if matches!(k.as_str(), "project_id" | "page" | "page_size" | "since") {
            continue;
        }
        let mut words = k.split('_');
        let mut key = words.next().unwrap().to_string();
        for word in words {
            let mut chars = word.chars();
            if let Some(ch) = chars.next() {
                key.push(ch.to_ascii_uppercase());
                key.push_str(chars.as_str())
            }
        }
        out[key] = v.clone()
    }
    out
}
pub(super) fn stdio(write: bool, args: &Args) -> Result<()> {
    let bin = if write { "traceway-write" } else { "traceway" };
    let refused = |e: &str| fail(4, "not_authenticated", format!("{bin} mcp: {e}"));
    let env = |k| std::env::var(k).unwrap_or_default();
    let (url, token) = (env("TRACEWAY_URL"), env("TRACEWAY_TOKEN"));
    let profile = args.profile.as_deref().filter(|p| !p.is_empty());
    let from_env = !(url.is_empty() && token.is_empty());
    if from_env && profile.is_some() {
        eprintln!("{bin} mcp: ignoring TRACEWAY_URL/TRACEWAY_TOKEN because --profile was given");
    }
    let mut server = if from_env && profile.is_none() {
        if url.is_empty() || token.is_empty() {
            return Err(refused(
                "TRACEWAY_URL and TRACEWAY_TOKEN must be set together",
            ));
        }
        if !write && token.starts_with("tww_") {
            return Err(refused(
                "TRACEWAY_TOKEN is a write token (tww_): run 'traceway-write mcp' for write access, or use a Read only token (twp_) here",
            ));
        }
        let url = url.trim_end_matches('/').to_string();
        let project = args
            .project
            .clone()
            .filter(|p| !p.is_empty())
            .unwrap_or_else(|| env("TRACEWAY_PROJECT"));
        let mut server =
            Server::bearer(url.clone(), url, token, project, write).map_err(io_error)?;
        server.auth_hint = "the TRACEWAY_TOKEN this server was started with is expired or revoked; rotate it and restart the MCP server".into();
        server
    } else {
        let profile = Session::load(write, profile)?;
        if let Some(e) = profile
            .broken()
            .map(str::to_owned)
            .or_else(|| profile.require_profile().err().map(|e| e.message))
        {
            return Err(refused(&format!(
                "not logged in ({e}): run '{bin} login --url https://<instance>' in a terminal, then reconnect this MCP server"
            )));
        }
        Server {
            base: profile.url().to_string(),
            project: project(&profile, args).unwrap_or_default(),
            access: Access::Profile(Box::new(profile)),
            write,
            auth_hint: format!(
                "run '{} login' in a terminal on the host, then reconnect this MCP server",
                if write { "traceway-write" } else { "traceway" }
            ),
            initialized: false,
            version: String::new(),
            listening: None,
        }
    };
    let name = if write { "traceway-write" } else { "traceway" };
    let fatal = |e: String| fail(1, "mcp_server_failed", format!("{name} mcp: {e}"));
    let mut out = io::stdout().lock();
    let mut input = io::stdin().lock();
    let (mut buf, mut eof) = (Vec::<u8>::new(), false);
    let mut more = |buf: &mut Vec<u8>| -> Result<bool> {
        let mut chunk = [0u8; 65536];
        let n = input.read(&mut chunk).map_err(io_error)?;
        buf.extend_from_slice(&chunk[..n]);
        Ok(n == 0)
    };
    loop {
        let skip = buf
            .iter()
            .take_while(|c| matches!(c, b' ' | b'\t' | b'\r' | b'\n'))
            .count();
        if skip == buf.len() {
            buf.clear();
            if eof {
                return Ok(());
            }
            eof = more(&mut buf)?;
            continue;
        }
        let end = match gojson::frame(&buf[skip..]) {
            Ok(n) if !eof && skip + n == buf.len() && !matches!(buf[skip], b'{' | b'[' | b'"') => {
                eof = more(&mut buf)?;
                continue;
            }
            Ok(n) => skip + n,
            Err(None) if !eof => {
                eof = more(&mut buf)?;
                continue;
            }
            Err(None) => return Err(fatal("unexpected EOF".into())),
            Err(Some(e)) => return Err(fatal(e)),
        };
        let raw: Vec<u8> = buf.drain(..end).skip(skip).collect();
        if buf.first().is_some_and(|c| !matches!(c, b'\n' | b'\r')) {
            return Err(fatal("invalid trailing data at the end of stream".into()));
        }
        for line in server.serve(&raw).map_err(fatal)? {
            // One write per answer, newline included, as Go's transport writes it: a reader that
            // stops at the closing bracket must not see the line without its newline.
            out.write_all(format!("{line}\n").as_bytes())
                .map_err(io_error)?;
            out.flush().map_err(io_error)?;
        }
    }
}
