mod args;
mod documents;
mod gojson;
mod gotime;
mod gotypes;
mod goyaml;
mod issues;
pub mod mcp;
mod operations;
#[path = "../../src/plan.rs"]
mod plan;
mod sdk;
mod session;
mod setup;
mod sre;
mod tables;
use args::*;
use chrono::Utc;
use clap::{CommandFactory, FromArgMatches};
use serde_json::{Value, json};
use session::*;
use std::io::{self, IsTerminal};

const VERSION: &str = "dev";

#[derive(Debug)]
struct Failure {
    code: i32,
    kind: &'static str,
    message: String,
    hint: String,
    fixed: bool,
    detail: String,
    /// What a command that failed in part prints all the same.
    partial: Option<Box<Value>>,
}
type Result<T = Value> = std::result::Result<T, Failure>;
fn fail(code: i32, kind: &'static str, message: impl Into<String>) -> Failure {
    Failure {
        code,
        kind,
        message: message.into(),
        hint: String::new(),
        fixed: false,
        detail: String::new(),
        partial: None,
    }
}
fn bare(code: i32, kind: &'static str, message: impl Into<String>) -> Failure {
    Failure {
        fixed: true,
        ..fail(code, kind, message)
    }
}
fn usage(msg: impl Into<String>) -> Failure {
    fail(2, "usage_error", msg)
}
fn usage_hint(msg: impl Into<String>, hint: impl Into<String>) -> Failure {
    let mut e = bare(2, "usage_error", msg);
    e.hint = hint.into();
    e
}
fn quote(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' | '\\' => {
                out.push('\\');
                out.push(c)
            }
            '\x07' => out.push_str("\\a"),
            '\x08' => out.push_str("\\b"),
            '\x0c' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\x0b' => out.push_str("\\v"),
            c if (c as u32) < 0x20 || c as u32 == 0x7f => {
                out.push_str(&format!("\\x{:02x}", c as u32))
            }
            c if c.is_control() || (!c.is_ascii() && c.is_whitespace()) => {
                out.push_str(&format!("\\u{:04x}", c as u32))
            }
            c => out.push(c),
        }
    }
    out + "\""
}
fn int_arg(value: &str, label: &str) -> Result<i64> {
    value
        .parse::<i64>()
        .ok()
        .filter(|n| *n >= 1)
        .ok_or_else(|| {
            bare(
                2,
                "usage_error",
                format!(
                    "invalid {label} {}: must be a positive integer",
                    quote(value)
                ),
            )
        })
}
fn go_time(s: &str) -> Option<chrono::DateTime<Utc>> {
    if s.contains(['t', 'z', ' ']) {
        return None;
    }
    chrono::DateTime::parse_from_rfc3339(s)
        .ok()
        .map(|t| t.with_timezone(&Utc))
}
fn go_json(s: &str) -> String {
    serde_json::to_string(s)
        .unwrap()
        .replace('<', "\\u003c")
        .replace('>', "\\u003e")
        .replace('&', "\\u0026")
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029")
}
fn io_error(e: impl std::fmt::Display) -> Failure {
    fail(1, "io_error", e.to_string())
}
fn auth_error(msg: impl Into<String>) -> Failure {
    fail(4, "not_authenticated", msg)
}
fn project(session: &Session, args: &Args) -> Result<String> {
    let id = args
        .project
        .as_deref()
        .filter(|id| !id.is_empty())
        .or_else(|| session.state()["current_project_id"].as_str())
        .unwrap_or_default();
    if id.is_empty() {
        return Err(fail(
            2,
            "no_project",
            format!(
                "session: no project selected: profile {:?} has no current project",
                session.name
            ),
        ));
    }
    Ok(id.into())
}
/// One value of a flag that pflag reads as a CSV record: `a,b` is two, `"a,b"` is one.
fn csv(record: &str) -> std::result::Result<Vec<String>, &'static str> {
    if record.is_empty() {
        return Ok(vec![]);
    }
    let text = record.replace("\r\n", "\n");
    let mut rest = text
        .strip_suffix('\r')
        .unwrap_or(&text)
        .trim_start_matches('\n');
    if rest.is_empty() {
        return Err("EOF");
    }
    let mut fields = vec![];
    loop {
        let mut field = String::new();
        if let Some(mut quoted) = rest.strip_prefix('"') {
            loop {
                let (text, next) = quoted
                    .split_once('"')
                    .ok_or("extraneous or missing \" in quoted-field")?;
                field += text;
                quoted = next;
                match quoted.strip_prefix('"') {
                    Some(next) => quoted = next,
                    None => break,
                }
                field.push('"');
            }
            rest = quoted;
        } else {
            let (text, next) = rest.split_at(rest.find([',', '\n']).unwrap_or(rest.len()));
            if text.contains('"') {
                return Err("bare \" in non-quoted field");
            }
            field += text;
            rest = next;
        }
        fields.push(field);
        match rest.strip_prefix(',') {
            Some(next) => rest = next,
            None if rest.is_empty() || rest.starts_with('\n') => return Ok(fields),
            None => return Err("extraneous or missing \" in quoted-field"),
        }
    }
}
fn csv_flag(record: &str) -> std::result::Result<String, &'static str> {
    csv(record).map(|_| record.into())
}
fn csv_values(records: &[String]) -> Vec<String> {
    records
        .iter()
        .flat_map(|r| csv(r).unwrap_or_default())
        .collect()
}
/// decodePostMortem's refusal of a read-back that is not a JSON object.
fn post_mortem(doc: &Value) -> Result<()> {
    let kind = match doc {
        Value::Object(_) | Value::Null => return Ok(()),
        Value::Array(_) => "array",
        Value::String(_) => "string",
        Value::Number(_) => "number",
        Value::Bool(_) => "bool",
    };
    Err(bare(
        1,
        "internal",
        format!("json: cannot unmarshal {kind} into Go value of type client.PostMortem"),
    ))
}
fn select(row: &mut Value, fields: &[&str]) {
    if let Some(obj) = row.as_object_mut() {
        let mut old = std::mem::take(obj);
        for field in fields {
            if let Some((key, value)) = old.shift_remove_entry(*field) {
                obj.insert(key, value);
            }
        }
    }
}
// Go prints a typed command's answer through its client struct, and everything else (raw answers, maps it
// builds) after decoding it into `any`, so with every object's keys sorted.
fn go_shape(cmd: &Cmd, result: Value) -> Value {
    use gotypes::*;
    let t = match cmd {
        Cmd::Version
        | Cmd::Login(_)
        | Cmd::Logout
        | Cmd::Profiles { .. }
        | Cmd::Projects {
            action: Choose::Use { .. },
        } => return result,
        Cmd::Logs { .. } if result.get("status").is_some() => return result,
        Cmd::Projects {
            action: Choose::List,
        } => &PROJECTS,
        Cmd::Exceptions { action } => match action {
            ExceptionCmd::List { .. } => &EXCEPTIONS,
            ExceptionCmd::Show { .. } => &EXCEPTION,
            ExceptionCmd::Occurrence { .. } => &OCCURRENCE_DETAIL,
            _ => return sorted_all(result),
        },
        Cmd::Logs { .. } => &LOGS,
        Cmd::Metrics {
            action: MetricCmd::Query(_),
        } => &METRICS,
        Cmd::Endpoints { action } => match action {
            EndpointCmd::List { .. } => &ENDPOINTS,
            EndpointCmd::Requests { .. } => &REQUESTS,
            EndpointCmd::Chart { .. } => &CHART,
            EndpointCmd::Slow { .. } => &SLOW,
            EndpointCmd::Show { .. } => &ENDPOINT_DETAIL,
            _ => return sorted_all(result),
        },
        Cmd::Sessions { action } => match action {
            SessionCmd::List(_) => &SESSIONS,
            SessionCmd::Show { .. } => &SESSION_DETAIL,
        },
        Cmd::Tasks { .. } => &TASK_DETAIL,
        Cmd::AiTraces { .. } => &AI_DETAIL,
        Cmd::Traces { .. } => &TRACE,
        Cmd::Setup { .. } => &SETUP,
        Cmd::Sre {
            action: sre::Action::Status,
        } => &SRE_STATUS,
        Cmd::Sre {
            action: sre::Action::Reports { .. },
        } => &SRE_REPORTS,
        Cmd::Sre {
            action: sre::Action::Enable | sre::Action::Disable,
        } => &SRE_SWITCH,
        _ => return sorted_all(result),
    };
    shape(result, t)
}
fn confirm(args: &Args, summary: &[String]) -> Result<()> {
    use std::io::{BufRead, Write};
    let assume = std::env::var("TRACEWAY_ASSUME_YES").unwrap_or_default();
    if args.yes || matches!(assume.trim().to_lowercase().as_str(), "1" | "true" | "yes") {
        return Ok(());
    }
    if !io::stdin().is_terminal() {
        return Err(usage_hint(
            "refusing to perform mutation without confirmation",
            "pass --yes or set TRACEWAY_ASSUME_YES=1",
        ));
    }
    let mut out = io::stdout().lock();
    for line in summary {
        let _ = writeln!(out, "{line}");
    }
    let _ = write!(out, "Continue? [y/N] ");
    let _ = out.flush();
    let mut answer = vec![];
    io::stdin()
        .lock()
        .read_until(b'\n', &mut answer)
        .map_err(|e| {
            usage_hint(
                format!("failed to read confirmation: {e}"),
                "pass --yes to skip the prompt",
            )
        })?;
    if !matches!(
        String::from_utf8_lossy(&answer)
            .trim()
            .to_lowercase()
            .as_str(),
        "y" | "yes"
    ) {
        return Err(bare(2, "usage_error", "confirmation declined"));
    }
    Ok(())
}
fn canonical_uuid(id: &str) -> Option<String> {
    let raw = match id.len() {
        38 if id.starts_with('{') && id.ends_with('}') => id.get(1..37)?,
        45 if id.get(..9)?.eq_ignore_ascii_case("urn:uuid:") => id.get(9..)?,
        _ => id,
    };
    let hex = match raw.len() {
        36 if [8, 13, 18, 23].iter().all(|&i| raw.as_bytes()[i] == b'-') => raw.replace('-', ""),
        32 => raw.to_owned(),
        _ => return None,
    };
    if hex.len() != 32 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    let h = hex.to_ascii_lowercase();
    Some(format!(
        "{}-{}-{}-{}-{}",
        &h[..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..]
    ))
}
fn session_start(id: &str, list: impl FnOnce(Value) -> Result) -> Result<Option<Value>> {
    let id = canonical_uuid(id).unwrap_or_else(|| id.to_owned());
    let now = Utc::now();
    let window = |t: chrono::DateTime<Utc>| t.to_rfc3339_opts(chrono::SecondsFormat::AutoSi, true);
    let page = list(json!({
        "fromDate": window(now - chrono::Duration::days(30)),
        "toDate": window(now),
        "pagination": {"page": 1, "pageSize": 10},
        "search": id,
    }))?;
    Ok(page["data"]
        .as_array()
        .into_iter()
        .flatten()
        .find(|s| {
            s["id"]
                .as_str()
                .is_some_and(|s| s.eq_ignore_ascii_case(&id))
        })
        .map(|s| s["startedAt"].clone()))
}
fn show(
    binary: &str,
    session: &mut Session,
    project: &[(&str, &str)],
    resource: &str,
    key: &str,
    time: &Option<String>,
) -> Result {
    let mut body = json!({});
    if key.is_empty() || key.contains(['/', '?', '#']) || matches!(key, "." | "..") {
        return Err(usage("invalid id"));
    }
    if let Some(t) = time {
        chrono::DateTime::parse_from_rfc3339(t).map_err(|_| usage("use an RFC 3339 timestamp"))?;
        body[if resource == "sessions" {
            "startedAt"
        } else {
            "recordedAt"
        }] = json!(t);
    } else if resource != "sessions" {
        return Err(usage("--recorded-at is required"));
    } else {
        let list = |body| session.request("sessions", project, Some(body));
        let Some(start) = session_start(key, list)? else {
            let mut e = bare(
                5,
                "not_found",
                "no session with this id started in the last 30 days",
            );
            e.hint = format!(
                "pass --started-at for an older session, or check the project ({binary} sessions list --since 7d)"
            );
            return Err(e);
        };
        body["startedAt"] = start;
    }
    let mut result = session.request(&format!("{resource}/{key}"), project, Some(body))?;
    if resource == "ai-traces" {
        ai_detail(&mut result);
    }
    Ok(result)
}
fn execute<const WRITE: bool>(args: &Args) -> Result {
    let name = if WRITE { "traceway-write" } else { "traceway" };
    if let Cmd::Setup { action } = &args.cmd {
        return action.run();
    }
    if let Cmd::Dashboards {
        action: documents::Dashboards::Validate { file },
    } = &args.cmd
    {
        documents::validate(file, "create")?;
        return Ok(json!({"valid":true}));
    }
    if let Cmd::Operation(op) = &args.cmd {
        return op.run::<WRITE>(args);
    }
    if matches!(args.cmd, Cmd::Version) {
        return Ok(json!({"version": VERSION}));
    }
    match &args.cmd {
        Cmd::Sre { action } => action.check()?,
        Cmd::OrganizationMembers {
            action: MembersCmd::List { organization },
        } if organization
            .as_deref()
            .and_then(|s| s.parse::<i64>().ok())
            .is_none_or(|n| n <= 0) =>
        {
            return Err(usage("organizationId must be a positive integer"));
        }
        Cmd::Tokens {
            action:
                TokenCmd::Create {
                    name,
                    expires_in_days,
                },
        } => {
            let days = expires_in_days.unwrap_or_default();
            let name = name.trim();
            if expires_in_days.is_some() && days < 1 {
                return Err(usage("--expires-in-days must be between 1 and 3650"));
            }
            if name.is_empty() {
                return Err(usage("a token name is required"));
            }
            if name.chars().count() > 100 {
                return Err(usage("the token name must be 100 characters or fewer"));
            }
            if days > 3650 {
                return Err(usage(
                    "the expiry must be between 1 and 3650 days, or 0 for none",
                ));
            }
        }
        Cmd::PostMortems {
            action: documents::PostMortems::Create(fields),
        } if fields.title.as_deref().unwrap_or_default().is_empty() => {
            return Err(usage_hint(
                "--title is required",
                format!("{name} post-mortems create --title <title> --content-file notes.md"),
            ));
        }
        Cmd::Pages {
            action: PageCmd::Show { id } | PageCmd::Ack { id } | PageCmd::Resolve { id, .. },
        } => {
            int_arg(id, "page id")?;
        }
        Cmd::Dashboards {
            action: documents::Dashboards::Export { id } | documents::Dashboards::Embed { id, .. },
        } => {
            int_arg(id, "dashboard id")?;
        }
        Cmd::PostMortems {
            action: documents::PostMortems::Show { id } | documents::PostMortems::Update { id, .. },
        } => {
            int_arg(id, "post-mortem id")?;
        }
        Cmd::Opamp {
            action:
                sdk::Command::Rules {
                    action: sdk::Rules::Delete { id },
                },
        } => {
            int_arg(id, "rule id")?;
        }
        Cmd::Opamp {
            action:
                sdk::Command::Rules {
                    action: sdk::Rules::Reorder { ids },
                },
        } => {
            for id in ids {
                int_arg(id, "rule id")?;
            }
        }
        _ => {}
    }
    let only_state = matches!(
        args.cmd,
        Cmd::Projects {
            action: Choose::Use { .. }
        }
    );
    let mut session = Session::open(WRITE, args.profile.as_deref(), !only_state)?;
    match &args.cmd {
        Cmd::Projects {
            action: Choose::Use { .. },
        } => session.readable(true)?,
        Cmd::Login(_) | Cmd::Logout | Cmd::Profiles { .. } | Cmd::Projects { .. } => {
            session.readable(false)?
        }
        _ => session.loaded()?,
    }
    match &args.cmd {
        Cmd::Version => unreachable!(),
        Cmd::Traces {
            action: ShowCmd::Show { id, recorded_at },
        } => show(
            name,
            &mut session,
            &[],
            "distributed-traces",
            id,
            recorded_at,
        ),
        Cmd::Login(login) => session.login(login, WRITE),
        Cmd::Logout => session.logout(),
        Cmd::Profiles { action } => session.profiles(action),
        Cmd::Projects {
            action: Choose::Use { id },
        } => session.use_project(id),
        Cmd::OrganizationMembers {
            action: MembersCmd::List { organization },
        } => {
            session.require_profile()?;
            let id = project(&session, args).unwrap_or_default();
            let org = organization.as_deref().unwrap_or_default();
            session.request(
                &format!("organizations/{org}/members"),
                &[("projectId", &id)],
                None,
            )
        }
        Cmd::Projects {
            action: Choose::List,
        } => {
            session.require()?;
            let mut rows = session.request("projects", &[], None)?;
            for row in rows
                .as_array_mut()
                .ok_or_else(|| fail(7, "server_error", "Invalid project list"))?
            {
                select(row, &["id", "name", "role", "organizationId"]);
            }
            Ok(rows)
        }
        cmd => {
            session.require_profile()?;
            let id = project(&session, args)?;
            let project = [("projectId", id.as_str())];
            match cmd {
                Cmd::Pages { action } => match action {
                    PageCmd::List { status, pagination } => session.request(
                        "pages",
                        &project,
                        Some(json!({"status":status,"pagination":pagination.body()?})),
                    ),
                    PageCmd::Show { id } => {
                        let id = int_arg(id, "page id")?;
                        session.request(&format!("pages/{id}"), &project, None)
                    }
                    PageCmd::Ack { id } if WRITE => {
                        let id = int_arg(id, "page id")?;
                        confirm(
                            args,
                            &[format!(
                                "About to acknowledge page {id}. Escalation stops for everyone."
                            )],
                        )?;
                        session.request(
                            &format!("pages/{id}/acknowledge"),
                            &project,
                            Some(json!({})),
                        )?;
                        Ok(
                            json!({"action":"acknowledge","id":id,"message":format!("Acknowledged page {id}.")}),
                        )
                    }
                    PageCmd::Resolve { id, archive_issue } if WRITE => {
                        let id = int_arg(id, "page id")?;
                        let summary = if *archive_issue {
                            format!(
                                "About to resolve page {id} and archive the issue it was opened for."
                            )
                        } else {
                            format!("About to resolve page {id}.")
                        };
                        confirm(args, &[summary])?;
                        session.request(
                            &format!("pages/{id}/resolve"),
                            &project,
                            Some(json!({"archiveIssue":archive_issue})),
                        )?;
                        Ok(
                            json!({"action":"resolve","id":id,"archivedIssue":archive_issue,"message":format!("Resolved page {id}.")}),
                        )
                    }
                    _ => Err(usage("This command needs traceway-write")),
                },
                Cmd::Sre { action } if WRITE => action.run(&mut session, args, &id),
                Cmd::Opamp { action } => action.run::<WRITE>(&mut session, args, &id),
                Cmd::Dashboards { action } => action.run::<WRITE>(&mut session, args, &id),
                Cmd::PostMortems { action } => action.run::<WRITE>(&mut session, args, &id),
                Cmd::Tokens {
                    action: TokenCmd::List,
                } if WRITE => session.request("personal-access-tokens", &[], None),
                Cmd::Tokens {
                    action:
                        TokenCmd::Create {
                            name: raw_name,
                            expires_in_days,
                        },
                } if WRITE => {
                    let name = raw_name.trim();
                    let mut body = json!({"name":name,"scope":"read"});
                    let validity = match expires_in_days {
                        Some(days) if *days > 0 => {
                            body["expiresInDays"] = json!(days);
                            format!("It expires in {days} days")
                        }
                        _ => "It never expires".to_string(),
                    };
                    confirm(
                        args,
                        &[format!(
                            "About to create the read-only personal access token {} for your account. {validity}; only the dashboard can revoke it.",
                            quote(raw_name)
                        )],
                    )?;
                    session.request("personal-access-tokens", &project, Some(body))
                }
                Cmd::Exceptions { action } => {
                    issues::run::<WRITE>(args, &mut session, &project, action)
                }
                Cmd::Logs {
                    action: LogCmd::Query(q),
                } => {
                    if let Some(form) = q.logql()? {
                        let encoded: String =
                            url::form_urlencoded::byte_serialize(id.as_bytes()).collect();
                        return session.request(
                            &format!("loki/{encoded}/loki/api/v1/query_range"),
                            &[],
                            Some(form),
                        );
                    }
                    let mut page = session.request("logs", &project, Some(q.body()?))?;
                    log_page(&mut page);
                    Ok(page)
                }
                Cmd::Metrics {
                    action: MetricCmd::Query(q),
                } => session.request("metrics/query", &project, Some(q.body()?)),
                Cmd::Metrics {
                    action: MetricCmd::Discover { range, name, key },
                } => {
                    if name.is_some() != key.is_some() {
                        return Err(usage("pass both --name and --key to discover tag values"));
                    }
                    let (from, to) = range.resolve()?;
                    let mut params = vec![project[0], ("from", &from), ("to", &to)];
                    let mut path = "metrics/discover";
                    if let (Some(n), Some(k)) = (name, key) {
                        params.extend([("name", n.as_str()), ("key", k.as_str())]);
                        path = "metrics/discover/tags"
                    }
                    session.request(path, &params, None)
                }
                Cmd::Sessions {
                    action: SessionCmd::Show { id, started_at },
                } => show(name, &mut session, &project, "sessions", id, started_at),
                Cmd::Sessions {
                    action: SessionCmd::List(rows),
                } => session.request("sessions", &project, Some(rows.body(true)?)),
                Cmd::Tasks {
                    action: ShowCmd::Show { id, recorded_at },
                } => show(name, &mut session, &project, "tasks", id, recorded_at),
                Cmd::AiTraces {
                    action: ShowCmd::Show { id, recorded_at },
                } => show(name, &mut session, &project, "ai-traces", id, recorded_at),
                Cmd::Endpoints {
                    action: EndpointCmd::Show { id, recorded_at },
                } => show(name, &mut session, &project, "endpoints", id, recorded_at),
                Cmd::Endpoints {
                    action: EndpointCmd::Requests { endpoint, rows },
                } => session.request(
                    "endpoints/endpoint",
                    &[project[0], ("endpoint", endpoint)],
                    Some(rows.body(false)?),
                ),
                Cmd::Endpoints {
                    action:
                        EndpointCmd::Chart {
                            range,
                            metric_type,
                            interval_minutes,
                        },
                } => {
                    if !matches!(metric_type.as_str(), "total_time" | "p50" | "p95" | "p99")
                        || *interval_minutes < 0
                    {
                        return Err(usage("invalid chart metric or interval"));
                    }
                    let (from, to) = range.resolve()?;
                    session.request("endpoints/chart",&project,Some(json!({"fromDate":from,"toDate":to,"metricType":metric_type,"intervalMinutes":interval_minutes})))
                }
                Cmd::Endpoints {
                    action: EndpointCmd::Slow { endpoint },
                } => session.request(
                    "endpoints/slow",
                    &[project[0], ("endpoint", endpoint)],
                    None,
                ),
                Cmd::Endpoints {
                    action:
                        EndpointCmd::List {
                            range,
                            page,
                            page_size,
                            search,
                            order_by,
                            sort_direction,
                        },
                } => {
                    if *page == 0
                        || !(1..=100).contains(page_size)
                        || !matches!(order_by.as_str(), "impact" | "count" | "lastSeen" | "p95")
                        || !matches!(sort_direction.as_str(), "asc" | "desc")
                    {
                        return Err(usage("invalid pagination or sort option"));
                    }
                    let (from, to) = range.resolve()?;
                    let mut data=session.request("endpoints/grouped",&project,Some(json!({"fromDate":from,"toDate":to,"orderBy":order_by,"search":search,"sortDirection":sort_direction,"pagination":{"page":page,"pageSize":page_size}})))?;
                    endpoint_page(&mut data);
                    Ok(data)
                }
                Cmd::Endpoints {
                    action:
                        EndpointCmd::MarkSlow {
                            endpoint,
                            offset_ms,
                            reason,
                        },
                } if WRITE => {
                    confirm(
                        args,
                        &[if *offset_ms == 0 {
                            format!(
                                "About to remove the expected-slow mark from {}.",
                                quote(endpoint)
                            )
                        } else {
                            format!(
                                "About to set the accepted latency of {} to {offset_ms}ms.",
                                quote(endpoint)
                            )
                        }],
                    )?;
                    session.request(
                        "endpoints/slow",
                        &project,
                        Some(json!({"endpoint":endpoint,"offsetMs":offset_ms,"reason":reason})),
                    )?;
                    let message = if *offset_ms == 0 {
                        format!("Removed the expected-slow mark from {endpoint}.")
                    } else {
                        format!("Set the accepted latency of {endpoint} to {offset_ms}ms.")
                    };
                    Ok(
                        json!({"action":"mark-slow","endpoint":endpoint,"message":message,"offsetMs":offset_ms}),
                    )
                }
                _ => Err(usage("Unknown command")),
            }
        }
    }
}

