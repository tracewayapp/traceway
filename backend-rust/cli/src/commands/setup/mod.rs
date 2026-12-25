//! `setup apply`: submits a plan of projects, waits until it is approved in the dashboard, and writes
//! the credentials of the new projects into the files the plan names.
mod env_file;

use super::{login::CLOUD, read_line};
use crate::{
    api::{Body, Instance, Method, address},
    error::{Failure, Kind, Result, io_error, usage},
    plan::{self, field, upload_file, upload_key, upload_url, url_key},
    time::parse_duration,
};
use env_file::{Assignment, Outcome};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    env, fs,
    path::Path,
    thread,
    time::{Duration, Instant},
};
use url::Url;

const POLL: Duration = Duration::from_secs(3);

#[derive(clap::Subcommand)]
pub enum Command {
    /// Submit a setup plan for approval and write the resulting tokens into env files
    ///
    /// The plan is proposed as a draft: nothing is created until a logged-in user
    /// approves it in the Traceway dashboard (the /setup?mode=add page, or step 2
    /// of registration). This command waits for that decision, then writes each
    /// project's token into the env file named by the plan. Token values are
    /// never printed.
    ///
    /// Plan file format (JSON):
    ///
    ///   {
    ///     "url": "https://cloud.tracewayapp.com",
    ///     "projects": [
    ///       {"name": "Product Backend", "framework": "opentelemetry",
    ///        "envFile": "backend/.env", "envVar": "TRACEWAY_TOKEN"},
    ///       {"name": "Product Web", "framework": "svelte",
    ///        "envFile": "web/.env", "envVar": "PUBLIC_TRACEWAY_TOKEN",
    ///        "uploadTokenEnvFile": "web/.env.sourcemaps",
    ///        "deployment": {"platform": "Vercel", "instructions": "vercel env add ... <token>"}},
    ///       {"name": "Product iOS", "framework": "ios",
    ///        "envFile": "ios/Traceway.xcconfig", "envVar": "TRACEWAY_TOKEN"}
    ///     ]
    ///   }
    ///
    /// envVar gets the project token. On a server other than Traceway Cloud the same
    /// file also gets the server URL, under urlEnvVar (default: envVar with TOKEN
    /// replaced by URL, so PUBLIC_TRACEWAY_TOKEN gets PUBLIC_TRACEWAY_URL). On Cloud the
    /// SDKs need no URL: none is added, and a URL variable already in the file is
    /// reset to https://cloud.tracewayapp.com. The URL written is the one the server
    /// reports for itself, or the URL this command reached it at when the server
    /// names the same host with another scheme or path. A .properties file (Android
    /// local.properties) also takes dotted keys such as traceway.token, and an
    /// .xcconfig file stores "//" as "/$()/" so Xcode does not read the rest of the
    /// line as a comment. Missing directories are created.
    ///
    /// Projects whose release builds upload artifacts (browser source maps, Flutter
    /// symbols, Android mappings, iOS dSYMs) get an upload token. It is written only
    /// when the plan names uploadTokenEnvFile or uploadTokenEnvVar (default
    /// TRACEWAY_SOURCEMAP_TOKEN for browsers, TRACEWAY_UPLOAD_TOKEN otherwise; a public
    /// prefix such as VITE_ is refused), together with TRACEWAY_URL off Cloud (on
    /// Cloud a TRACEWAY_URL already in that file is reset to Cloud); otherwise it
    /// stays on the project's Connection page.
    ///
    /// envFormat "connectionString" (deprecated, from 1.x plans) writes a connection
    /// string instead of the token: envVar is set to <token>@<server>/api/report, on
    /// Cloud too, and no URL variable is written. An app that stays on
    /// @tracewayapp/react-native 1.x or 2.0 needs it; 2.1.0 starts from the token like
    /// every other SDK. An existing value is left alone only when it is exactly that
    /// string.
    ///
    /// Relative paths resolve against the plan file's directory. A deployment block
    /// marks a credential that must live in the hosting platform instead; its exact
    /// command (with the secret value) is shown on the dashboard's /setup?mode=add
    /// page after approval. The setup token is short-lived; pass it via --token-stdin
    /// or the TRACEWAY_SETUP_TOKEN env var rather than --token to keep it out of
    /// shell history. Re-running is safe: a pending draft is replaced and approved
    /// projects are matched by name instead of duplicated.
    ///
    /// A mobile app (Flutter, React Native, Android, iOS) whose written server URL is
    /// localhost or plain http:// gets a note on stderr: emulators and phones reach
    /// the computer by another address, and both platforms block cleartext http by
    /// default.
    #[command(verbatim_doc_comment)]
    Apply(Apply),
}

