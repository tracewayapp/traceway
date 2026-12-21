//! AI SRE, Traceway Cloud's agent that investigates new errors and opens tested fixes in GitHub:
//! the `sre` commands of the write edition and the MCP tools of a Cloud instance.
use super::*;
use clap::Subcommand;

pub(super) const HOST: &str = "cloud.tracewayapp.com";

/// TRACEWAY_CLOUD_ORIGIN names one more origin to treat as Cloud, for running a Cloud build locally.
pub(super) fn is_cloud(instance: &str) -> bool {
    let Ok(url) = url::Url::parse(instance.trim()) else {
        return false;
    };
    let extra = std::env::var("TRACEWAY_CLOUD_ORIGIN").unwrap_or_default();
    url.host_str() == Some(HOST)
        || url::Url::parse(extra.trim())
            .is_ok_and(|extra| extra.has_host() && extra.origin() == url.origin())
}

type Params<'a> = &'a [(&'a str, &'a str)];
type Call<'a> = &'a mut dyn FnMut(&str, &str, Params, Option<Value>) -> Result;

/// Every AI SRE server answers these routes, so a 404 means that this one runs no AI SRE.
fn unavailable(e: Failure) -> Failure {
    if e.kind == "not_found" {
        return bare(2, "not_available", "AI SRE is not available on this server");
    }
    e
}
fn organization(call: Call, project: &str) -> Result<i64> {
    call("GET", "projects", &[], None)?
        .as_array()
        .into_iter()
        .flatten()
        .find(|p| p["id"] == project)
        .and_then(|p| p["organizationId"].as_i64())
        .filter(|org| *org != 0)
        .ok_or_else(|| bare(5, "not_found", "resource not found"))
}
fn status(call: Call, org: i64) -> Result {
    call("GET", &format!("organizations/{org}/sre/status"), &[], None)
        .map(|v| gotypes::shape(v, &gotypes::SRE_STATUS))
        .map_err(unavailable)
}
fn reports(call: Call, org: i64, page: i64, size: i64) -> Result {
    let (page, size) = (page.to_string(), size.to_string());
    let params = [("page", page.as_str()), ("pageSize", &size)];
    call(
        "GET",
        &format!("organizations/{org}/sre/runs"),
        &params,
        None,
    )
    .map(|v| gotypes::shape(v, &gotypes::SRE_REPORTS))
    .map_err(unavailable)
}
/// The writes name a project of the organization for Agent Access.
fn write(call: Call, method: &str, path: &str, project: &str, body: Value) -> Result {
    call(method, path, &[("projectId", project)], Some(body)).map_err(unavailable)
}
fn investigate(call: Call, org: i64, project: &str, hash: &str) -> Result<String> {
    let id: String = url::form_urlencoded::byte_serialize(project.as_bytes()).collect();
    let path = format!(
        "organizations/{org}/sre/projects/{}/investigate",
        id.replace('+', "%20")
    );
    let body = json!({"issue":hash,"requestID":uuid::Uuid::new_v4().to_string()});
    let run = write(call, "POST", &path, project, body)?;
    Ok(run["id"].as_str().unwrap_or_default().into())
}
fn switch(call: Call, org: i64, project: &str, on: bool) -> Result {
    let path = format!("organizations/{org}/sre/switch");
    write(call, "POST", &path, project, json!({"enabled":on}))
        .map(|v| gotypes::shape(v, &gotypes::SRE_SWITCH))
}
/// The maximum in cents as stored: Cloud rounds it down to what it bills in.
fn limit(call: Call, org: i64, project: &str, dollars: f64) -> Result<i64> {
    // Rounded down: a maximum is never raised. The margin keeps 0.29 from reading as 28.999… cents.
    let cents = (dollars * 100. + 1e-6).floor() as i64;
    let path = format!("organizations/{org}/sre");
    let stored = write(
        call,
        "PUT",
        &path,
        project,
        json!({"monthlyMaxCents":cents}),
    )?;
    Ok(stored["monthlyMaxCents"].as_i64().unwrap_or_default())
}
fn dollars(cents: i64) -> String {
    format!("${:.2}", cents as f64 / 100.)
}
fn is_hash(s: &str) -> bool {
    s.len() == 16 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// `project` is empty when neither the call nor the host names one.
pub(super) fn tool(
    call: Call,
    name: &str,
    a: &Value,
    project: &str,
    no_project: impl Fn() -> Failure,
) -> Option<Result> {
    let page = |key: &str, default: i64| a[key].as_i64().filter(|n| *n != 0).unwrap_or(default);
    let (number, size) = (page("page", 1), page("page_size", 20));
    let hash = a["hash"].as_str().unwrap_or_default();
    let amount = a["dollars"].as_f64().unwrap_or_default();
    let refused = match name {
        "list_ai_sre_reports" if number < 1 => "page must be 1 or greater",
        "list_ai_sre_reports" if !(1..=100).contains(&size) => {
            "page_size must be between 1 and 100"
        }
        "investigate_issue" if !is_hash(hash) => {
            "hash must be an exception group hash: 16 lowercase hex characters"
        }
        "set_ai_sre_monthly_limit" if !(0. ..=100000.).contains(&amount) => {
            "dollars must be between 0 and 100000"
        }
        "get_ai_sre"
        | "list_ai_sre_reports"
        | "investigate_issue"
        | "set_ai_sre_enabled"
        | "set_ai_sre_monthly_limit" => "",
        _ => return None,
    };
    if !refused.is_empty() {
        return Some(Err(usage(refused)));
    }
    if project.is_empty() {
        return Some(Err(no_project()));
    }
    let mut run = || {
        let org = organization(call, project)?;
        match name {
            "get_ai_sre" => status(call, org),
            "list_ai_sre_reports" => reports(call, org, number, size),
            "investigate_issue" => {
                let id = investigate(call, org, project, hash)?;
                Ok(
                    json!({"status":"started","investigationId":id,"message":"Successfully started the Investigation. Its pull request or GitHub issue appears in the AI SRE reports in a few minutes."}),
                )
            }
            "set_ai_sre_enabled" => switch(call, org, project, a["enabled"] == true),
            _ => {
                let cents = limit(call, org, project, amount)?;
                Ok(
                    json!({"monthlyMaxCents":cents,"message":format!("Successfully updated the Monthly Maximum to {}", dollars(cents))}),
                )
            }
        }
    };
    Some(run())
}

#[derive(Subcommand)]
pub enum Action {
    /// Whether AI SRE is on, this month's spend, free bug fixes left, and the repository of each project
    Status,
    /// AI SRE investigations in the organization, newest first
    Reports {
        /// Page number
        #[arg(long, default_value_t = 1, allow_negative_numbers = true)]
        page: i64,
        /// Reports per page (1 to 100)
        #[arg(long, default_value_t = 20, allow_negative_numbers = true)]
        page_size: i64,
    },
    /// Ask AI SRE to investigate an issue of the current project (billed after the free bug fixes)
    Investigate { hash: String },
    /// Turn AI SRE on for the organization (subscribes the add-on with the card on file)
    Enable,
    /// Turn AI SRE off for the organization (pauses it; billing stays set up)
    Disable,
    /// Set the most AI SRE may bill the organization in a month, in US dollars
    Limit { dollars: String },
}
fn issue(hash: &str) -> String {
    hash.trim().to_lowercase()
}
/// Go's ParseFloat, which takes `_` between two digits.
fn amount(text: &str) -> f64 {
    let text = text.strip_prefix('$').unwrap_or(text);
    let digit = |i: Option<usize>| {
        i.and_then(|i| text.as_bytes().get(i))
            .is_some_and(u8::is_ascii_digit)
    };
    if !text
        .match_indices('_')
        .all(|(i, _)| digit(i.checked_sub(1)) && digit(Some(i + 1)))
    {
        return f64::NAN;
    }
    text.replace('_', "").parse().unwrap_or(f64::NAN)
}
impl Action {
    /// What is refused before the session is read.
    pub(super) fn check(&self) -> Result<()> {
        match self {
            Self::Reports { page, page_size } if *page < 1 || !(1..=100).contains(page_size) => {
                Err(usage_hint(
                    "--page must be 1 or more and --page-size 1 to 100",
                    "traceway-write sre reports --page 1 --page-size 20",
                ))
            }
            Self::Investigate { hash } if !is_hash(&issue(hash)) => Err(usage_hint(
                "the issue hash is 16 hex characters, as 'exceptions list' shows it",
                "traceway-write exceptions list",
            )),
            Self::Limit { dollars } if !(0. ..=100000.).contains(&amount(dollars)) => {
                Err(usage_hint(
                    "the monthly maximum is a dollar amount from 0 to 100000",
                    "traceway-write sre limit 50",
                ))
            }
            _ => Ok(()),
        }
    }
    pub(super) fn run(&self, session: &mut Session, args: &Args, project: &str) -> Result {
        if !is_cloud(session.url()) {
            let mut e = bare(
                2,
                "not_available",
                format!(
                    "AI SRE is part of Traceway Cloud ({HOST}), and this profile is {}",
                    session.url()
                ),
            );
            e.hint = format!("traceway-write login --url https://{HOST}");
            return Err(e);
        }
        let call: Call =
            &mut |method, path, params, body| session.method(method, path, params, body);
        let org = organization(call, project)?;
        match self {
            Self::Status => status(call, org),
            Self::Reports { page, page_size } => reports(call, org, *page, *page_size),
            Self::Investigate { hash } => {
                let hash = issue(hash);
                confirm(
                    args,
                    &[
                        format!("About to ask AI SRE to investigate issue {hash} in project {project}."),
                        "It is billed after the organization's free bug fixes; failed investigations are free.".into(),
                    ],
                )?;
                let id = investigate(call, org, project, &hash)?;
                Ok(
                    json!({"status":"started","investigationId":id,"issue":hash,"message":"Successfully started the Investigation"}),
                )
            }
            Self::Enable | Self::Disable => {
                let on = matches!(self, Self::Enable);
                confirm(
                    args,
                    &[if on {
                        format!(
                            "About to turn AI SRE on for organization {org}. The first bug fixes are free, then each is billed through Stripe."
                        )
                    } else {
                        format!(
                            "About to turn AI SRE off for organization {org}. It stops investigating errors and answering in Slack."
                        )
                    }],
                )?;
                switch(call, org, project, on)
            }
            Self::Limit { dollars } => {
                let dollars = amount(dollars);
                confirm(
                    args,
                    &[format!(
                        "About to set AI SRE's monthly maximum to ${dollars:.2} for organization {org}."
                    )],
                )?;
                let cents = limit(call, org, project, dollars)?;
                Ok(
                    json!({"monthlyMaxCents":cents,"message":"Successfully updated the Monthly Maximum"}),
                )
            }
        }
    }
    pub(super) fn print(&self, v: &Value) {
        let text = |v: &Value| v.as_str().unwrap_or_default().to_owned();
        let money = |key: &str| dollars(v[key].as_i64().unwrap_or_default());
        let time = |v: &Value, format: &str| {
            chrono::DateTime::parse_from_rfc3339(v.as_str().unwrap_or_default())
                .map(|t| t.format(format).to_string())
                .unwrap_or_default()
        };
        let rows = |key: &str| v[key].as_array().cloned().unwrap_or_default();
        match self {
            Self::Status => {
                let state = match v["state"].as_str() {
                    _ if v["freeOnly"] == true => {
                        "on for its free bug fixes; `sre enable` keeps it going after them"
                    }
                    Some("on") => "on",
                    Some("off") => "off (paused)",
                    Some("not_enabled") => "not enabled",
                    _ => "",
                };
                println!("AI SRE: {state}");
                let mut month = format!(
                    "{} of {}",
                    money("monthSpentCents"),
                    money("monthlyMaxCents")
                );
                if v["monthResets"].is_string() {
                    month += &format!(", resets {}", time(&v["monthResets"], "%b %-d"));
                }
                println!("This month: {month}");
                println!("Free bug fixes left: {}", v["freeFixesLeft"]);
                println!(
                    "Prices: {} per bug fix, {} per Slack answer; failed or canceled work is free",
                    money("bugFixCents"),
                    money("slackAnswerCents")
                );
                if v["slackChannel"].is_string() {
                    println!("Slack: {}", text(&v["slackChannel"]));
                }
                if !rows("working").is_empty() {
                    println!("Working on:")
                }
                for r in rows("working") {
                    println!(
                        "  {}: {} in {} (issue {}, started {})",
                        text(&r["step"]),
                        text(&r["subject"]),
                        text(&r["projectName"]),
                        text(&r["issue"]),
                        time(&r["started"], "%H:%M")
                    );
                }
                println!("Projects:");
                for p in rows("projects") {
                    let name = text(&p["name"]);
                    match (p["repository"].as_str(), p["pullRequests"] == true) {
                        (None, _) => println!("  {name}: not watched"),
                        (Some(repo), true) => println!("  {name} → {repo} (pull requests)"),
                        (Some(repo), false) => println!("  {name} → {repo} (GitHub issues)"),
                    }
                }
                println!("Manage: {}", text(&v["pageUrl"]));
            }
            Self::Reports { .. } => {
                let mut table = tables::Table::new("STARTED|PROJECT|ISSUE|RESULT|TITLE|LINK");
                for r in rows("runs") {
                    let title = Some(text(&r["title"])).filter(|s| !s.is_empty());
                    table.push(vec![
                        time(&r["created"], "%Y-%m-%d %H:%M"),
                        text(&r["projectName"]),
                        text(&r["issue"]),
                        outcome(&r),
                        title.unwrap_or_else(|| text(&r["subject"])),
                        text(&r["url"]),
                    ]);
                }
                table.print();
                println!("Page {}, {} reports in all", v["page"], v["total"]);
            }
            Self::Investigate { .. } => println!(
                "Successfully started the Investigation {}. Follow it with 'traceway-write sre reports'.",
                text(&v["investigationId"])
            ),
            Self::Enable | Self::Disable => {
                println!("{}", text(&v["message"]));
                if v["url"].is_string() {
                    println!("{}", text(&v["url"]))
                }
            }
            Self::Limit { .. } => println!(
                "Successfully updated the Monthly Maximum to {}.",
                money("monthlyMaxCents")
            ),
        }
    }
}
fn outcome(r: &Value) -> String {
    match (r["status"].as_str(), r["outcome"].as_str()) {
        (Some("queued" | "running"), _) => match r["step"].as_str() {
            Some(step) => step.to_lowercase(),
            None => "working".into(),
        },
        (Some("failed"), _) => "failed, not charged".into(),
        (Some("canceled"), _) => "canceled".into(),
        (_, Some("pull_request")) => "pull request".into(),
        (_, Some("issue")) => "GitHub issue".into(),
        _ => "done".into(),
    }
}