fn render<const WRITE: bool>(mut result: Value, args: &Args) {
    if let Some(s) = result.as_str() {
        println!("{s}");
        return;
    }
    let mode = args
        .output
        .as_deref()
        .unwrap_or(if io::stdout().is_terminal() {
            "table"
        } else {
            "json"
        });
    if result.is_object() || result.is_array() {
        result = go_shape(&args.cmd, result);
    }
    let fields = args
        .fields
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>();
    if mode != "table" && !fields.is_empty() {
        let rows = if result.is_array() {
            Some(&mut result)
        } else {
            result.get_mut("data")
        };
        if let Some(rows) = rows.and_then(Value::as_array_mut) {
            for row in rows {
                select(row, &fields)
            }
        } else {
            select(&mut result, &fields);
        }
        result = gotypes::sorted_all(result);
    }
    match mode {
        "yaml" => print!("{}", goyaml::to_string(&gotypes::yaml_sorted(result))),
        "table" if result["data"]["resultType"] == "streams" => {
            let mut lines = vec![];
            for group in result["data"]["result"].as_array().into_iter().flatten() {
                let service = group["stream"]["service_name"].as_str().unwrap_or_default();
                for entry in group["values"].as_array().into_iter().flatten() {
                    let Some(ns) = entry[0].as_str().and_then(|s| s.parse::<i64>().ok()) else {
                        continue;
                    };
                    let level = entry[2]["structuredMetadata"]["detected_level"]
                        .as_str()
                        .unwrap_or_default();
                    lines.push((ns, level, service, entry[1].as_str().unwrap_or_default()));
                }
            }
            lines.sort_by_key(|row| row.0);
            if let Cmd::Logs {
                action: LogCmd::Query(q),
            } = &args.cmd
                && q.newest_first()
            {
                lines.reverse()
            }
            println!("TIMESTAMP\tLEVEL\tSERVICE\tLINE");
            for (ns, level, service, text) in lines {
                let ts = chrono::DateTime::from_timestamp_nanos(ns).format("%Y-%m-%d %H:%M:%S%.3f");
                println!("{ts}\t{level}\t{service}\t{text}");
            }
        }
        "table" => tables::print::<WRITE>(&args.cmd, &result),
        _ => println!("{result}"),
    }
}
fn read_only(action: &'static str) -> clap::Command {
    clap::Command::new(action)
        .hide(true)
        .disable_help_flag(true)
        .arg(
            clap::Arg::new("write_only")
                .default_value("")
                .num_args(0..)
                .trailing_var_arg(true)
                .allow_hyphen_values(true),
        )
}
fn quit(e: Failure, output: Option<&str>) -> ! {
    if e.kind == "silent" {
        if std::env::var("TRACEWAY_DEBUG").as_deref() == Ok("1") {
            eprintln!("debug: {}", e.message)
        }
        std::process::exit(e.code)
    }
    if output.map_or_else(|| io::stdout().is_terminal(), |mode| mode == "table") {
        eprintln!("Error: {}", e.message);
        if !e.hint.is_empty() {
            eprintln!("  Hint: {}", e.hint)
        }
        std::process::exit(e.code)
    }
    let hint = if e.hint.is_empty() {
        String::new()
    } else {
        format!(",\"hint\":{}", go_json(&e.hint))
    };
    eprintln!(
        "{{\"error\":{},\"message\":{}{hint},\"exit_code\":{}}}",
        go_json(e.kind),
        go_json(&e.message),
        e.code
    );
    std::process::exit(e.code)
}
pub fn run<const WRITE: bool>() {
    let name = if WRITE { "traceway-write" } else { "traceway" };
    let cloud = WRITE && session::on_cloud();
    let mut cmd = operations::register(Args::command().name(name).bin_name(name), WRITE)
        .mut_subcommand("sre", |sub| sub.hide(!cloud));
    if !WRITE {
        cmd = cmd.mut_subcommand("sre", |_| read_only("sre"));
        for (resource, actions) in [
            ("pages", ["ack", "resolve"].as_slice()),
            ("post-mortems", &["create", "update"]),
            ("exceptions", &["archive", "unarchive"]),
            ("endpoints", &["mark-slow"]),
        ] {
            cmd = cmd.mut_subcommand(resource, |mut sub| {
                for &action in actions {
                    sub = sub.mut_subcommand(action, |_| read_only(action))
                }
                sub
            })
        }
        cmd = cmd
            .mut_subcommand("opamp", |cmd| {
                cmd.mut_subcommand("rules", |mut sub| {
                    for action in ["create", "update", "reorder", "delete"] {
                        sub = sub.mut_subcommand(action, |_| read_only(action))
                    }
                    sub
                })
            })
            .mut_subcommand("dashboards", |sub| {
                sub.mut_subcommand("embed", |c| c.hide(true))
                    .mut_subcommand("import", |c| c.hide(true))
            })
            .mut_subcommand("tokens", |sub| sub.hide(true));
    }
    let mut argv: Vec<_> = std::env::args_os().collect();
    if argv.get(1).is_some_and(|s| s == "-v") {
        argv[1] = "--version".into()
    }
    let matches = cmd
        .try_get_matches_from(argv)
        .unwrap_or_else(|e| match e.kind() {
            clap::error::ErrorKind::DisplayVersion => {
                println!("{name} version dev");
                std::process::exit(0)
            }
            clap::error::ErrorKind::DisplayHelp => e.exit(),
            _ => {
                if std::env::var("TRACEWAY_DEBUG").as_deref() == Ok("1") {
                    eprintln!("debug: {e}")
                }
                std::process::exit(2)
            }
        });
    let mut m = &matches;
    let mut path = vec![];
    while let Some((action, next)) = m.subcommand() {
        path.push(action);
        m = next;
    }
    let path = path.join(" ");
    if !WRITE && path == "sre" {
        std::process::exit(2)
    }
    if !WRITE && m.ids().any(|id| id == "write_only") {
        let mut e = fail(
            2,
            "write_required",
            format!("'{path}' changes data, and this traceway CLI is read-only"),
        );
        e.hint="install the separate traceway-write CLI (install.sh --write), log in with it, and ask an organization admin to turn on Settings > Agent Access".into();
        quit(e, matches.get_one::<String>("output").map(String::as_str))
    }
    let args = Args::from_arg_matches(&matches).unwrap_or_else(|e| e.exit());
    if matches!(args.cmd, Cmd::Mcp) {
        if let Err(e) = mcp::stdio::run(WRITE, &args) {
            eprintln!("{}", e.message);
            std::process::exit(e.code)
        }
        return;
    }
    match execute::<WRITE>(&args) {
        Ok(value) => render::<WRITE>(value, &args),
        Err(mut e) => {
            if let Some(value) = e.partial.take() {
                render::<WRITE>(*value, &args)
            }
            if e.kind == "token_expired" && e.hint.is_empty() {
                e.hint = match &args.profile {
                    Some(profile) if !profile.is_empty() => {
                        format!("{name} login --profile {profile}")
                    }
                    _ => format!("{name} login"),
                }
            } else if e.hint.is_empty() && !e.fixed {
                e.hint = match e.kind {
                    "not_authenticated" => format!("{name} login"),
                    "no_project" => format!("{name} projects use <project-id> (or pass --project)"),
                    _ => format!("{name} {path} --help"),
                }
            }
            quit(e, args.output.as_deref())
        }
    }
}

fn log_page(page: &mut Value) {
    if let Some(rows) = page["data"].as_array_mut() {
        for row in rows {
            select(
                row,
                &[
                    "id",
                    "timestamp",
                    "severityText",
                    "severityNumber",
                    "serviceName",
                    "body",
                    "traceId",
                    "spanId",
                    "resourceAttributes",
                    "scopeName",
                    "logAttributes",
                ],
            );
            if let Some(obj) = row.as_object_mut() {
                obj.retain(|k, v| {
                    matches!(k.as_str(), "serviceName" | "body" | "severityText")
                        || !(v.is_null() || v == "" || v.as_object().is_some_and(|o| o.is_empty()))
                });
            }
        }
    }
}

fn endpoint_page(data: &mut Value) {
    if let Some(rows) = data["data"].as_array_mut() {
        for row in rows {
            select(
                row,
                &[
                    "endpoint",
                    "count",
                    "p50Duration",
                    "p95Duration",
                    "p99Duration",
                    "avgDuration",
                    "lastSeen",
                    "impact",
                    "impactReason",
                ],
            )
        }
    }
}

fn ai_detail(out: &mut Value) {
    if let Some(map) = out.as_object_mut() {
        map.entry("spans").or_insert(Value::Null);
    }
}
