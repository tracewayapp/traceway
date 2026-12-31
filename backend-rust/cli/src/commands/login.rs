//! `login`, in its three ways, and `logout`.
use super::{Context, ask, profiles::Store, read_line};
use crate::{
    api::{Instance, address},
    edition::Edition,
    error::{Failure, Kind, Result, io_error, usage},
    profiles::{DEVICE, TOKEN},
    session::Tokens,
};
use serde::Deserialize;
use serde_json::json;
use std::{
    io::{self, IsTerminal},
    process, thread,
    time::{Duration, Instant},
};
use url::Url;

pub const CLOUD: &str = "https://cloud.tracewayapp.com";

#[derive(clap::Args)]
pub struct Login {
    /// Do not attempt to open a browser during the device flow
    #[arg(long)]
    no_browser: bool,
    /// Traceway base URL (default: existing or https://cloud.tracewayapp.com)
    #[arg(long)]
    url: Option<String>,
    /// Email address for password login, implies --password (default: existing or interactive prompt)
    #[arg(long)]
    username: Option<String>,
    /// Read password from stdin (implies --password)
    #[arg(long)]
    password_stdin: bool,
    /// Authenticate with email + password instead of the browser device flow
    #[arg(long)]
    password: bool,
    /// Authenticate with a personal access token
    #[arg(long)]
    token: Option<String>,
    /// Read a personal access token from stdin
    #[arg(long)]
    token_stdin: bool,
}

impl Login {
    pub fn run(&self, context: &Context) -> Result {
        let edition = context.edition;
        let mut store = Store::open(edition)?;
        let by_token = self.token.is_some() || self.token_stdin;
        let by_password = self.password || self.password_stdin || self.username.is_some();
        if by_token && by_password || self.token.is_some() && self.token_stdin {
            return Err(usage(
                "choose one of --token, --token-stdin and --password/--username",
            ));
        }
        let name = store.state.choose(context.args.profile.as_deref());
        let mut profile = store.config.profiles.remove(&name).unwrap_or_default();
        let url = match &self.url {
            Some(url) => url,
            None if profile.url.is_empty() => CLOUD,
            None => &profile.url,
        };
        profile.url = address(url).ok_or_else(|| usage(format!("invalid --url {url:?}")))?;
        if let Some(username) = &self.username {
            profile.username.clone_from(username);
        }
        let instance = Instance::new(&profile.url).map_err(io_error)?;

        let (kind, tokens) = if by_token {
            (
                TOKEN,
                Tokens::access(self.access_token(&instance, edition)?),
            )
        } else if by_password {
            if profile.username.is_empty() {
                profile.username = ask("Username: ")?.trim().to_owned();
            }
            let password = self.read_password()?;
            (
                DEVICE,
                by_password_login(&instance, edition, &profile.username, &password)?,
            )
        } else {
            let answer = by_browser(&instance, edition, !self.no_browser)?;
            profile.username = answer["email"].as_str().unwrap_or_default().to_owned();
            let tokens = Tokens::deserialize(answer).map_err(|_| malformed())?;
            if tokens.access_token.is_empty() {
                return Err(malformed());
            }
            (DEVICE, tokens)
        };

        let message = match (by_token, profile.username.as_str()) {
            (true, _) => format!(
                "Stored personal access token for {} (profile: {name})",
                profile.url
            ),
            (false, username) => format!(
                "Logged in as {} on {} (profile: {name})",
                if username.is_empty() { "you" } else { username },
                profile.url
            ),
        };
        let login = store.state.profiles.entry(name.clone()).or_default();
        login.refresh_token.clear();
        tokens.store(login);
        login.credential_kind = kind.into();
        if store.state.current_profile.is_empty() {
            store.state.current_profile.clone_from(&name);
        }
        store.config.profiles.insert(name, profile);
        store.save()?;
        Ok(json!(message))
    }

    /// Reads a personal access token and tries it.
    fn access_token(&self, instance: &Instance, edition: Edition) -> Result<String> {
        let token = match &self.token {
            Some(token) => token.clone(),
            None => read_line()?,
        };
        let token = token.trim();
        if token.is_empty() {
            return Err(usage("no token provided"));
        }
        if token.starts_with("tww_") && !edition.can_write() {
            return Err(usage(
                "this is a write token (tww_), and the read-only traceway CLI does not keep write credentials",
            )
            .hint("use it with 'traceway-write login --token', or create a Read only token (twp_) under Account > Personal Access Tokens"));
        }
        instance.get(token, "projects")?;
        if token.starts_with("twp_") && edition.can_write() {
            eprintln!(
                "warning: this is a read-only token (twp_), so every write will be refused. Create a Read and write token (tww_) under Account > Personal Access Tokens."
            );
        }
        Ok(token.to_owned())
    }

    fn read_password(&self) -> Result<String> {
        if !self.password_stdin && io::stdin().is_terminal() {
            let password = rpassword::prompt_password("Password: ");
            return password.map_err(io_error);
        }
        read_line()
    }
}

fn by_password_login(
    instance: &Instance,
    edition: Edition,
    username: &str,
    password: &str,
) -> Result<Tokens> {
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Answer {
        token: String,
        refresh_token: String,
        #[serde(default)]
        expires_in: i64,
    }
    let request = json!({"email": username, "password": password, "scope": edition.scope()});
    let answer = instance.post("login", request).map_err(|e| match e.kind {
        Kind::TokenExpired => {
            Failure::new(Kind::NotAuthenticated, "invalid email or password").without_hint()
        }
        _ => e,
    })?;
    let answer = Answer::deserialize(answer).map_err(|_| {
        let message = "the server did not return scoped credentials";
        Failure::new(Kind::NotAuthenticated, message)
    })?;
    Ok(Tokens {
        access_token: answer.token,
        refresh_token: answer.refresh_token,
        expires_in: answer.expires_in,
    })
}