#[derive(clap::Args)]
pub struct Apply {
    /// Path to the setup plan JSON file (required)
    #[arg(long)]
    plan: String,
    /// Traceway base URL (default: the plan file's "url")
    #[arg(long, default_value = "", hide_default_value = true)]
    url: String,
    /// Setup token (tws_...); prefer --token-stdin or TRACEWAY_SETUP_TOKEN
    #[arg(long, conflicts_with = "token_stdin")]
    token: Option<String>,
    /// Read the setup token from stdin
    #[arg(long)]
    token_stdin: bool,
    /// How long to wait for the user to approve the plan
    #[arg(long, default_value = "30m")]
    wait_timeout: String,
}

impl Command {
    pub fn run(&self) -> Result {
        let Self::Apply(apply) = self;
        apply.run()
    }
}

/// The server, asked with a setup token.
struct Setup {
    instance: Instance,
    token: String,
}

impl Setup {
    fn send(&self, method: Method, path: &str, body: &Body) -> Result {
        let answer = self.instance.send(&self.token, method, path, &[], body);
        answer.map_err(|e| match e.kind {
            Kind::TokenExpired => Failure::new(
                Kind::InvalidSetupToken,
                "the setup token is invalid or expired",
            )
            .hint("generate a new setup token on the Traceway dashboard's /setup?mode=add page and retry"),
            _ => e,
        })
    }

    fn get(&self, path: &str) -> Result {
        self.send(Method::GET, path, &Body::None)
    }

    /// Waits for someone to decide on the plan, and returns the projects it made.
    fn decision(&self, patience: Duration) -> Result {
        let deadline = Instant::now() + patience;
        loop {
            let answer = self.get("setup/plan")?;
            match field(&answer, "status") {
                "approved" => return Ok(answer),
                "rejected" => {
                    let message = match field(&answer, "reason") {
                        "" => "the user rejected the setup plan".into(),
                        reason => format!("the user rejected the setup plan: {reason}"),
                    };
                    return Err(Failure::new(Kind::SetupPlanRejected, message)
                        .hint("revise the plan with the user and run setup apply again"));
                }
                _ => {}
            }
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                let message = "timed out waiting for the plan to be approved";
                return Err(Failure::new(Kind::SetupApprovalTimeout, message).hint(
                    "run setup apply again once the user is ready; re-submitting replaces the pending draft",
                ));
            }
            thread::sleep(POLL.min(left));
        }
    }
}

impl Apply {
    fn run(&self) -> Result {
        let invalid = |e: &dyn std::fmt::Display| usage(format!("{}: {e}", self.plan));
        let file = std::path::absolute(&self.plan).map_err(io_error)?;
        let folder = file.parent().unwrap_or(Path::new("/"));
        let source = fs::read(&file).map_err(|e| invalid(&e))?;
        let source: Value = serde_json::from_slice(&source).map_err(|e| invalid(&e))?;
        let plan = plan::validate(&source, folder).map_err(usage)?;
        let token = self.read_token()?;
        let url = match self.url.as_str() {
            "" => field(&source, "url"),
            url => url,
        };
        let url = address(url).ok_or_else(|| usage(format!("invalid Traceway URL {url:?}")))?;
        let patience = parse_duration(&self.wait_timeout)
            .map_err(|e| usage(format!("--wait-timeout: {e}")))?
            .to_std()
            .map_err(io_error)?;
        let setup = Setup {
            instance: Instance::new(&url).map_err(io_error)?,
            token,
        };

        let session = setup.get("setup/session")?;
        eprintln!(
            "Applying plan to organization {:?} on {url} as {}",
            field(&session, "organizationName"),
            field(&session, "email")
        );
        setup.send(Method::PUT, "setup/plan", &Body::Json(plan.clone()))?;
        let organization = match session["organizationId"].as_i64() {
            Some(id @ 1..) => format!("&organizationId={id}"),
            _ => String::new(),
        };
        eprintln!(
            "Plan submitted. Ask the user to review and approve it at {url}/setup?mode=add{organization} (it also appears on the registration page if they still have it open).\nWaiting for approval..."
        );
        let decision = setup.decision(patience)?;
        let backend = field(&session, "backendUrl");
        finish(&url, backend, folder, &plan, &decision)
    }

