//! Credentials for a bucket when `S3_ACCESS_KEY` and `S3_SECRET_KEY` are not set. They are looked for
//! where every AWS tool looks, in the same order: the environment, a web identity token (EKS), the
//! shared files, then the container (ECS, EKS Pod Identity) or the instance (EC2) the server runs on.

use std::{collections::HashMap, fs, path::Path, sync::Mutex, time::Duration};

use anyhow::{Context, Result, ensure};
use chrono::{DateTime, Utc};
use reqwest::{blocking::Client, redirect};
use rusty_s3::Credentials;
use serde::Deserialize;

use crate::{egress, environment, unwind::Lock};

/// How many seconds before their end temporary credentials are renewed. A signed address stops working
/// with the credentials that signed it, so this leaves time for the request.
const EARLY: i64 = 300;
/// How many seconds they must have left when the renewal fails.
const LAST_RESORT: i64 = 60;

const CONTAINER: &str = "http://169.254.170.2";
const INSTANCE: &str = "http://169.254.169.254";

const NONE_FOUND: &str =
    "no AWS credentials: set S3_ACCESS_KEY and S3_SECRET_KEY, or give the server a role";

#[derive(Clone)]
struct Key {
    credentials: Credentials,
    /// None for one that lasts.
    ends: Option<DateTime<Utc>>,
}

impl Key {
    fn new(id: String, secret: String, token: Option<String>, ends: Option<DateTime<Utc>>) -> Self {
        let credentials = match token.filter(|token| !token.is_empty()) {
            Some(token) => Credentials::new_with_token(id, secret, token),
            None => Credentials::new(id, secret),
        };
        Self { credentials, ends }
    }

    fn lasts(&self, seconds: i64) -> bool {
        self.ends
            .is_none_or(|end| (end - Utc::now()).num_seconds() > seconds)
    }
}

/// Credentials that are renewed before they end. The default looks for them on first use.
#[derive(Default)]
pub struct Provider(Mutex<Option<Key>>);

impl Provider {
    pub fn fixed(id: String, secret: String) -> Self {
        Self(Mutex::new(Some(Key::new(id, secret, None, None))))
    }

    /// One caller renews at a time, and the others wait for it.
    pub fn get(&self) -> Result<Credentials> {
        let mut key = self.0.guard();
        if let Some(key) = key.as_ref().filter(|key| key.lasts(EARLY)) {
            return Ok(key.credentials.clone());
        }
        match find() {
            Ok(found) => Ok(key.insert(found).credentials.clone()),
            Err(e) => match key.as_ref().filter(|key| key.lasts(LAST_RESORT)) {
                Some(key) => Ok(key.credentials.clone()),
                None => Err(e),
            },
        }
    }
}

/// The first of these variables that is set.
fn setting(names: &[&str]) -> Option<String> {
    names.iter().find_map(|name| environment::text(name))
}

fn find() -> Result<Key> {
    let id = setting(&["AWS_ACCESS_KEY_ID", "AWS_ACCESS_KEY"]);
    let secret = setting(&["AWS_SECRET_ACCESS_KEY", "AWS_SECRET_KEY"]);
    if let (Some(id), Some(secret)) = (id, secret) {
        let token = setting(&["AWS_SESSION_TOKEN"]);
        return Ok(Key::new(id, secret, token, None));
    }
    let file = setting(&["AWS_WEB_IDENTITY_TOKEN_FILE"]);
    let role = setting(&["AWS_ROLE_ARN"]);
    if let (Some(file), Some(role)) = (file, role) {
        return web_identity(&file, &role).context("AWS web identity credentials");
    }
    if let Some(key) = shared_files() {
        return Ok(key);
    }
    let container = setting(&["AWS_CONTAINER_CREDENTIALS_RELATIVE_URI"])
        .map(|path| format!("{CONTAINER}{path}"))
        .or_else(|| setting(&["AWS_CONTAINER_CREDENTIALS_FULL_URI"]));
    if let Some(url) = container {
        return of_container(&url).context("AWS container credentials");
    }
    let is_off = setting(&["AWS_EC2_METADATA_DISABLED"]);
    ensure!(
        !is_off.is_some_and(|off| off.eq_ignore_ascii_case("true")),
        NONE_FOUND
    );
    let url = setting(&["AWS_EC2_METADATA_SERVICE_ENDPOINT"]);
    of_instance(url.as_deref().unwrap_or(INSTANCE)).context(NONE_FOUND)
}

