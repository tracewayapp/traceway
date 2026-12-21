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
}
fn load(path: &Path) -> Result {
    match fs::read(path) {
        Ok(bytes) => {
            let v: Value = serde_json::from_slice(&bytes).map_err(io_error)?;
            if !v["profiles"].is_object() {
                return Err(io_error("invalid profile file"));
            }
            Ok(v)
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(json!({"profiles":{}})),
        Err(e) => Err(io_error(e)),
    }
}
fn save(path: &Path, data: &Value) -> Result<()> {
    let dir = path.parent().unwrap();
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)
        .map_err(io_error)?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir).map_err(io_error)?;
    serde_json::to_writer_pretty(&mut tmp, data).map_err(io_error)?;
    tmp.as_file().sync_all().map_err(io_error)?;
    tmp.persist(path).map_err(io_error)?;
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
    let res = req
        .query(query)
        .send()
        .map_err(|e| fail(3, "connection_error", e.without_url().to_string()))?;
    let status = res.status();
    let data = res.json::<Value>().unwrap_or(Value::Null);
    if !status.is_success() {
        let (code, kind) = match status.as_u16() {
            401 if path == "login" => (4, "not_authenticated"),
            401 => (4, "token_expired"),
            403 => (4, "forbidden"),
            404 => (5, "not_found"),
            429 => (6, "rate_limited"),
            400 | 422 => (2, "usage_error"),
            ..500 => (1, "api_error"),
            _ => (7, "server_error"),
        };
        return Err(fail(
            code,
            kind,
            data["error"].as_str().unwrap_or(status.as_str()),
        ));
    }
    if data.is_null() {
        return Err(fail(7, "server_error", "invalid JSON response"));
    }
    Ok(data)
}
fn line() -> Result<String> {
    let mut s = String::new();
    io::stdin().read_line(&mut s).map_err(io_error)?;
    Ok(s.trim_end_matches(['\n', '\r']).to_string())
}
impl Session {
    pub fn load(write: bool, profile: Option<&str>) -> Result<Self> {
        let dir = if write { "traceway-write" } else { "traceway" };
        let home = PathBuf::from(env::var_os("HOME").unwrap_or_default());
        let path = |key: &str, default: &str, file: &str| {
            env::var_os(key)
                .filter(|s| !s.is_empty())
                .map(PathBuf::from)
                .unwrap_or_else(|| home.join(default))
                .join(dir)
                .join(file)
        };
        let config_path = path("XDG_CONFIG_HOME", ".config", "config.json");
        let state_path = path("XDG_STATE_HOME", ".local/state", "state.json");
        let config = load(&config_path)?;
        let state = load(&state_path)?;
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
        })
    }
    pub fn state(&self) -> &Value {
        &self.state["profiles"][&self.name]
    }
    pub fn url(&self) -> &str {
        self.config["profiles"][&self.name]["url"]
            .as_str()
            .unwrap_or_default()
    }
    pub fn require_profile(&self) -> Result<()> {
        self.require()
            .map_err(|_| auth_error(format!("session: no profile configured: {:?}", self.name)))
    }
    pub fn require(&self) -> Result<()> {
        if self.url().is_empty() || self.state()["jwt"].as_str().unwrap_or_default().is_empty() {
            return Err(auth_error(format!("profile {:?} not found", self.name)));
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
            .remove(&self.name);
        self.state["profiles"]
            .as_object_mut()
            .unwrap()
            .remove(&self.name);
        if self.state["current_profile"] == self.name {
            self.state["current_profile"] = json!(
                self.config["profiles"]
                    .as_object()
                    .unwrap()
                    .keys()
                    .next()
                    .cloned()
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
        let rows = self.config["profiles"]
            .as_object()
            .unwrap()
            .iter()
            .map(|(name, v)| {
                json!({
                    "name":name,"url":v["url"],"username":v["username"],"current":name==current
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
        self.require()?;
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
        if !matches!(&result,Err(e) if e.kind=="token_expired") {
            return result;
        }
        let Some(refresh) = self.state()["refresh_token"].as_str() else {
            return result;
        };
        let tokens = send(
            &self.client,
            self.url(),
            "auth/token",
            "",
            &[],
            Some(&json!({"grant_type":"refresh_token","refresh_token":refresh})),
        )
        .map_err(|_| auth_error("Session expired"))?;
        let mut latest = load(&self.state_path)?;
        let p = &mut latest["profiles"][&self.name];
        if p["refresh_token"] == refresh {
            p["jwt"] = tokens["access_token"].clone();
            p["refresh_token"] = tokens["refresh_token"].clone();
            p["token_expires_at"] =
                json!(Utc::now().timestamp() + tokens["expires_in"].as_i64().unwrap_or_default());
            save(&self.state_path, &latest)?;
        }
        self.state = latest;
        self.require()?;
        call(self)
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
    let start = send(
        client,
        base,
        "auth/device/authorize",
        "",
        &[],
        Some(&json!({"client_id":id})),
    )?;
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
            Err(e) if e.kind == "rate_limited" || e.message == "slow_down" => interval += 5,
            Err(e) if e.message == "authorization_pending" => continue,
            Err(e) if e.message == "access_denied" => {
                return Err(fail(4, "access_denied", "the login request was denied"));
            }
            Err(e) if e.message == "expired_token" => break,
            Ok(reply)
                if !reply["access_token"].is_string() || !reply["refresh_token"].is_string() =>
            {
                return Err(invalid());
            }
            result => return result,
        }
    }
    Err(fail(
        4,
        "device_code_expired",
        "the login request expired before it was approved",
    ))
}
