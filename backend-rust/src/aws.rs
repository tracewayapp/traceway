//! Where the AWS SDK for Go finds credentials when S3_ACCESS_KEY and S3_SECRET_KEY are not set, in its
//! order: the environment, a web identity token (EKS), the shared files, then the container (ECS, EKS
//! Pod Identity) or the instance (EC2) the server runs on. Temporary ones are renewed before they end.
use crate::unwind::Lock;
use anyhow::{Context, Result, bail, ensure};
use chrono::{DateTime, Utc};
use reqwest::blocking::Client;
use rusty_s3::Credentials;
use serde::Deserialize;
use std::{collections::HashMap, env, fs, path::PathBuf, sync::Mutex, time::Duration};

// Well over the minute a signed URL is valid for, as the SDK's own cache leaves.
const EARLY: i64 = 300;
const METADATA: &str = "http://169.254.169.254";

#[derive(Clone)]
struct Key {
    credentials: Credentials,
    ends: Option<DateTime<Utc>>,
}
impl Key {
    fn lasts(&self, seconds: i64) -> bool {
        self.ends
            .is_none_or(|end| (end - Utc::now()).num_seconds() > seconds)
    }
}

#[derive(Default)]
pub struct Provider(Mutex<Option<Key>>);
impl Provider {
    pub fn fixed(id: String, secret: String) -> Self {
        Self(Mutex::new(Some(Key {
            credentials: Credentials::new(id, secret),
            ends: None,
        })))
    }
    /// One caller renews at a time; the others wait for it, as they would for their own.
    pub fn get(&self) -> Result<Credentials> {
        let mut key = self.0.guard();
        if let Some(key) = key.as_ref().filter(|key| key.lasts(EARLY)) {
            return Ok(key.credentials.clone());
        }
        match find() {
            Ok(found) => Ok(key.insert(found).credentials.clone()),
            // The renewal failed early, so what it would replace may still be good.
            Err(e) => key
                .as_ref()
                .filter(|key| key.lasts(60))
                .map(|key| key.credentials.clone())
                .ok_or(e),
        }
    }
}

fn setting(names: &[&str]) -> Option<String> {
    names
        .iter()
        .find_map(|name| env::var(name).ok().filter(|v| !v.is_empty()))
}
fn client() -> Result<Client> {
    // The metadata addresses are link-local: never through a proxy, and quick to answer or absent.
    Ok(Client::builder()
        .no_proxy()
        .connect_timeout(Duration::from_secs(1))
        .timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::none())
        .build()?)
}

fn find() -> Result<Key> {
    if let (Some(id), Some(secret)) = (
        setting(&["AWS_ACCESS_KEY_ID", "AWS_ACCESS_KEY"]),
        setting(&["AWS_SECRET_ACCESS_KEY", "AWS_SECRET_KEY"]),
    ) {
        return Ok(key(id, secret, setting(&["AWS_SESSION_TOKEN"]), None));
    }
    if let (Some(file), Some(role)) = (
        setting(&["AWS_WEB_IDENTITY_TOKEN_FILE"]),
        setting(&["AWS_ROLE_ARN"]),
    ) {
        return web_identity(&file, &role).context("AWS web identity credentials");
    }
    if let Some(key) = shared() {
        return Ok(key);
    }
    let relative = setting(&["AWS_CONTAINER_CREDENTIALS_RELATIVE_URI"])
        .map(|path| format!("http://169.254.170.2{path}"));
    if let Some(url) = relative.or_else(|| setting(&["AWS_CONTAINER_CREDENTIALS_FULL_URI"])) {
        return container(&url).context("AWS container credentials");
    }
    if setting(&["AWS_EC2_METADATA_DISABLED"]).is_some_and(|v| v.eq_ignore_ascii_case("true")) {
        bail!("no AWS credentials: set S3_ACCESS_KEY and S3_SECRET_KEY, or give the server a role");
    }
    let base = setting(&["AWS_EC2_METADATA_SERVICE_ENDPOINT"]);
    instance(base.as_deref().unwrap_or(METADATA)).context(
        "no AWS credentials: set S3_ACCESS_KEY and S3_SECRET_KEY, or give the server a role (instance metadata)",
    )
}

fn key(id: String, secret: String, token: Option<String>, ends: Option<DateTime<Utc>>) -> Key {
    let credentials = match token.filter(|t| !t.is_empty()) {
        Some(token) => Credentials::new_with_token(id, secret, token),
        None => Credentials::new(id, secret),
    };
    Key { credentials, ends }
}

// What the container and instance endpoints answer.
#[derive(Deserialize)]
#[serde(rename_all = "PascalCase")]
struct Answer {
    access_key_id: String,
    secret_access_key: String,
    token: Option<String>,
    expiration: Option<DateTime<Utc>>,
}
impl From<Answer> for Key {
    fn from(a: Answer) -> Self {
        key(a.access_key_id, a.secret_access_key, a.token, a.expiration)
    }
}

