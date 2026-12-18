use super::*;
use plan::{field, upload_file, upload_key, upload_url, url_key};
use std::{
    collections::BTreeMap,
    fs,
    io::Write,
    os::unix::fs::PermissionsExt,
    path::Path,
    time::{Duration, Instant},
};
use url::Url;

#[derive(clap::Subcommand)]
pub enum Action {
    Apply {
        #[arg(long)]
        plan: String,
        #[arg(long, default_value = "")]
        url: String,
        #[arg(long, conflicts_with = "token_stdin")]
        token: Option<String>,
        #[arg(long)]
        token_stdin: bool,
        #[arg(long, default_value = "30m")]
        wait_timeout: String,
    },
}
const CLOUD: &str = "https://cloud.tracewayapp.com";
fn normalize(s: &str) -> Result<String> {
    let url = Url::parse(s.trim()).map_err(|_| usage("Invalid Traceway URL"))?;
    if !matches!(url.scheme(), "http" | "https")
        || url.host().is_none()
        || url.password().is_some()
        || !url.username().is_empty()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err(usage("Invalid Traceway URL"));
    }
    Ok(url.as_str().trim_end_matches('/').into())
}
fn instance(base: &str, reported: &str) -> String {
    let Ok(server) = normalize(reported) else {
        return base.into();
    };
    if (server == CLOUD && base != CLOUD)
        || (Url::parse(base).unwrap().host_str() == Url::parse(&server).unwrap().host_str()
            && !(server.starts_with("https://") && base.starts_with("http://")))
    {
        base.into()
    } else {
        server
    }
}
struct WriteKey {
    key: String,
    value: String,
    url: bool,
    upload: bool,
}

fn prefix<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    let mut body = line.trim_start();
    if let Some(tail) = body
        .strip_prefix("export")
        .filter(|s| s.starts_with(char::is_whitespace))
    {
        body = tail.trim_start()
    }
    body.strip_prefix(key)?.trim_start().strip_prefix('=')?;
    Some(&line[..line.len() - body.len()])
}

fn edit(file: &Path, keys: &[WriteKey], results: &mut [usize; 2]) -> Result<()> {
    let old = match fs::read_to_string(file) {
        Ok(s) => Some(s),
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(io_error(e)),
    };
    let mut content = old.clone().unwrap_or_default();
    let mut exists = old.is_some();
    let eol = if content.contains("\r\n") {
        "\r\n"
    } else {
        "\n"
    };
    let xc = file
        .extension()
        .is_some_and(|s| s.eq_ignore_ascii_case("xcconfig"));
    for w in keys {
        if w.value.contains(['\n', '\r', '\0']) {
            return Err(usage("Invalid environment value"));
        }
        let mut found = false;
        let mut next = String::new();
        let value = if xc {
            w.value.replace("//", "/$()/")
        } else {
            w.value.clone()
        };
        for line in content.split_inclusive('\n') {
            if let Some(indent) = prefix(line, &w.key) {
                found = true;
                let suffix = &line[line.trim_end_matches(['\n', '\r']).len()..];
                next.push_str(&format!("{indent}{}={value}{suffix}", w.key))
            } else {
                next.push_str(line)
            }
        }
        if !found {
            if w.url && w.value == CLOUD {
                continue;
            }
            if !next.is_empty() && !next.ends_with('\n') {
                next += eol
            }
            next += &format!("{}={value}{eol}", w.key)
        }
        let rank = if content == next {
            0
        } else if !exists {
            3
        } else if !found {
            2
        } else {
            1
        };
        let result = &mut results[usize::from(w.upload)];
        *result = (*result).max(rank);
        content = next;
        exists = true;
    }
    if old.as_deref() == Some(&content) {
        return Ok(());
    }
    let dir = file
        .parent()
        .ok_or_else(|| usage("Invalid environment file name"))?;
    fs::create_dir_all(dir).map_err(io_error)?;
    let permissions = if old.is_some() {
        fs::metadata(file).map_err(io_error)?.permissions()
    } else {
        fs::Permissions::from_mode(0o600)
    };
    let mut tmp = tempfile::NamedTempFile::new_in(dir).map_err(io_error)?;
    tmp.write_all(content.as_bytes()).map_err(io_error)?;
    tmp.as_file()
        .set_permissions(permissions)
        .map_err(io_error)?;
    tmp.persist(file).map_err(io_error)?;
    Ok(())
}