    fn read_token(&self) -> Result<String> {
        let token = match &self.token {
            _ if self.token_stdin => read_line()?,
            Some(token) => token.clone(),
            None => env::var("TRACEWAY_SETUP_TOKEN").unwrap_or_default(),
        };
        match token.trim() {
            "" => Err(usage("no setup token provided")),
            token => Ok(token.to_owned()),
        }
    }
}

/// Writes the credentials of every project that was made, and reports on all of the plan.
fn finish(url: &str, backend: &str, folder: &Path, plan: &Value, decision: &Value) -> Result {
    let made = decision["projects"].as_array().into_iter().flatten();
    let planned = plan["projects"].as_array().into_iter().flatten();
    let mut problem = None;
    let mut rows = vec![];
    for planned in planned {
        let Some(project) = made.clone().find(|made| made["name"] == planned["name"]) else {
            problem.get_or_insert_with(|| {
                Failure::new(
                    Kind::SetupProjectMissing,
                    "one or more approved projects could not be loaded",
                )
                .hint("review the setup in Traceway and rerun the plan to restore the missing project")
            });
            rows.push(json!({
                "id": "",
                "name": planned["name"],
                "framework": planned["framework"],
                "status": "missing",
                "hasUploadToken": false,
                "dashboardUrl": "",
                "connectionUrl": "",
            }));
            continue;
        };
        let reported = project["backendUrl"].as_str().unwrap_or(backend);
        let server = server_url(url, reported);
        let (row, written) = write_credentials(url, &server, folder, planned, project);
        if !written {
            // The report says which file and why.
            problem = Some(Failure::new(Kind::Silent(1), "env_write_failed"));
        }
        rows.push(row);
    }
    let report = json!({"projects": rows});
    match problem {
        None => Ok(report),
        Some(failure) => Err(Failure {
            partial: Some(Box::new(report)),
            ..failure
        }),
    }
}

/// The address apps are to report to. The server's own idea of it is taken unless the address that
/// was typed is known to be as good: it is the same host, or the server believes it is Cloud.
fn server_url(typed: &str, reported: &str) -> String {
    let Some(reported) = address(reported) else {
        return typed.to_owned();
    };
    let host = |url: &str| Url::parse(url).ok()?.host_str().map(String::from);
    let upgrades = reported.starts_with("https://") && typed.starts_with("http://");
    let same = host(typed) == host(&reported) && !upgrades;
    if same || reported == CLOUD && typed != CLOUD {
        return typed.to_owned();
    }
    reported
}

/// The two kinds of credentials a project has.
#[derive(Clone, Copy, PartialEq)]
enum Purpose {
    Telemetry,
    Upload,
}

/// What became of the credentials of one kind.
#[derive(Default)]
struct Written {
    outcome: Outcome,
    error: Option<String>,
}

impl Written {
    fn label(&self) -> Value {
        match &self.error {
            Some(error) => json!(format!("error: {error}")),
            None => json!(self.outcome),
        }
    }
}