/// Asks the token service for the credentials of a role, with the token the cluster gave the server.
fn web_identity(token_file: &str, role: &str) -> Result<Key> {
    let region = setting(&["AWS_REGION", "AWS_DEFAULT_REGION", "S3_REGION"])
        .context("no region for the token service")?;
    let url = setting(&["AWS_ENDPOINT_URL_STS"])
        .unwrap_or_else(|| format!("https://sts.{region}.amazonaws.com"));
    let session = setting(&["AWS_ROLE_SESSION_NAME"]).unwrap_or_else(|| "traceway".into());
    let token = fs::read_to_string(token_file)?;
    let response = egress::builder()
        .timeout(Duration::from_secs(10))
        .build()?
        .post(url)
        .header("Accept", "application/xml")
        .form(&[
            ("Action", "AssumeRoleWithWebIdentity"),
            ("Version", "2011-06-15"),
            ("RoleArn", role),
            ("RoleSessionName", &session),
            ("WebIdentityToken", token.trim()),
        ])
        .send()
        .map_err(reqwest::Error::without_url)?;
    let status = response.status();
    let answer = response.text()?;
    ensure!(
        status.is_success(),
        "the token service answered {status}: {}",
        element(&answer, "Message").unwrap_or_default()
    );
    let field =
        |name: &str| element(&answer, name).with_context(|| format!("no {name} in the answer"));
    Ok(Key::new(
        field("AccessKeyId")?,
        field("SecretAccessKey")?,
        Some(field("SessionToken")?),
        Some(field("Expiration")?.parse()?),
    ))
}

/// The text of an XML element. Keys, tokens and times hold nothing that XML escapes.
fn element(xml: &str, name: &str) -> Option<String> {
    let (_, rest) = xml.split_once(&format!("<{name}>"))?;
    let (value, _) = rest.split_once(&format!("</{name}>"))?;
    Some(value.trim().into())
}

/// The key of a profile in `~/.aws`. The credentials file wins over the config file.
fn shared_files() -> Option<Key> {
    let read = |variable: &str, name: &str| {
        let path = setting(&[variable]).map(Into::into).or_else(|| {
            let home = setting(&["HOME"])?;
            Some(Path::new(&home).join(".aws").join(name))
        });
        fs::read_to_string(path?).ok()
    };
    let profile =
        setting(&["AWS_PROFILE", "AWS_DEFAULT_PROFILE"]).unwrap_or_else(|| "default".into());
    let files = [
        read("AWS_CONFIG_FILE", "config"),
        read("AWS_SHARED_CREDENTIALS_FILE", "credentials"),
    ];
    let mut values = HashMap::new();
    for text in files.iter().flatten() {
        values.extend(section(text, &profile));
    }
    Some(Key::new(
        values.remove("aws_access_key_id")?,
        values.remove("aws_secret_access_key")?,
        values.remove("aws_session_token"),
        None,
    ))
}

/// The settings of a profile. The config file writes `[profile name]`, the credentials file `[name]`.
fn section(text: &str, profile: &str) -> HashMap<String, String> {
    let mut is_wanted = false;
    let mut values = HashMap::new();
    for line in text.lines().map(str::trim) {
        let title = line.strip_prefix('[').and_then(|l| l.strip_suffix(']'));
        if let Some(title) = title.map(str::trim) {
            is_wanted = title.strip_prefix("profile ").unwrap_or(title).trim() == profile;
        } else if is_wanted
            && !line.starts_with(['#', ';'])
            && let Some((key, value)) = line.split_once('=')
        {
            values.insert(key.trim().to_lowercase(), value.trim().to_owned());
        }
    }
    values
}

