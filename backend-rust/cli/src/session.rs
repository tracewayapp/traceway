use super::*;
use reqwest::blocking::Client;
use std::{
    env, fs,
    os::unix::fs::DirBuilderExt,
    path::{Path, PathBuf},
    time::Duration,
};

pub struct Session {
    pub name: String,
    config: Value,
    state: Value,
    config_path: PathBuf,
    state_path: PathBuf,
    client: Client,
    broken: Option<String>,
    state_broken: Option<String>,
    write: bool,
}
fn binary(write: bool) -> &'static str {
    if write { "traceway-write" } else { "traceway" }
}
/// One of Go's on-disk files: the struct json.Unmarshal reads it into and the fields of its
/// profile struct (true marks the int64 one).
struct Kind {
    root: &'static str,
    profile: &'static str,
    fields: &'static [(&'static str, bool)],
}
const CONFIG: Kind = Kind {
    root: "config.legacyConfig",
    profile: "config.legacyProfile",
    fields: &[
        ("url", false),
        ("username", false),
        ("jwt", false),
        ("current_project_id", false),
    ],
};
const STATE: Kind = Kind {
    root: "state.State",
    profile: "state.ProfileState",
    fields: &[
        ("jwt", false),
        ("refresh_token", false),
        ("token_expires_at", true),
        ("credential_kind", false),
        ("current_project_id", false),
    ],
};
/// json.Unmarshal of a syntactically valid file into Go's struct: names match without case,
/// null is the zero value, and the first value of the wrong type is the error.
struct Decode<'a> {
    b: &'a [u8],
    i: usize,
    kind: &'a Kind,
    error: Option<String>,
}
impl Decode<'_> {
    fn peek(&mut self) -> u8 {
        while matches!(self.b.get(self.i), Some(b' ' | b'\t' | b'\n' | b'\r')) {
            self.i += 1
        }
        self.b.get(self.i).copied().unwrap_or(b'n')
    }
    fn skip(&mut self) -> String {
        self.peek();
        let start = self.i;
        let mut depth = 0usize;
        while let Some(&c) = self.b.get(self.i) {
            match c {
                b'"' => {
                    self.string();
                    if depth == 0 {
                        break;
                    }
                    continue;
                }
                b'{' | b'[' => depth += 1,
                b'}' | b']' if depth > 0 => depth -= 1,
                b',' | b'}' | b']' | b' ' | b'\t' | b'\n' | b'\r' if depth == 0 => break,
                _ => {}
            }
            self.i += 1;
            if depth == 0 && matches!(c, b'}' | b']') {
                break;
            }
        }
        String::from_utf8_lossy(&self.b[start.min(self.i)..self.i]).into_owned()
    }
    fn string(&mut self) -> String {
        self.peek();
        let start = self.i;
        self.i += 1;
        while let Some(&c) = self.b.get(self.i) {
            self.i += 1;
            match c {
                b'\\' => self.i += 1,
                b'"' => break,
                _ => {}
            }
        }
        let raw = String::from_utf8_lossy(&self.b[start..self.i.min(self.b.len())]);
        serde_json::from_str(&raw).unwrap_or_default()
    }
    fn wrong(&mut self, path: &str, ty: &str) {
        let what = match self.peek() {
            b'"' => "string",
            b'{' => "object",
            b'[' => "array",
            b't' | b'f' => "bool",
            _ => "number",
        };
        self.fail(what, path, ty);
        self.skip();
    }
    fn fail(&mut self, what: &str, path: &str, ty: &str) {
        let root = self.kind.root.split('.').nth(1).unwrap_or_default();
        self.error.get_or_insert_with(|| {
            format!("json: cannot unmarshal {what} into Go struct field {root}.{path} of type {ty}")
        });
    }
    fn members(&mut self, mut each: impl FnMut(&mut Self, String)) {
        self.peek();
        self.i += 1;
        loop {
            match self.peek() {
                b'}' => {
                    self.i += 1;
                    return;
                }
                b',' => self.i += 1,
                _ => {
                    let key = self.string();
                    self.peek();
                    self.i += 1;
                    each(self, key)
                }
            }
        }
    }
    fn profile(&mut self, path: &str) -> Value {
        let mut out = json!({});
        match self.peek() {
            b'{' => self.members(|d, key| {
                let Some(&(field, int)) = d
                    .kind
                    .fields
                    .iter()
                    .find(|(f, _)| f.eq_ignore_ascii_case(&key))
                else {
                    d.skip();
                    return;
                };
                let path = format!("{path}.{key}");
                match (d.peek(), int) {
                    (b'n', _) => {
                        d.skip();
                    }
                    (b'"', false) => out[field] = json!(d.string()),
                    (b'-' | b'0'..=b'9', true) => {
                        let raw = d.skip();
                        match raw.parse::<i64>() {
                            Ok(n) => out[field] = json!(n),
                            Err(_) => d.fail(&format!("number {raw}"), &path, "int64"),
                        }
                    }
                    (_, int) => d.wrong(&path, if int { "int64" } else { "string" }),
                }
            }),
            b'n' => {
                self.skip();
            }
            _ => self.wrong(path, self.kind.profile),
        }
        out
    }
    fn file(&mut self) -> Value {
        let mut out = json!({"profiles":{}});
        match self.peek() {
            b'{' => self.members(|d, key| {
                match ["current_profile", "profiles"]
                    .into_iter()
                    .find(|f| f.eq_ignore_ascii_case(&key))
                {
                    Some("current_profile") => match d.peek() {
                        b'"' => out["current_profile"] = json!(d.string()),
                        b'n' => {
                            d.skip();
                        }
                        _ => d.wrong(&key, "string"),
                    },
                    Some(_) => match d.peek() {
                        b'{' => d.members(|d, name| {
                            out["profiles"][&name] = d.profile(&format!("{key}.{name}"))
                        }),
                        b'n' => {
                            d.skip();
                        }
                        _ => d.wrong(&key, &format!("map[string]{}", d.kind.profile)),
                    },
                    None => {
                        d.skip();
                    }
                }
            }),
            b'n' => {}
            c => {
                let what = match c {
                    b'"' => "string",
                    b'[' => "array",
                    b't' | b'f' => "bool",
                    _ => "number",
                };
                self.error = Some(format!(
                    "json: cannot unmarshal {what} into Go value of type {}",
                    self.kind.root
                ))
            }
        }
        out
    }
}
fn load(path: &Path, what: &str) -> std::result::Result<Value, String> {
    match fs::read(path) {
        Ok(bytes) => {
            let failed = |e| format!("parsing {what} {}: {e}", path.display());
            if let Some(e) = gojson::unmarshal_syntax(&bytes) {
                return Err(failed(e));
            }
            let mut d = Decode {
                b: &bytes,
                i: 0,
                kind: if what == "state" { &STATE } else { &CONFIG },
                error: None,
            };
            let v = d.file();
            d.error.map_or(Ok(v), |e| Err(failed(e)))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(json!({"profiles":{}})),
        Err(e) => Err(format!("reading {what}: {e}")),
    }
}
fn paths(write: bool) -> (PathBuf, PathBuf) {
    let dir = binary(write);
    let home = PathBuf::from(env::var_os("HOME").unwrap_or_default());
    let path = |key: &str, default: &str, file: &str| {
        env::var_os(key)
            .filter(|s| !s.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(default))
            .join(dir)
            .join(file)
    };
    (
        path("XDG_CONFIG_HOME", ".config", "config.json"),
        path("XDG_STATE_HOME", ".local/state", "state.json"),
    )
}
/// Whether the write CLI's current profile is Traceway Cloud, which its command tree asks before it
/// parses anything: every invocation of it migrates an old config, whatever comes of it.
pub fn on_cloud() -> bool {
    let (config, state) = paths(true);
    let Ok(config) = load(&config, "config").and_then(|c| legacy(c, &config, &state)) else {
        return false;
    };
    let Ok(state) = load(&state, "state") else {
        return false;
    };
    let name = state["current_profile"]
        .as_str()
        .filter(|s| !s.is_empty())
        .unwrap_or("default");
    sre::is_cloud(config["profiles"][name]["url"].as_str().unwrap_or_default())
}
/// config.Load's migration of the old single-file shape: a config that names the current profile,
/// or a profile holding a token or a project, moves those into a new state file and is rewritten
/// with the URL and username alone.
fn legacy(
    config: Value,
    config_path: &Path,
    state_path: &Path,
) -> std::result::Result<Value, String> {
    let text = |v: &Value, k: &str| v[k].as_str().unwrap_or_default().to_owned();
    let profiles = config["profiles"].as_object().cloned().unwrap_or_default();
    let current = text(&config, "current_profile");
    let kept = |p: &Value| !text(p, "jwt").is_empty() || !text(p, "current_project_id").is_empty();
    if current.is_empty() && !profiles.values().any(kept) {
        return Ok(config);
    }
    let mut state = json!({"current_profile":current,"profiles":{}});
    let mut clean = json!({"profiles":{}});
    for (name, p) in &profiles {
        if kept(p) {
            let mut moved = json!({"jwt":text(p, "jwt")});
            if !text(p, "current_project_id").is_empty() {
                moved["current_project_id"] = json!(text(p, "current_project_id"))
            }
            state["profiles"][name] = moved;
        }
        clean["profiles"][name] = json!({"url":text(p, "url"),"username":text(p, "username")});
    }
    save(state_path, &state).map_err(|e| format!("migrating state: {}", e.message))?;
    save(config_path, &clean).map_err(|e| format!("saving migrated config: {}", e.message))?;
    Ok(clean)
}
// The state and config files in the field order of Go's State/ProfileState and Config/Profile structs, profiles
// sorted by name; keys Go does not know keep their place after them.
fn go_file(data: &Value) -> Value {
    fn order(value: &Value, keys: &[&str]) -> Value {
        let Some(map) = value.as_object() else {
            return value.clone();
        };
        let mut out: serde_json::Map<String, Value> = keys
            .iter()
            .filter_map(|k| Some((k.to_string(), map.get(*k)?.clone())))
            .collect();
        for (k, v) in map {
            if !out.contains_key(k) {
                out.insert(k.clone(), v.clone());
            }
        }
        Value::Object(out)
    }
    let profile: &[&str] = if data.get("current_profile").is_some() {
        &[
            "jwt",
            "refresh_token",
            "token_expires_at",
            "credential_kind",
            "current_project_id",
        ]
    } else {
        &["url", "username", "jwt", "current_project_id"]
    };
    let mut out = order(data, &["current_profile", "profiles"]);
    if let Some(profiles) = data["profiles"].as_object() {
        let mut names: Vec<_> = profiles.keys().collect();
        names.sort();
        out["profiles"] = Value::Object(
            names
                .into_iter()
                .map(|n| (n.clone(), order(&profiles[n], profile)))
                .collect(),
        );
    }
    out
}
fn save(path: &Path, data: &Value) -> Result<()> {
    let dir = path.parent().unwrap_or(Path::new("."));
    let failed = |e: std::io::Error| fail(2, "silent", format!("saving {}: {e}", path.display()));
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)
        .map_err(failed)?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir).map_err(failed)?;
    serde_json::to_writer_pretty(&mut tmp, &go_file(data)).map_err(|e| failed(e.into()))?;
    tmp.as_file().sync_all().map_err(failed)?;
    tmp.persist(path).map_err(|e| failed(e.error))?;
    Ok(())
}
fn send(
    client: &Client,
    url: &str,
    path: &str,
    token: &str,
    query: &[(&str, &str)],
    body: Option<&Value>,
) -> Result {
    send_method(
        client,
        url,
        path,
        token,
        query,
        body,
        if body.is_some() { "POST" } else { "GET" },
    )
}
pub(super) fn send_method(
    client: &Client,
    url: &str,
    path: &str,
    token: &str,
    query: &[(&str, &str)],
    body: Option<&Value>,
    method: &str,
) -> Result {
    let endpoint = format!("{}/api/{path}", url.trim_end_matches('/'));
    let scheme = match url::Url::parse(&endpoint) {
        Ok(u) => u.scheme().to_owned(),
        Err(url::ParseError::RelativeUrlWithoutBase) => String::new(),
        Err(_) => "http".into(),
    };
    if !matches!(scheme.as_str(), "http" | "https") {
        let mut shown = endpoint.clone();
        if !query.is_empty() {
            shown.push('?');
            shown += &url::form_urlencoded::Serializer::new(String::new())
                .extend_pairs(query)
                .finish();
        }
        let op = format!("{}{}", &method[..1], method[1..].to_lowercase());
        let mut f = bare(
            3,
            "connection_failed",
            format!(
                "{op} {}: unsupported protocol scheme {}",
                quote(&shown),
                quote(&scheme)
            ),
        );
        f.hint = "check that the Traceway URL is reachable and the network is up".into();
        return Err(f);
    }
    let mut req = client
        .request(
            method.parse().map_err(|_| usage("Invalid HTTP method"))?,
            endpoint,
        )
        .header("Accept", "application/json")
        .header("User-Agent", "traceway-cli/0.1");
    req = match body {
        Some(data) if path.starts_with("loki/") => req
            .header("X-Loki-Response-Encoding-Flags", "categorize-labels")
            .form(data),
        Some(data) => req.json(data),
        None => req.header("Content-Type", "application/json"),
    };
    if !token.is_empty() {
        req = req.bearer_auth(token)
    }
    let request = req.query(query).build().map_err(io_error)?;
    let shown = request.url().to_string();
    let res = client
        .execute(request)
        .map_err(|e| unreachable_server(method, &shown, &e))?;
    let status = res.status().as_u16();
    let text = res.text().unwrap_or_default();
    if !(200..300).contains(&status) {
        let login = path == "login" || path.starts_with("auth/device/");
        return Err(classify(status, &text, login));
    }
    let data = gojson::value(text.as_bytes()).unwrap_or(Value::Null);
    if data.is_null() {
        return Err(fail(7, "server_error", "invalid JSON response"));
    }
    Ok(data)
}
pub(super) fn classify(status: u16, text: &str, login: bool) -> Failure {
    let detail = gojson::value(text.as_bytes()).unwrap_or_default()["error"]
        .as_str()
        .unwrap_or_default()
        .to_owned();
    let mut e = match status {
        401 if login => bare(4, "not_authenticated", "invalid email or password"),
        401 => bare(4, "token_expired", "session expired or invalid"),
        403 if detail.is_empty() => bare(4, "forbidden", "permission denied"),
        403 => bare(4, "forbidden", detail.clone()),
        404 => bare(5, "not_found", "resource not found"),
        429 => bare(
            6,
            "rate_limited",
            "rate limit exceeded \u{2014} slow down or retry later",
        ),
        _ => {
            let body = text.trim();
            let message = if body.is_empty() {
                format!("traceway API error: status {status}")
            } else {
                format!("traceway API error: status {status}: {body}")
            };
            if status >= 500 {
                bare(7, "server_error", message)
            } else {
                bare(1, "api_error", message)
            }
        }
    };
    e.detail = detail;
    e
}
fn unreachable_server(method: &str, url: &str, e: &reqwest::Error) -> Failure {
    use std::error::Error;
    let op = format!("{}{}", &method[..1], method[1..].to_lowercase());
    let mut cause = e.source();
    let mut last = e.to_string();
    let mut reason = None;
    while let Some(c) = cause {
        last = c.to_string();
        if let Some(io) = c.downcast_ref::<io::Error>()
            && io.kind() == io::ErrorKind::ConnectionRefused
        {
            let parsed = url::Url::parse(url).ok();
            let host = parsed
                .as_ref()
                .and_then(|u| u.host_str())
                .unwrap_or_default();
            let port = parsed
                .as_ref()
                .and_then(|u| u.port_or_known_default())
                .unwrap_or_default();
            reason = Some(format!(
                "dial tcp {host}:{port}: connect: connection refused"
            ));
        }
        cause = c.source();
    }
    if e.is_timeout() {
        reason = Some(
            "context deadline exceeded (Client.Timeout exceeded while awaiting headers)".into(),
        )
    }
    let mut f = bare(
        3,
        "connection_failed",
        format!("{op} {}: {}", quote(url), reason.unwrap_or(last)),
    );
    f.hint = "check that the Traceway URL is reachable and the network is up".into();
    f
}
fn line() -> Result<String> {
    let mut s = String::new();
    io::stdin().read_line(&mut s).map_err(io_error)?;
    Ok(s.trim_end_matches(['\n', '\r']).to_string())
}
impl Session {
    pub fn load(write: bool, profile: Option<&str>) -> Result<Self> {
        Self::open(write, profile, true)
    }
    /// `migrate` is false for the commands that read only the state file, as Go's `projects use`.
    pub fn open(write: bool, profile: Option<&str>, migrate: bool) -> Result<Self> {
        let (config_path, state_path) = paths(write);
        let config = load(&config_path, "config").and_then(|c| {
            if migrate {
                legacy(c, &config_path, &state_path)
            } else {
                Ok(c)
            }
        });
        let state = load(&state_path, "state");
        let broken = match (&config, &state) {
            (Err(e), _) => Some(format!("loading config: {e}")),
            (_, Err(e)) => Some(format!("loading state: {e}")),
            _ => None,
        };
        let state_broken = state.as_ref().err().cloned();
        let empty = || json!({"profiles":{}});
        let (config, state) = (
            config.unwrap_or_else(|_| empty()),
            state.unwrap_or_else(|_| empty()),
        );
        let name = profile
            .or(state["current_profile"].as_str())
            .filter(|s| !s.is_empty())
            .unwrap_or("default")
            .to_owned();
        let client = Client::builder()
            .timeout(Duration::from_secs(40))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(io_error)?;
        Ok(Self {
            name,
            config,
            state,
            config_path,
            state_path,
            client,
            broken,
            state_broken,
            write,
        })
    }
    /// Go's commands that read the files themselves return the decoding error as a plain error,
    /// which its main turns into exit 2 with nothing printed unless TRACEWAY_DEBUG=1.
    pub fn readable(&self, state_only: bool) -> Result<()> {
        let e = if state_only {
            self.state_broken.clone()
        } else {
            self.broken
                .as_deref()
                .map(|e| e.split_once(": ").map_or(e, |(_, e)| e).to_owned())
        };
        e.map_or(Ok(()), |e| Err(fail(2, "silent", e)))
    }
    /// loadSession's error for an unreadable file, which its commands render as internal.
    pub fn loaded(&self) -> Result<()> {
        self.broken
            .clone()
            .map_or(Ok(()), |e| Err(bare(1, "internal", e)))
    }
    pub fn broken(&self) -> Option<&str> {
        self.broken.as_deref()
    }
    pub fn state(&self) -> &Value {
        &self.state["profiles"][&self.name]
    }
    pub fn url(&self) -> &str {
        self.config["profiles"][&self.name]["url"]
            .as_str()
            .unwrap_or_default()
    }
    fn jwt(&self) -> &str {
        self.state()["jwt"].as_str().unwrap_or_default()
    }
    /// loadSession's checks: a configured profile with a stored token, whatever its URL.
    pub fn require_profile(&self) -> Result<()> {
        if self.config["profiles"].get(&self.name).is_none() {
            return Err(auth_error(format!(
                "session: no profile configured: {:?}",
                self.name
            )));
        }
        if self.jwt().is_empty() {
            return Err(auth_error(format!(
                "session: profile has no stored token: {:?}",
                self.name
            )));
        }
        Ok(())
    }
    /// The checks of the commands that read the profile themselves (projects list).
    pub fn require(&self) -> Result<()> {
        if self.url().is_empty() {
            return Err(auth_error(format!("profile {:?} not found", self.name)));
        }
        if self.jwt().is_empty() {
            return Err(auth_error(format!(
                "profile {:?} has no JWT; please login first",
                self.name
            )));
        }
        Ok(())
    }
    pub fn login(&mut self, login: &Login, write: bool) -> Result {
        let token_mode = login.token.is_some() || login.token_stdin;
        if token_mode && (login.password_stdin || login.password || login.username.is_some())
            || login.token_stdin && login.token.is_some()
        {
            return Err(usage("choose one login method"));
        }
        let url = login
            .url
            .as_deref()
            .or_else(|| Some(self.url()).filter(|s| !s.is_empty()))
            .unwrap_or("https://cloud.tracewayapp.com")
            .trim_end_matches('/')
            .to_owned();
        let parsed = url::Url::parse(&url).map_err(|_| usage("invalid --url"))?;
        if !matches!(parsed.scheme(), "http" | "https")
            || parsed.query().is_some()
            || parsed.fragment().is_some()
            || !parsed.username().is_empty()
            || parsed.password().is_some()
        {
            return Err(usage("invalid --url"));
        }
        let mut username = login
            .username
            .as_deref()
            .or(self.config["profiles"][&self.name]["username"].as_str())
            .unwrap_or_default()
            .to_owned();
        let (mut cred, message) = if token_mode {
            let token = if login.token_stdin {
                line()?
            } else {
                login.token.clone().unwrap_or_default()
            };
            let token = token.trim();
            if token.is_empty() || !write && token.starts_with("tww_") {
                return Err(usage("provide a token for this edition"));
            }
            send(&self.client, &url, "projects", token, &[], None)?;
            (
                json!({"credential_kind":"pat","jwt":token}),
                format!(
                    "Stored personal access token for {url} (profile: {})",
                    self.name
                ),
            )
        } else if !login.password_stdin && !login.password && login.username.is_none() {
            let reply = device_login(&self.client, &url, write, login.no_browser)?;
            username = reply["email"].as_str().unwrap_or_default().into();
            (
                json!({"credential_kind":"device","jwt":reply["access_token"],"refresh_token":reply["refresh_token"],
                    "token_expires_at":Utc::now().timestamp()+reply["expires_in"].as_i64().unwrap_or_default()}),
                format!("Logged in as {username} on {url} (profile: {})", self.name),
            )
        } else {
            if username.is_empty() || !login.password_stdin {
                return Err(usage("provide --username and --password-stdin"));
            }
            let scope = if write {
                "traceway:write"
            } else {
                "traceway:read"
            };
            let reply = send(
                &self.client,
                &url,
                "login",
                "",
                &[],
                Some(&json!({"email":username,"password":line()?,"scope":scope})),
            )?;
            if !reply["token"].is_string() || !reply["refreshToken"].is_string() {
                return Err(auth_error("server did not return scoped credentials"));
            }
            (
                json!({"credential_kind":"device","jwt":reply["token"],"refresh_token":reply["refreshToken"],
                "token_expires_at":Utc::now().timestamp()+reply["expiresIn"].as_i64().unwrap_or_default()}),
                format!("Logged in as {username} on {url} (profile: {})", self.name),
            )
        };
        if let Some(id) = self.state()["current_project_id"].as_str() {
            cred["current_project_id"] = json!(id)
        }
        if self.state["current_profile"]
            .as_str()
            .unwrap_or_default()
            .is_empty()
        {
            self.state["current_profile"] = json!(self.name)
        }
        self.config["profiles"][&self.name] = json!({"url":url,"username":username});
        self.state["profiles"][&self.name] = cred;
        save(&self.config_path, &self.config)?;
        save(&self.state_path, &self.state)?;
        Ok(json!(message))
    }
    pub fn logout(&mut self) -> Result {
        if self.state().is_null() && self.url().is_empty() {
            return Err(fail(4, "no_profile", "profile does not exist"));
        }
        if let Some(token) = self.state()["refresh_token"].as_str() {
            let _ = send(
                &self.client,
                self.url(),
                "auth/logout",
                "",
                &[],
                Some(&json!({"refresh_token":token})),
            );
        }
        self.config["profiles"]
            .as_object_mut()
            .unwrap()
            .shift_remove(&self.name);
        self.state["profiles"]
            .as_object_mut()
            .unwrap()
            .shift_remove(&self.name);
        if self.state["current_profile"] == self.name {
            let first = |v: &Value| v.as_object().and_then(|m| m.keys().min().cloned());
            self.state["current_profile"] = json!(
                first(&self.config["profiles"])
                    .or_else(|| first(&self.state["profiles"]))
                    .unwrap_or_default()
            )
        }
        save(&self.config_path, &self.config)?;
        save(&self.state_path, &self.state)?;
        Ok(json!(format!("Logged out of profile {:?}", self.name)))
    }
    pub fn profiles(&mut self, action: &Choose) -> Result {
        if let Choose::Use { id } = action {
            if self.config["profiles"][id].is_null() && self.state["profiles"][id].is_null() {
                return Err(fail(4, "no_profile", "profile does not exist"));
            }
            self.state["current_profile"] = json!(id);
            save(&self.state_path, &self.state)?;
            return Ok(json!(format!("Now using profile {id:?}")));
        }
        let current = self.state["current_profile"].as_str().unwrap_or_default();
        let mut names = self.config["profiles"]
            .as_object()
            .into_iter()
            .chain(self.state["profiles"].as_object())
            .flat_map(|m| m.keys())
            .collect::<Vec<_>>();
        names.sort();
        names.dedup();
        let rows = names
            .into_iter()
            .map(|name| {
                let v = &self.config["profiles"][name];
                json!({
                    "name":name,"url":v["url"].as_str().unwrap_or_default(),
                    "username":v["username"].as_str().unwrap_or_default(),"current":name==current
                })
            })
            .collect::<Vec<_>>();
        Ok(json!({"current":current,"data":(!rows.is_empty()).then_some(rows)}))
    }
    pub fn use_project(&mut self, id: &str) -> Result {
        self.state["profiles"][&self.name]["current_project_id"] = json!(id);
        save(&self.state_path, &self.state)?;
        Ok(json!(format!(
            "Now using project {id:?} for profile {:?}",
            self.name
        )))
    }
    pub fn request(&mut self, path: &str, query: &[(&str, &str)], body: Option<Value>) -> Result {
        self.method(
            if body.is_some() { "POST" } else { "GET" },
            path,
            query,
            body,
        )
    }
    pub fn method(
        &mut self,
        method: &str,
        path: &str,
        query: &[(&str, &str)],
        body: Option<Value>,
    ) -> Result {
        self.require_profile()?;
        let call = |s: &Self| {
            send_method(
                &s.client,
                s.url(),
                path,
                s.state()["jwt"].as_str().unwrap_or_default(),
                query,
                body.as_ref(),
                method,
            )
        };
        let result = call(self);
        if !matches!(&result,Err(e) if e.kind=="token_expired")
            || self.state()["credential_kind"] != "device"
            || self.refresh_token().is_empty()
        {
            return result;
        }
        self.refresh()?;
        call(self)
    }
    fn refresh_token(&self) -> &str {
        self.state()["refresh_token"].as_str().unwrap_or_default()
    }
    /// Takes the tokens another process saved since. A refresh token works once and presenting a
    /// spent one revokes the login, so theirs is preferred to refreshing again.
    fn adopt(&mut self) -> bool {
        let Ok(disk) = load(&self.state_path, "state") else {
            return false;
        };
        let saved = &disk["profiles"][&self.name];
        let jwt = saved["jwt"].as_str().unwrap_or_default();
        if jwt.is_empty() || jwt == self.jwt() {
            return false;
        }
        let mine = &mut self.state["profiles"][&self.name];
        mine["jwt"] = saved["jwt"].clone();
        if saved["refresh_token"]
            .as_str()
            .is_some_and(|t| !t.is_empty())
        {
            mine["refresh_token"] = saved["refresh_token"].clone();
        }
        true
    }
    fn refresh(&mut self) -> Result<()> {
        if self.adopt() {
            return Ok(());
        }
        let body = json!({"grant_type":"refresh_token","refresh_token":self.refresh_token()});
        let answer = send(&self.client, self.url(), "auth/token", "", &[], Some(&body));
        let tokens = match answer {
            Ok(tokens) => tokens,
            Err(e) if e.kind == "token_expired" => return Err(e),
            // Lost the race: the winner may have saved its tokens by now.
            Err(e) if e.detail == "invalid_grant" => {
                return if self.adopt() {
                    Ok(())
                } else {
                    Err(classify(401, "", false))
                };
            }
            Err(e) => return Err(e),
        };
        if tokens["access_token"].as_str().is_none_or(str::is_empty) {
            return Err(classify(401, "", false));
        }
        let expires = match tokens["expires_in"].as_i64().unwrap_or_default() {
            ..=0 => 0,
            n => Utc::now().timestamp() + n,
        };
        let update = |profile: &mut Value| {
            profile["jwt"] = tokens["access_token"].clone();
            if tokens["refresh_token"]
                .as_str()
                .is_some_and(|t| !t.is_empty())
            {
                profile["refresh_token"] = tokens["refresh_token"].clone();
            }
            profile["token_expires_at"] = json!(expires);
        };
        update(&mut self.state["profiles"][&self.name]);
        // The file is read again so that a project chosen meanwhile stays.
        let saved = load(&self.state_path, "state")
            .map_err(|e| bare(1, "internal", e))
            .and_then(|mut disk| {
                let profile = &mut disk["profiles"][&self.name];
                update(profile);
                if profile["credential_kind"]
                    .as_str()
                    .is_none_or(str::is_empty)
                {
                    profile["credential_kind"] = json!("device");
                }
                save(&self.state_path, &disk)
            });
        if let Err(e) = saved {
            eprintln!(
                "warning: refreshed access token but could not save it: {} (later commands may require '{} login' again)",
                e.message,
                binary(self.write)
            );
        }
        Ok(())
    }
}