/// The answer that starts a device login (RFC 8628).
#[derive(Deserialize)]
struct Device {
    device_code: String,
    user_code: String,
    verification_uri: String,
    #[serde(default)]
    interval: u64,
    expires_in: Option<u64>,
}

impl Device {
    const LIFETIME: u64 = 600;
    const INTERVAL: u64 = 5;

    /// The page to approve the login on, if that and the code are fit to be shown and opened.
    fn page(&self) -> Option<Url> {
        let mut code = self.user_code.bytes();
        let page = Url::parse(&self.verification_uri).ok()?;
        let fit = !self.device_code.is_empty()
            && !self.user_code.is_empty()
            && code.all(|b| b.is_ascii_alphanumeric() || b == b'-')
            && matches!(page.scheme(), "http" | "https");
        fit.then_some(page)
    }
}

fn malformed() -> Failure {
    let message = "the server's answer to the device login is malformed";
    Failure::new(Kind::Server, message).without_hint()
}

/// Shows a code, has the user approve it in a browser, and waits until that is done.
fn by_browser(instance: &Instance, edition: Edition, open: bool) -> Result {
    let binary = edition.binary();
    if open && !io::stdout().is_terminal() {
        return Err(usage("the browser device-login flow requires an interactive terminal")
            .hint(format!(
                "use '{binary} login --token <token>' or '{binary} login --password' for non-interactive login"
            )));
    }
    let request = json!({"client_id": edition.client_id()});
    let answer = instance.post("auth/device/authorize", request);
    let answer = answer.map_err(|e| match e.kind {
        // Older servers answer unknown routes with 404 or with the page of the dashboard.
        Kind::NotFound | Kind::NotJson => Failure::new(
            Kind::DeviceLoginUnsupported,
            "this server does not support the browser device-login flow (it may be running an older Traceway version)",
        )
        .hint(format!("{binary} login --password")),
        _ => e,
    })?;
    let device = Device::deserialize(answer).map_err(|_| malformed())?;
    let mut page = device.page().ok_or_else(malformed)?;
    let code = &device.user_code;
    println!("\nTo sign in, open this URL in your browser:\n\n    {page}\n");
    println!("And enter the code:  {code}\n");
    let own = Url::parse(instance.url()).is_ok_and(|url| url.origin() == page.origin());
    if open && own {
        page.query_pairs_mut().append_pair("user_code", code);
        open_browser(&page);
    }
    println!("Waiting for authorization...");
    wait(instance, &device).map_err(|e| match e.kind {
        Kind::AccessDenied | Kind::DeviceCodeExpired => e.hint(format!("{binary} login")),
        _ => e,
    })
}

/// The login goes on without a browser, on another device if need be.
fn open_browser(page: &Url) {
    let opener = match cfg!(target_os = "macos") {
        true => "open",
        false => "xdg-open",
    };
    let _ = process::Command::new(opener)
        .arg(page.as_str())
        .stdin(process::Stdio::null())
        .stdout(process::Stdio::null())
        .stderr(process::Stdio::null())
        .spawn();
}

fn wait(instance: &Instance, device: &Device) -> Result {
    let lifetime = device.expires_in.unwrap_or(Device::LIFETIME);
    let deadline = Instant::now() + Duration::from_secs(lifetime.min(Device::LIFETIME));
    let mut interval = match device.interval {
        0 => Device::INTERVAL,
        seconds => seconds.min(Device::LIFETIME),
    };
    loop {
        let left = deadline.saturating_duration_since(Instant::now());
        thread::sleep(Duration::from_secs(interval).min(left));
        if Instant::now() >= deadline {
            break;
        }
        let request = json!({"grant_type": "device_code", "device_code": device.device_code});
        match instance.post("auth/device/token", request) {
            Err(e) => match e.detail.as_str() {
                "authorization_pending" => {}
                "slow_down" => interval += 5,
                _ if e.kind == Kind::RateLimited => interval += 5,
                "access_denied" => {
                    let message = "the login request was denied";
                    return Err(Failure::new(Kind::AccessDenied, message));
                }
                "expired_token" => break,
                _ => return Err(e),
            },
            answer => return answer,
        }
    }
    Err(Failure::new(
        Kind::DeviceCodeExpired,
        "the login request expired before it was approved",
    ))
}

pub fn logout(context: &Context) -> Result {
    let mut store = Store::open(context.edition)?;
    let name = store.state.choose(context.args.profile.as_deref());
    if !store.contains(&name) {
        return Err(super::profiles::unknown(&name));
    }
    let profile = store.config.profiles.remove(&name).unwrap_or_default();
    let login = store.state.profiles.remove(&name).unwrap_or_default();
    if !login.refresh_token.is_empty()
        && let Ok(instance) = Instance::new(&profile.url)
    {
        // The login ends here even when the server cannot be told.
        let _ = instance.post("auth/logout", json!({"refresh_token": login.refresh_token}));
    }
    if store.state.current_profile == name {
        let mut left = store
            .config
            .profiles
            .keys()
            .chain(store.state.profiles.keys());
        store.state.current_profile = left.next().cloned().unwrap_or_default();
    }
    store.save()?;
    Ok(json!(format!("Logged out of profile {name:?}")))
}