fn apply(base: &str, dir: &Path, p: &Value, project: &Value, session: &Value) -> Result {
    let id = field(project, "id");
    let token = field(project, "token");
    let upload = field(project, "sourceMapToken");
    let reported = project["backendUrl"]
        .as_str()
        .unwrap_or_else(|| field(session, "backendUrl"));
    let server = instance(base, reported);
    let mut summary = json!({"id":id,"name":project["name"],"framework":project["framework"],"status":project["status"],"hasUploadToken":!upload.is_empty(),
        "dashboardUrl":format!("{base}/?projectId={id}"),"connectionUrl":format!("{base}/connection?projectId={id}")});
    if let Some(platform) = p["deployment"]["platform"].as_str() {
        summary["deploymentPlatform"] = json!(platform)
    }
    let mut files = BTreeMap::new();
    let mut add = |file: &str, key: String, value: String, url: bool, upload: bool| {
        let entries: &mut Vec<WriteKey> = files.entry(dir.join(file)).or_default();
        if !entries.iter().any(|e| e.key == key) {
            entries.push(WriteKey {
                key,
                value,
                url,
                upload,
            })
        }
    };
    let file = field(p, "envFile");
    let key = field(p, "envVar");
    if !file.is_empty() {
        summary["envFile"] = json!(file);
        summary["envVar"] = json!(key);
        if p["envFormat"] == "connectionString" {
            add(
                file,
                key.into(),
                format!("{token}@{server}/api/report"),
                false,
                false,
            )
        } else {
            add(file, key.into(), token.into(), false, false);
            add(file, url_key(p), server.clone(), true, false);
            if server != CLOUD {
                summary["urlEnvVar"] = json!(url_key(p))
            }
        }
    }
    let dest = upload_file(p);
    if !dest.is_empty() && !upload.is_empty() {
        summary["uploadTokenEnvFile"] = json!(dest);
        summary["uploadTokenEnvVar"] = json!(upload_key(p));
        add(dest, upload_key(p).into(), upload.into(), false, true);
        add(dest, upload_url(p), server.clone(), true, true);
    }
    let mut results = [0, 0];
    for (path, writes) in files {
        edit(&path, &writes, &mut results)?
    }
    let labels = ["unchanged", "updated", "added", "created"];
    if !file.is_empty() {
        summary["envResult"] = json!(labels[results[0]]);
        if matches!(
            field(p, "framework"),
            "ios" | "android" | "react-native" | "flutter"
        ) && (server.starts_with("http://") || server.contains("localhost"))
        {
            eprintln!("Mobile devices may require a reachable HTTPS server instead of {server}.");
        }
    }
    if !summary["uploadTokenEnvFile"].is_null() {
        summary["uploadTokenResult"] = json!(labels[results[1]])
    }
    Ok(summary)
}
impl Action {
    pub fn run(&self) -> Result {
        let Self::Apply {
            plan: filename,
            url,
            token,
            token_stdin,
            wait_timeout,
        } = self;
        let file = std::path::absolute(filename).map_err(io_error)?;
        let dir = file.parent().ok_or_else(|| usage("Missing plan file"))?;
        let source: Value = serde_json::from_slice(&fs::read(&file).map_err(usage_file)?)
            .map_err(|_| usage("Invalid setup plan"))?;
        let body = plan::validate(&source, dir).map_err(usage)?;
        let token = if *token_stdin {
            let mut buf = String::new();
            io::stdin().read_line(&mut buf).map_err(io_error)?;
            buf
        } else {
            token
                .clone()
                .or_else(|| std::env::var("TRACEWAY_SETUP_TOKEN").ok())
                .unwrap_or_default()
        };
        let secret = token.trim();
        if secret.is_empty() {
            return Err(usage("no setup token provided"));
        }
        let base = normalize(if url.is_empty() {
            field(&source, "url")
        } else {
            url
        })?;
        let wait =
            humantime::parse_duration(wait_timeout).map_err(|_| usage("Invalid wait timeout"))?;
        let client = reqwest::blocking::Client::builder()
            .timeout(Duration::from_secs(40))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(io_error)?;
        let call = |method, path, data| {
            session::send_method(&client, &base, path, secret, &[], data, method)
        };
        let session = call("GET", "setup/session", None)?;
        call("PUT", "setup/plan", Some(&body))?;
        eprintln!(
            "Review the proposal at {base}/setup?mode=add&organizationId={}",
            session["organizationId"]
        );
        let start = Instant::now();
        let decision = loop {
            let reply = call("GET", "setup/plan", None)?;
            match field(&reply, "status") {
                "approved" => break reply,
                "rejected" => {
                    return Err(fail(
                        1,
                        "setup_plan_rejected",
                        format!("Setup plan rejected. {}", field(&reply, "reason")),
                    ));
                }
                _ => {}
            }
            if start.elapsed() >= wait {
                return Err(fail(
                    1,
                    "setup_approval_timeout",
                    "Timed out waiting for approval",
                ));
            }
            std::thread::sleep(Duration::from_secs(3).min(wait.saturating_sub(start.elapsed())));
        };
        let mut projects = vec![];
        for p in body["projects"].as_array().unwrap() {
            let project = decision["projects"]
                .as_array()
                .into_iter()
                .flatten()
                .find(|row| row["name"] == p["name"])
                .ok_or_else(|| {
                    fail(
                        1,
                        "setup_project_missing",
                        "Missing project in approved plan",
                    )
                })?;
            projects.push(apply(&base, dir, p, project, &session)?);
        }
        Ok(json!({"projects":projects}))
    }
}
fn usage_file(e: io::Error) -> Failure {
    usage(e.to_string())
}