fn device_login(client: &Client, base: &str, write: bool, manual: bool) -> Result {
    use std::{io::Write, time::Instant};
    if !manual && !io::stdout().is_terminal() {
        return Err(usage(
            "the browser device-login flow requires an interactive terminal",
        ));
    }
    let id = if write {
        "traceway-cli-write"
    } else {
        "traceway-cli"
    };
    let binary = binary(write);
    let start = send(
        client,
        base,
        "auth/device/authorize",
        "",
        &[],
        Some(&json!({"client_id":id})),
    )
    .map_err(|e| {
        if e.kind != "not_found" {
            return e;
        }
        let mut e = bare(4, "device_login_unsupported", "this server does not support the browser device-login flow (it may be running an older Traceway version)");
        e.hint = format!("{binary} login --password");
        e
    })?;
    let ended = |kind, message| {
        let mut e = bare(4, kind, message);
        e.hint = format!("{binary} login");
        e
    };
    let invalid = || fail(7, "server_error", "invalid device authorization response");
    let device = start["device_code"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(invalid)?;
    let code = start["user_code"]
        .as_str()
        .filter(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-'))
        .ok_or_else(invalid)?;
    let verify = url::Url::parse(start["verification_uri"].as_str().ok_or_else(invalid)?)
        .map_err(|_| invalid())?;
    if !matches!(verify.scheme(), "https" | "http") {
        return Err(invalid());
    }
    println!(
        "\nTo sign in, open this URL in your browser:\n\n    {verify}\n\nAnd enter the code:  {code}\n"
    );
    if !manual && verify.origin() == url::Url::parse(base).map_err(|_| invalid())?.origin() {
        let mut complete = verify;
        complete.query_pairs_mut().append_pair("user_code", code);
        let opener = if cfg!(target_os = "macos") {
            "open"
        } else {
            "xdg-open"
        };
        let _ = std::process::Command::new(opener)
            .arg(complete.as_str())
            .status();
    }
    println!("Waiting for authorization...");
    io::stdout().flush().map_err(io_error)?;
    let mut interval = start["interval"]
        .as_u64()
        .filter(|i| *i > 0)
        .unwrap_or(5)
        .min(600);
    let deadline =
        Instant::now() + Duration::from_secs(start["expires_in"].as_u64().unwrap_or(600).min(600));
    let body = json!({"grant_type":"device_code","device_code":device});
    while let Some(left) = deadline.checked_duration_since(Instant::now()) {
        std::thread::sleep(Duration::from_secs(interval).min(left));
        if Instant::now() >= deadline {
            break;
        }
        match send(client, base, "auth/device/token", "", &[], Some(&body)) {
            Err(e) if e.kind == "rate_limited" || e.detail == "slow_down" => interval += 5,
            Err(e) if e.detail == "authorization_pending" => continue,
            Err(e) if e.detail == "access_denied" => {
                return Err(ended("access_denied", "the login request was denied"));
            }
            Err(e) if e.detail == "expired_token" => break,
            Ok(reply)
                if !reply["access_token"].is_string() || !reply["refresh_token"].is_string() =>
            {
                return Err(invalid());
            }
            result => return result,
        }
    }
    Err(ended(
        "device_code_expired",
        "the login request expired before it was approved",
    ))
}