/// What the endpoints of containers and instances answer.
#[derive(Deserialize)]
#[serde(rename_all = "PascalCase")]
struct Answer {
    access_key_id: String,
    secret_access_key: String,
    token: Option<String>,
    expiration: Option<DateTime<Utc>>,
}

impl From<Answer> for Key {
    fn from(answer: Answer) -> Self {
        Self::new(
            answer.access_key_id,
            answer.secret_access_key,
            answer.token,
            answer.expiration,
        )
    }
}

/// For the link-local addresses: they are quick to answer or absent, and no proxy reaches them.
fn local_client() -> reqwest::Result<Client> {
    Client::builder()
        .no_proxy()
        .connect_timeout(Duration::from_secs(1))
        .timeout(Duration::from_secs(5))
        .redirect(redirect::Policy::none())
        .build()
}

fn of_container(url: &str) -> Result<Key> {
    let mut request = local_client()?.get(url);
    let token = match setting(&["AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE"]) {
        Some(file) => Some(fs::read_to_string(file)?.trim().to_owned()),
        None => setting(&["AWS_CONTAINER_AUTHORIZATION_TOKEN"]),
    };
    if let Some(token) = token {
        request = request.header("Authorization", token);
    }
    let answer: Answer = request.send()?.error_for_status()?.json()?;
    Ok(answer.into())
}

fn of_instance(url: &str) -> Result<Key> {
    let client = local_client()?;
    let url = url.trim_end_matches('/');
    let session = client
        .put(format!("{url}/latest/api/token"))
        .header("X-aws-ec2-metadata-token-ttl-seconds", "300")
        .send()?
        .error_for_status()?
        .text()?;
    let read = |path: &str| {
        client
            .get(format!(
                "{url}/latest/meta-data/iam/security-credentials/{path}"
            ))
            .header("X-aws-ec2-metadata-token", &session)
            .send()?
            .error_for_status()?
            .text()
    };
    let roles = read("")?;
    let role = roles.lines().next().unwrap_or_default().trim();
    ensure!(!role.is_empty(), "the instance has no role");
    let answer: Answer = serde_json::from_str(&read(role)?)?;
    Ok(answer.into())
}

#[cfg(test)]
mod tests {
    use std::{
        io::{Read, Write},
        net::TcpListener,
        thread,
    };

    use super::*;

    #[test]
    fn an_instance_tells_the_key_of_its_role() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = thread::spawn(move || {
            let mut seen = vec![];
            for body in [
                "session",
                "app-role\n",
                r#"{"Code":"Success","AccessKeyId":"AKIA","SecretAccessKey":"s","Token":"t","Expiration":"2099-01-01T00:00:00Z"}"#,
            ] {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0; 4096];
                let n = stream.read(&mut buf).unwrap();
                seen.push(String::from_utf8_lossy(&buf[..n]).to_lowercase());
                write!(
                    stream,
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                )
                .unwrap();
            }
            seen
        });
        let key = of_instance(&base).unwrap();
        assert!(key.lasts(EARLY));
        assert_eq!(key.credentials.key(), "AKIA");
        let seen = server.join().unwrap();
        assert!(seen[0].starts_with("put /latest/api/token"));
        assert!(seen[2].starts_with("get /latest/meta-data/iam/security-credentials/app-role"));
        assert!(seen[2].contains("x-aws-ec2-metadata-token: session"));
    }

    #[test]
    fn a_profile_is_read_and_a_key_ends() {
        let text = "[default]\naws_access_key_id = A\n# x=y\n[profile prod]\naws_access_key_id=B\naws_secret_access_key = c=d\n";
        assert_eq!(section(text, "default")["aws_access_key_id"], "A");
        assert_eq!(section(text, "prod")["aws_secret_access_key"], "c=d");
        assert_eq!(
            element("<a><Expiration> x </Expiration></a>", "Expiration").unwrap(),
            "x"
        );
        let soon = Some(Utc::now() + chrono::Duration::seconds(100));
        let key = Key::new("A".into(), "b".into(), None, soon);
        assert!(key.lasts(60) && !key.lasts(EARLY));
    }
}