fn container(url: &str) -> Result<Key> {
    let mut request = client()?.get(url);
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

fn instance(base: &str) -> Result<Key> {
    let client = client()?;
    let base = base.trim_end_matches('/');
    let token = client
        .put(format!("{base}/latest/api/token"))
        .header("X-aws-ec2-metadata-token-ttl-seconds", "300")
        .send()?
        .error_for_status()?
        .text()?;
    let read = |path: &str| -> Result<String> {
        Ok(client
            .get(format!(
                "{base}/latest/meta-data/iam/security-credentials/{path}"
            ))
            .header("X-aws-ec2-metadata-token", &token)
            .send()?
            .error_for_status()?
            .text()?)
    };
    let roles = read("")?;
    let role = roles.lines().next().unwrap_or_default().trim();
    ensure!(!role.is_empty(), "the instance has no role");
    Ok(serde_json::from_str::<Answer>(&read(role)?)?.into())
}

fn web_identity(file: &str, role: &str) -> Result<Key> {
    let region = setting(&["AWS_REGION", "AWS_DEFAULT_REGION", "S3_REGION"])
        .context("no region for the token service")?;
    let url = setting(&["AWS_ENDPOINT_URL_STS"])
        .unwrap_or_else(|| format!("https://sts.{region}.amazonaws.com"));
    let token = fs::read_to_string(file)?;
    let session = setting(&["AWS_ROLE_SESSION_NAME"]).unwrap_or_else(|| "traceway".into());
    let response = traceway_rust::egress::builder()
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
    let body = response.text()?;
    ensure!(
        status.is_success(),
        "the token service answered {status}: {}",
        element(&body, "Message").unwrap_or_default()
    );
    let field =
        |name: &str| element(&body, name).with_context(|| format!("no {name} in the answer"));
    Ok(key(
        field("AccessKeyId")?,
        field("SecretAccessKey")?,
        Some(field("SessionToken")?),
        Some(field("Expiration")?.parse()?),
    ))
}
// The values are base64, identifiers and times; none needs XML unescaping.
fn element(xml: &str, name: &str) -> Option<String> {
    let (_, rest) = xml.split_once(&format!("<{name}>"))?;
    let (value, _) = rest.split_once(&format!("</{name}>"))?;
    Some(value.trim().into())
}

fn shared() -> Option<Key> {
    let home = || {
        setting(&["HOME"])
            .map(PathBuf::from)
            .map(|h| h.join(".aws"))
    };
    let file = |var: &str, name: &str| {
        let path = setting(&[var])
            .map(PathBuf::from)
            .or_else(|| home().map(|h| h.join(name)))?;
        fs::read_to_string(path).ok()
    };
    let profile =
        setting(&["AWS_PROFILE", "AWS_DEFAULT_PROFILE"]).unwrap_or_else(|| "default".into());
    let mut values = HashMap::new();
    // The credentials file wins over the config file.
    for text in [
        file("AWS_CONFIG_FILE", "config"),
        file("AWS_SHARED_CREDENTIALS_FILE", "credentials"),
    ]
    .into_iter()
    .flatten()
    {
        values.extend(section(&text, &profile));
    }
    Some(key(
        values.remove("aws_access_key_id")?,
        values.remove("aws_secret_access_key")?,
        values.remove("aws_session_token"),
        None,
    ))
}
fn section(text: &str, profile: &str) -> HashMap<String, String> {
    let mut inside = false;
    let mut values = HashMap::new();
    for line in text.lines().map(str::trim) {
        if let Some(name) = line.strip_prefix('[').and_then(|l| l.strip_suffix(']')) {
            let name = name.trim();
            inside = name.strip_prefix("profile ").unwrap_or(name).trim() == profile;
        } else if inside
            && !line.starts_with(['#', ';'])
            && let Some((k, v)) = line.split_once('=')
        {
            values.insert(k.trim().to_lowercase(), v.trim().to_owned());
        }
    }
    values
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};

    #[test]
    fn an_instance_role_is_read_over_imdsv2() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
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
        let key = instance(&base).unwrap();
        assert!(key.lasts(EARLY));
        assert_eq!(key.credentials.key(), "AKIA");
        let seen = server.join().unwrap();
        assert!(seen[0].starts_with("put /latest/api/token"));
        assert!(seen[2].starts_with("get /latest/meta-data/iam/security-credentials/app-role"));
        assert!(seen[2].contains("x-aws-ec2-metadata-token: session"));
    }

    #[test]
    fn shared_files_and_expiry() {
        let text = "[default]\naws_access_key_id = A\n# x=y\n[profile prod]\naws_access_key_id=B\naws_secret_access_key = c=d\n";
        assert_eq!(section(text, "default")["aws_access_key_id"], "A");
        assert_eq!(section(text, "prod")["aws_secret_access_key"], "c=d");
        assert_eq!(
            element("<a><Expiration> x </Expiration></a>", "Expiration").unwrap(),
            "x"
        );
        let soon = Some(Utc::now() + chrono::Duration::seconds(100));
        let key = key("A".into(), "b".into(), None, soon);
        assert!(key.lasts(60) && !key.lasts(EARLY));
    }
}