/// Returns the project's row in the report, and whether every file could be written.
fn write_credentials(
    url: &str,
    server: &str,
    folder: &Path,
    planned: &Value,
    project: &Value,
) -> (Value, bool) {
    let id = field(project, "id");
    let token = field(project, "token");
    let upload_token = field(project, "sourceMapToken");
    let mut row = json!({
        "id": id,
        "name": project["name"],
        "framework": project["framework"],
        "status": project["status"],
        "hasUploadToken": !upload_token.is_empty(),
        "dashboardUrl": format!("{url}/?projectId={id}"),
        "connectionUrl": format!("{url}/connection?projectId={id}"),
    });
    if let Some(platform) = planned["deployment"]["platform"].as_str() {
        row["deploymentPlatform"] = json!(platform);
    }

    let mut files: BTreeMap<_, Vec<(Purpose, Assignment)>> = BTreeMap::new();
    let mut assign = |file: &str, purpose, key: String, value: &str, is_url: bool| {
        let assignments = files.entry(folder.join(file)).or_default();
        if !assignments.iter().any(|(_, other)| other.key == key) {
            let assignment = Assignment {
                key,
                value: value.to_owned(),
                // The SDKs report to Cloud by default.
                optional: is_url && value == CLOUD,
            };
            assignments.push((purpose, assignment));
        }
    };
    let env_file = field(planned, "envFile");
    let url_variable = url_key(planned);
    if !env_file.is_empty() {
        let key = field(planned, "envVar");
        row["envFile"] = json!(env_file);
        row["envVar"] = json!(key);
        if field(planned, "envFormat") == "connectionString" {
            let connection = format!("{token}@{server}/api/report");
            assign(env_file, Purpose::Telemetry, key.into(), &connection, false);
        } else {
            assign(env_file, Purpose::Telemetry, key.into(), token, false);
            assign(
                env_file,
                Purpose::Telemetry,
                url_variable.clone(),
                server,
                true,
            );
        }
    }
    let upload_path = upload_file(planned);
    let uploads = !upload_path.is_empty() && !upload_token.is_empty();
    if uploads {
        let key = upload_key(planned);
        row["uploadTokenEnvFile"] = json!(upload_path);
        row["uploadTokenEnvVar"] = json!(key);
        assign(
            upload_path,
            Purpose::Upload,
            key.into(),
            upload_token,
            false,
        );
        assign(
            upload_path,
            Purpose::Upload,
            upload_url(planned),
            server,
            true,
        );
    }

    let mut telemetry = Written::default();
    let mut upload = Written::default();
    for (path, assignments) in files {
        let (purposes, assignments): (Vec<_>, Vec<_>) = assignments.into_iter().unzip();
        let outcomes = env_file::write(&path, &assignments);
        for (n, purpose) in purposes.into_iter().enumerate() {
            let written = match purpose {
                Purpose::Telemetry => &mut telemetry,
                Purpose::Upload => &mut upload,
            };
            match &outcomes {
                Err(e) => written.error = Some(e.to_string()),
                Ok(outcomes) => {
                    written.outcome = written.outcome.max(outcomes[n].unwrap_or_default());
                    let is_url = assignments[n].key == url_variable;
                    if purpose == Purpose::Telemetry && is_url && outcomes[n].is_some() {
                        row["urlEnvVar"] = json!(url_variable);
                    }
                }
            }
        }
    }
    if !env_file.is_empty() {
        row["envResult"] = telemetry.label();
        if telemetry.error.is_none() {
            warn_about_devices(field(planned, "framework"), server);
        }
    }
    if uploads {
        row["uploadTokenResult"] = upload.label();
    }
    (row, telemetry.error.is_none() && upload.error.is_none())
}

fn warn_about_devices(framework: &str, server: &str) {
    let mobile = matches!(framework, "ios" | "android" | "react-native" | "flutter");
    if mobile && (server.starts_with("http://") || server.contains("localhost")) {
        eprintln!("Mobile devices may require a reachable HTTPS server instead of {server}.");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chooses_the_server() {
        for (typed, reported, expected) in [
            ("http://a:1", "", "http://a:1"),
            ("http://a:1", "http://b", "http://b"),
            ("http://a:1", "http://a:2", "http://a:1"),
            ("http://a", "https://a/", "https://a"),
            ("https://a", CLOUD, "https://a"),
            (CLOUD, CLOUD, CLOUD),
        ] {
            assert_eq!(server_url(typed, reported), expected, "{typed} {reported}");
        }
    }
}
