use super::*;
use clap::{Arg, ArgMatches, Command, Subcommand};
use std::io::Read;

#[derive(Clone, Copy, PartialEq)]
enum Scope {
    Project,
    Organization,
    User,
}

#[derive(Clone)]
struct Operation {
    resource: &'static str,
    action: &'static str,
    method: &'static str,
    scope: Scope,
    path: String,
    body: bool,
    write: bool,
}

fn operations() -> Vec<Operation> {
    use Scope::*;
    let mut ops = vec![];
    let mut add = |resource, action, scope, method, path: String, body, write| {
        ops.push(Operation {
            resource,
            action,
            scope,
            method,
            path,
            body,
            write,
        });
    };
    for (resource, scope, base) in [
        ("monitors", Project, "synthetics/checks"),
        ("alerts", Project, "notification-rules"),
        ("channels", Project, "notification-channels"),
        ("teams", Organization, "teams"),
        ("schedules", Organization, "schedules"),
        ("escalation-policies", Organization, "escalation-policies"),
        ("contact-methods", User, "contact-methods"),
        ("status-pages", Organization, "status-pages"),
        ("slos", Project, "slos"),
    ] {
        add(resource, "list", scope, "GET", base.into(), false, false);
        add(resource, "create", scope, "POST", base.into(), true, true);
        add(
            resource,
            "update",
            scope,
            "PUT",
            format!("{base}/:id"),
            true,
            true,
        );
        add(
            resource,
            "delete",
            scope,
            "DELETE",
            format!("{base}/:id"),
            false,
            true,
        );
        if matches!(resource, "schedules" | "monitors" | "slos") {
            add(
                resource,
                "show",
                scope,
                "GET",
                format!("{base}/:id"),
                false,
                false,
            );
        }
        if matches!(resource, "channels" | "contact-methods") {
            add(
                resource,
                "test",
                scope,
                "POST",
                format!("{base}/:id/test"),
                false,
                true,
            );
        }
    }
    for (resource, action, scope, method, path, body, write) in [
        (
            "monitors",
            "run",
            Project,
            "POST",
            "synthetics/checks/:id/run",
            false,
            true,
        ),
        (
            "alerts",
            "enable",
            Project,
            "POST",
            "notification-rules/:id/toggle",
            false,
            true,
        ),
        (
            "alerts",
            "disable",
            Project,
            "POST",
            "notification-rules/:id/toggle",
            false,
            true,
        ),
        (
            "alerts",
            "snooze",
            Project,
            "POST",
            "notification-rules/:id/snooze",
            false,
            true,
        ),
        (
            "teams",
            "set-members",
            Organization,
            "PUT",
            "teams/:id/members",
            true,
            true,
        ),
        (
            "teams",
            "set-projects",
            Organization,
            "PUT",
            "teams/:id/projects",
            true,
            true,
        ),
        (
            "schedules",
            "timeline",
            Organization,
            "GET",
            "schedules/:id/timeline",
            false,
            false,
        ),
        (
            "schedules",
            "create-override",
            Organization,
            "POST",
            "schedules/:id/overrides",
            true,
            true,
        ),
        (
            "schedules",
            "delete-override",
            Organization,
            "DELETE",
            "schedules/:id/overrides/:child",
            false,
            true,
        ),
        (
            "contact-methods",
            "verify",
            User,
            "POST",
            "contact-methods/:id/verify",
            true,
            true,
        ),
        (
            "contact-methods",
            "resend-code",
            User,
            "POST",
            "contact-methods/:id/resend-code",
            false,
            true,
        ),
        (
            "notification-chains",
            "show",
            User,
            "GET",
            "user-notification-rules",
            false,
            false,
        ),
        (
            "notification-chains",
            "replace",
            User,
            "PUT",
            "user-notification-rules",
            true,
            true,
        ),
        (
            "notification-history",
            "list",
            Project,
            "POST",
            "notification-history",
            true,
            false,
        ),
        (
            "oncall",
            "now",
            Organization,
            "GET",
            "oncall/now",
            false,
            false,
        ),
        (
            "oncall",
            "current",
            Project,
            "GET",
            "oncall/current",
            false,
            false,
        ),
        (
            "slos",
            "series",
            Project,
            "POST",
            "slos/:id/series",
            true,
            false,
        ),
        (
            "slos",
            "preview",
            Project,
            "POST",
            "slos/preview",
            true,
            false,
        ),
    ] {
        add(resource, action, scope, method, path.into(), body, write);
    }
    ops
}

pub struct Invocation {
    resource: String,
    action: String,
    matches: ArgMatches,
}

fn flag(name: &'static str) -> Arg {
    Arg::new(name).long(name)
}
fn timeline(cmd: Command) -> Command {
    cmd.arg(flag("from")).arg(flag("to"))
}

pub fn register(mut root: Command, write: bool) -> Command {
    let ops = operations();
    let resources = ops
        .iter()
        .map(|o| o.resource)
        .collect::<std::collections::BTreeSet<_>>();
    for resource in resources {
        let mut group = Command::new(resource).subcommand_required(true);
        for op in ops.iter().filter(|o| o.resource == resource) {
            if !write && op.write {
                group = group.subcommand(super::read_only(op.action));
                continue;
            }
            let mut action = Command::new(op.action);
            if op.path.contains(":id") {
                action = action.arg(Arg::new("id").required(true));
            }
            if op.path.contains(":child") {
                action = action.arg(Arg::new("child").required(true));
            }
            if op.scope == Scope::Organization {
                action = action.arg(flag("organization"));
            }
            if op.body {
                action = action.arg(
                    flag("file")
                        .help("JSON request file or - for stdin")
                        .required(true),
                );
            }
            if op.action == "timeline" {
                action = timeline(action);
            }
            if op.action == "snooze" {
                action = action.arg(
                    flag("minutes")
                        .default_value("60")
                        .allow_negative_numbers(true)
                        .value_parser(clap::value_parser!(i64)),
                );
            }
            group = group.subcommand(action);
        }
        if ops.iter().any(|o| o.resource == resource && o.body) {
            group = group.subcommand(timeline(
                Command::new("validate")
                    .about("Check request structure offline")
                    .arg(Arg::new("action").required(true))
                    .arg(Arg::new("rest").num_args(0..))
                    .arg(flag("file").required(true))
                    .arg(flag("organization")),
            ));
        }
        root = root.subcommand(group);
    }
    root
}

impl Subcommand for Invocation {
    // The binary selects its edition after deriving the shared command tree.
    fn augment_subcommands(cmd: Command) -> Command {
        cmd
    }
    fn augment_subcommands_for_update(cmd: Command) -> Command {
        cmd
    }
    fn has_subcommand(name: &str) -> bool {
        operations().iter().any(|o| o.resource == name)
    }
}
impl FromArgMatches for Invocation {
    fn from_arg_matches(m: &ArgMatches) -> std::result::Result<Self, clap::Error> {
        let missing =
            || clap::Error::raw(clap::error::ErrorKind::MissingSubcommand, "missing command");
        let (resource, group) = m.subcommand().ok_or_else(missing)?;
        let (action, matches) = group.subcommand().ok_or_else(missing)?;
        Ok(Self {
            resource: resource.into(),
            action: action.into(),
            matches: matches.clone(),
        })
    }
    fn update_from_arg_matches(&mut self, m: &ArgMatches) -> std::result::Result<(), clap::Error> {
        *self = Self::from_arg_matches(m)?;
        Ok(())
    }
}

pub fn read_file(path: &str) -> Result<String> {
    let mut data = vec![];
    if path == "-" {
        io::stdin().read_to_end(&mut data).map_err(io_error)?;
    } else {
        let mut file = std::fs::File::open(path).map_err(|e| usage(go_io("open", path, &e)))?;
        file.read_to_end(&mut data)
            .map_err(|e| usage(go_io("read", path, &e)))?;
    }
    Ok(String::from_utf8_lossy(&data).into_owned())
}
fn go_io(op: &str, path: &str, e: &io::Error) -> String {
    let reason = match e.raw_os_error() {
        Some(2) => "no such file or directory".into(),
        Some(13) => "permission denied".into(),
        Some(21) => "is a directory".into(),
        Some(20) => "not a directory".into(),
        _ => e.to_string(),
    };
    format!("{op} {path}: {reason}")
}
pub fn document(path: &str) -> Result {
    gojson::document(read_file(path)?.as_bytes()).map_err(usage)
}
fn contains(words: &str, key: &str) -> bool {
    words.split_whitespace().any(|word| word == key)
}
fn alerting(op: &Operation) -> bool {
    !matches!(
        (op.resource, op.action),
        ("monitors", "list" | "show" | "run") | ("alerts", "enable" | "disable" | "snooze")
    )
}
fn label(op: &Operation) -> &'static str {
    match (op.resource, op.action) {
        ("monitors", _) if !alerting(op) => "monitor id",
        ("alerts", _) if !alerting(op) => "rule id",
        _ => "id",
    }
}
fn ordered(a: &Value, b: &Value) -> bool {
    match (
        go_time(a.as_str().unwrap_or_default()),
        go_time(b.as_str().unwrap_or_default()),
    ) {
        (Some(a), Some(b)) => a < b,
        _ => false,
    }
}
fn int(v: &Value) -> Option<i64> {
    if v.is_null() { Some(0) } else { v.as_i64() }
}
fn ints(v: &Value) -> Option<Vec<i64>> {
    v.as_array()?.iter().map(int).collect()
}
fn validate_request(
    op: &Operation,
    org: &str,
    id: i64,
    child: i64,
    from: &str,
    to: &str,
    body: Option<&Value>,
) -> std::result::Result<(), String> {
    if op.scope == Scope::Organization && !org.parse::<i64>().is_ok_and(|n| n >= 1) {
        return Err("organizationId must be a positive integer".into());
    }
    if op.path.contains(":id") && id < 1 {
        return Err("id must be a positive integer".into());
    }
    if op.path.contains(":child") && child < 1 {
        return Err("childId must be a positive integer".into());
    }
    if op.action == "timeline" {
        let fine = match (go_time(from), go_time(to)) {
            (Some(a), Some(b)) => a < b && b - a <= chrono::Duration::days(62),
            _ => false,
        };
        if !fine {
            return Err(
                "timeline requires RFC3339 from/to, ordered and at most 62 days apart".into(),
            );
        }
    }
    if op.body {
        return validate_body(op.resource, op.action, body);
    }
    if body.is_some() {
        return Err("this operation does not accept a body".into());
    }
    Ok(())
}
fn validate_body(
    resource: &str,
    action: &str,
    body: Option<&Value>,
) -> std::result::Result<(), String> {
    let Some(Value::Object(obj)) = body else {
        return Err("body must be a JSON object".into());
    };
    let (fields, required) = match resource {
        "channels" => ("name channelType config enabled", "name channelType config"),
        "alerts" => (
            "channelId name ruleType config cooldownMinutes severity",
            "channelId name ruleType config",
        ),
        "teams" => match action {
            "set-members" => ("userIds", "userIds"),
            "set-projects" => ("projectIds", "projectIds"),
            _ => ("name description memberUserIds projectIds", "name"),
        },
        "schedules" if action == "create-override" => {
            ("userId startAt endAt", "userId startAt endAt")
        }
        "schedules" => (
            "teamId name description timezone definition",
            "teamId name timezone definition",
        ),
        "escalation-policies" => ("name definition", "name definition"),
        "contact-methods" => match action {
            "update" if obj.is_empty() => return Err("at least one field is required".into()),
            "update" => ("methodType config enabled", ""),
            "verify" => ("code", "code"),
            _ => ("methodType config enabled", "methodType config"),
        },
        "notification-chains" => ("high low", "high low"),
        "notification-history" => ("pagination search fromDate toDate", "pagination"),
        "monitors" if action == "create" => (
            "name checkType intervalSeconds timeoutSeconds failureThreshold config enabled",
            "name intervalSeconds timeoutSeconds failureThreshold checkType config",
        ),
        "monitors" => (
            "name checkType intervalSeconds timeoutSeconds failureThreshold config enabled",
            "name intervalSeconds timeoutSeconds failureThreshold",
        ),
        "slos" => match action {
            "preview" => ("sliKind sliConfig bucketMinutes", "sliKind sliConfig"),
            "series" => ("fromDate toDate intervalMinutes", "fromDate toDate"),
            _ => (
                "name description sliKind sliConfig targetPercent windowDays bucketMinutes enabled",
                "name sliKind sliConfig targetPercent windowDays",
            ),
        },
        "status-pages" if action == "update" => (
            "name slug isPublic checkIds description customDomain expectedUpdatedAt",
            "name slug checkIds expectedUpdatedAt",
        ),
        "status-pages" => (
            "name slug isPublic checkIds description customDomain",
            "name slug checkIds",
        ),
        _ => ("", ""),
    };
    if let Some(k) = obj.keys().find(|k| !contains(fields, k)) {
        return Err(format!("unknown {resource} field {}", quote(k)));
    }
    if let Some(k) = required
        .split_whitespace()
        .find(|k| obj.get(*k).is_none_or(Value::is_null))
    {
        return Err(format!("{k} is required"));
    }
    for (k, v) in obj {
        let k = k.as_str();
        match k {
            "name" | "checkType" | "channelType" | "ruleType" | "methodType" | "timezone"
            | "code" | "description" | "severity" | "startAt" | "endAt" | "search" | "fromDate"
            | "toDate" | "sliKind" | "slug" | "customDomain" => {
                let Some(value) = v.as_str() else {
                    return Err(format!("{k} must be a string"));
                };
                if k == "code" && !(value.len() == 6 && value.bytes().all(|c| c.is_ascii_digit())) {
                    return Err("code must contain exactly six ASCII digits".into());
                }
                if !matches!(
                    k,
                    "description" | "search" | "severity" | "fromDate" | "toDate" | "customDomain"
                ) && value.trim().is_empty()
                {
                    return Err(format!("{k} must not be empty"));
                }
            }
            "config" | "definition" | "sliConfig" if !v.is_object() => {
                return Err(format!("{k} must be a JSON object"));
            }
            "channelId" | "teamId" | "userId" | "cooldownMinutes" => {
                let floor = i64::from(k != "cooldownMinutes");
                if v.is_null() || v.as_i64().is_none_or(|n| n < floor) {
                    let kind = if k == "cooldownMinutes" {
                        "non-negative"
                    } else {
                        "positive"
                    };
                    return Err(format!("{k} must be a {kind} integer"));
                }
            }
            "intervalSeconds" | "timeoutSeconds" | "failureThreshold" => {
                let (low, high) = match k {
                    "intervalSeconds" => (30, 86400),
                    "timeoutSeconds" => (1, 120),
                    _ => (1, 10),
                };
                if int(v).is_none_or(|n| n < low || n > high) {
                    return Err(format!("{k} must be an integer between {low} and {high}"));
                }
            }
            "targetPercent" if v.as_f64().is_none_or(|f| f <= 0. || f >= 100.) => {
                return Err("targetPercent must be a number above 0 and below 100".into());
            }
            "windowDays" if !matches!(v.as_i64(), Some(7 | 30 | 90)) => {
                return Err("windowDays must be 7, 30 or 90".into());
            }
            "bucketMinutes" if !matches!(v.as_i64(), Some(1 | 5 | 15 | 60)) => {
                return Err("bucketMinutes must be 1, 5, 15 or 60".into());
            }
            "intervalMinutes" if v.as_i64().is_none_or(|n| n < 1) => {
                return Err("intervalMinutes must be a positive integer".into());
            }
            "enabled" | "isPublic" if !v.is_boolean() => {
                return Err(format!("{k} must be a boolean"));
            }
            "expectedUpdatedAt" if !v.is_null() && v.as_str().and_then(go_time).is_none() => {
                return Err(
                    "expectedUpdatedAt must be an RFC3339 timestamp from the status page list"
                        .into(),
                );
            }
            "checkIds" => match ints(v) {
                Some(ids) if (1..=50).contains(&ids.len()) => {
                    if ids.iter().any(|id| *id < 1) {
                        return Err(format!("{k} must contain positive monitor IDs"));
                    }
                }
                _ => return Err(format!("{k} must be an array of 1 to 50 monitor IDs")),
            },
            "userIds" | "memberUserIds" => match ints(v) {
                Some(ids) => {
                    if ids.iter().any(|id| *id < 1) {
                        return Err(format!("{k} must contain positive integers"));
                    }
                }
                None => return Err(format!("{k} must be an array of positive integers")),
            },
            "projectIds" => {
                let ids: Option<Vec<&str>> = v.as_array().and_then(|a| {
                    a.iter()
                        .map(|i| if i.is_null() { Some("") } else { i.as_str() })
                        .collect()
                });
                match ids {
                    Some(ids) if ids.iter().any(|id| id.trim().is_empty()) => {
                        return Err("projectIds must not contain empty IDs".into());
                    }
                    Some(_) => {}
                    None => return Err("projectIds must be an array of project IDs".into()),
                }
            }
            _ => {}
        }
    }
    if let Some(raw) = obj.get("sliKind") {
        let kind = raw.as_str().unwrap_or_default();
        if !contains("endpoint span task monitor metric session", kind) {
            return Err(
                "sliKind must be one of: endpoint, span, task, monitor, metric, session".into(),
            );
        }
        if kind == "metric" && !obj.contains_key("bucketMinutes") {
            return Err("bucketMinutes is required for a metric SLO (1, 5, 15 or 60)".into());
        }
        let allowed = match kind {
            "endpoint" => "endpoint good latencyThresholdMs",
            "span" => "serviceName name kind attributes good latencyThresholdMs",
            "task" => "taskName",
            "monitor" => "checkIds",
            "metric" => "metricName aggregation operator threshold tags missingIsBad type query",
            _ => "appVersion includeMessages",
        };
        if let Some(k) = obj
            .get("sliConfig")
            .and_then(Value::as_object)
            .into_iter()
            .flat_map(|c| c.keys())
            .find(|k| !contains(allowed, k))
        {
            return Err(format!(
                "unknown {kind} sliConfig field {} (allowed: {})",
                quote(k),
                allowed.replace(' ', ", ")
            ));
        }
    }
    if resource == "slos" && action == "series" && !ordered(&obj["fromDate"], &obj["toDate"]) {
        return Err("fromDate/toDate must be ordered RFC3339 timestamps".into());
    }
    if resource == "notification-chains" {
        for k in ["high", "low"] {
            let Some(steps) = obj[k]
                .as_array()
                .filter(|steps| steps.iter().all(|s| s.is_object() || s.is_null()))
            else {
                return Err(format!("{k} must be an array of notification steps"));
            };
            for step in steps.iter().filter_map(Value::as_object) {
                if let Some(field) = step
                    .keys()
                    .find(|f| !matches!(f.as_str(), "id" | "contactMethodId" | "delayMinutes"))
                {
                    return Err(format!("unknown notification step field {}", quote(field)));
                }
            }
            let read = |step: &Value, key: &str| int(step.get(key).unwrap_or(&Value::Null));
            let parsed: Option<Vec<(i64, i64)>> = steps
                .iter()
                .map(|s| {
                    read(s, "id")?;
                    Some((read(s, "contactMethodId")?, read(s, "delayMinutes")?))
                })
                .collect();
            let Some(parsed) = parsed.filter(|p| p.len() <= 10) else {
                return Err(format!(
                    "{k} must be an array of at most 10 notification steps"
                ));
            };
            if parsed
                .iter()
                .any(|(method, delay)| *method < 1 || !(0..=120).contains(delay))
            {
                return Err(format!(
                    "{k} steps require positive contactMethodId and delayMinutes between 0 and 120"
                ));
            }
        }
    }
    if action == "create-override" && !ordered(&obj["startAt"], &obj["endAt"]) {
        return Err("startAt/endAt must be ordered RFC3339 timestamps".into());
    }
    if resource == "notification-history" {
        let p = &obj["pagination"];
        let fine = p.is_object()
            && int(&p["page"]).is_some_and(|n| n >= 1)
            && int(&p["pageSize"]).is_some_and(|n| (1..=100).contains(&n));
        if !fine {
            return Err("pagination requires page >= 1 and pageSize between 1 and 100".into());
        }
    }
    Ok(())
}
fn status_page_notes(action: &str, body: Option<&Value>) -> String {
    if action == "delete" {
        return "; this permanently deletes the page's manual incidents and their timeline updates. Monitor incidents are kept".into();
    }
    let Some(page) = body else {
        return String::new();
    };
    let text = |k: &str| page[k].as_str().unwrap_or_default().trim().to_lowercase();
    let mut notes =
        "; the page is private: without isPublic true its public address answers 404".to_owned();
    if page["isPublic"] == true {
        notes = format!("; this page is PUBLIC at /status/{}", text("slug"));
        let domain = text("customDomain");
        if !domain.is_empty() {
            notes += &format!(" with custom domain {domain}");
        }
    }
    if action == "update" {
        notes += "; changing slug or customDomain changes the page's public address";
    }
    notes
}
fn summary(op: &Operation, id: i64, org: &str, minutes: i64, body: Option<&Value>) -> String {
    let (resource, action) = (op.resource, op.action);
    match (resource, action) {
        ("monitors", "run") => return format!("About to queue a run of monitor {id}."),
        ("alerts", "enable" | "disable") => return format!("About to {action} alert rule {id}."),
        ("alerts", "snooze") if minutes == 0 => {
            return format!("About to clear the snooze on alert rule {id}.");
        }
        ("alerts", "snooze") => {
            return format!("About to snooze alert rule {id} for {minutes} minutes.");
        }
        _ => {}
    }
    let mut s = format!("About to {action} {resource}");
    if op.path.contains(":id") {
        s += &format!(" {id}");
    }
    match op.scope {
        Scope::Organization => s += &format!(" in organization {org}"),
        Scope::User => s += " for your own account",
        Scope::Project => {}
    }
    if matches!(
        action,
        "update" | "replace" | "set-members" | "set-projects"
    ) {
        s += "; this replaces the submitted configuration";
    }
    s += match (resource, action) {
        ("slos", "update") => {
            "; changing sliKind, sliConfig or bucketMinutes resets the SLO's history and error budget"
        }
        ("slos", "delete") => "; the alert rules that reference it are permanently deleted too",
        ("monitors", "delete") => {
            "; it disappears from status pages, its queued and claimed run records and incidents are deleted, and its open monitor-down pages are resolved"
        }
        ("channels", "delete") => "; ALL attached notification rules are permanently deleted too",
        _ => "",
    };
    if resource == "status-pages" {
        s += &status_page_notes(action, body);
    }
    if matches!(action, "test" | "resend-code")
        || (resource, action) == ("contact-methods", "create")
    {
        s += "; this may send a real notification";
    }
    s + "."
}

impl Invocation {
    /// What Go's write CLI prints for a change in table mode: the message of the result it would have built.
    pub(super) fn table_message(&self) -> Option<String> {
        let op = operations()
            .into_iter()
            .find(|op| op.resource == self.resource && op.action == self.action)?;
        if !op.write {
            return None;
        }
        let id = self.value("id");
        let minutes = self
            .matches
            .try_get_one::<i64>("minutes")
            .ok()
            .flatten()
            .copied()
            .unwrap_or_default();
        Some(match (op.resource, op.action) {
            ("alerts", "enable" | "disable") => format!("Alert rule {id} is {}d.", op.action),
            ("alerts", "snooze") if minutes == 0 => {
                format!("Cleared the snooze on alert rule {id}.")
            }
            ("alerts", "snooze") => format!("Snoozed alert rule {id} for {minutes} minutes."),
            ("monitors", "run") => format!("Queued a run of monitor {id}."),
            (resource, action) => format!("Completed {resource} {action}."),
        })
    }
    pub(super) fn is_list(&self, resource: &str) -> bool {
        self.resource == resource && self.action == "list"
    }
    fn value(&self, k: &str) -> &str {
        self.matches
            .try_get_one::<String>(k)
            .ok()
            .flatten()
            .map_or("", String::as_str)
    }
    pub fn run<const WRITE: bool>(&self, args: &Args) -> Result {
        let offline = self.action == "validate";
        let (op, positional) = if offline {
            let action = self.value("action");
            let op = operations()
                .into_iter()
                .find(|op| op.resource == self.resource && op.action == action && alerting(op))
                .ok_or_else(|| {
                    usage(format!(
                        "unsupported {} action {}",
                        self.resource,
                        quote(action)
                    ))
                })?;
            let rest: Vec<&str> = self
                .matches
                .get_many::<String>("rest")
                .into_iter()
                .flatten()
                .map(String::as_str)
                .collect();
            let count =
                1 + usize::from(op.path.contains(":id")) + usize::from(op.path.contains(":child"));
            if rest.len() + 1 != count {
                return Err(usage(format!("expected {count} positional arguments")));
            }
            (op, rest)
        } else {
            let op = operations()
                .into_iter()
                .find(|op| op.resource == self.resource && op.action == self.action)
                .ok_or_else(|| usage("unknown action"))?;
            (op, vec![self.value("id"), self.value("child")])
        };
        if op.write && !WRITE && !offline {
            return Err(usage("Use traceway-write for mutations"));
        }
        let org = self.value("organization");
        let id = match op.path.contains(":id") {
            true => int_arg(positional[0], label(&op))?,
            false => 0,
        };
        let child = match op.path.contains(":child") {
            true => int_arg(positional[1], "override id")?,
            false => 0,
        };
        let body = if op.body {
            Some(document(self.value("file"))?)
        } else {
            None
        };
        let (from, to) = (self.value("from"), self.value("to"));
        if alerting(&op) {
            validate_request(&op, org, id, child, from, to, body.as_ref()).map_err(usage)?;
        }
        if offline {
            return Ok(
                json!({"valid":true,"validation":"structure only; server validates references and nested configuration"}),
            );
        }
        let minutes = self
            .matches
            .try_get_one::<i64>("minutes")
            .ok()
            .flatten()
            .copied()
            .unwrap_or_default();
        if op.action == "snooze" && minutes < 0 {
            let binary = if WRITE { "traceway-write" } else { "traceway" };
            return Err(usage_hint(
                "--minutes must be 0 or greater",
                format!("{binary} alerts snooze <id> --minutes 60"),
            ));
        }
        let mut path = op
            .path
            .replace(":id", &id.to_string())
            .replace(":child", &child.to_string());
        if op.scope == Scope::Organization {
            path = format!("organizations/{org}/{path}")
        }
        let mut session = Session::load(WRITE, args.profile.as_deref())?;
        session.loaded()?;
        session.require_profile()?;
        let project_id = if op.scope == Scope::Project || op.write {
            project(&session, args)?
        } else {
            project(&session, args).unwrap_or_default()
        };
        let query = if op.action == "timeline" {
            vec![
                ("from", from),
                ("projectId", project_id.as_str()),
                ("to", to),
            ]
        } else {
            vec![("projectId", project_id.as_str())]
        };
        if op.write {
            confirm(args, &[summary(&op, id, org, minutes, body.as_ref())])?;
        }
        let body = body.or_else(|| {
            (op.method == "POST").then(|| match op.action {
                "enable" | "disable" => json!({"enabled":op.action=="enable"}),
                "snooze" => json!({"durationMinutes":minutes}),
                _ => json!({}),
            })
        });
        session.method(op.method, &path, &query, body)
    }
}

fn whole_numbers(v: &Value) -> Value {
    match v {
        Value::Number(n) if n.as_i64().is_none() && n.as_u64().is_none() => match n.as_f64() {
            Some(f) if f.fract() == 0. && f.abs() < 1e21 && f.abs() <= i64::MAX as f64 => {
                json!(f as i64)
            }
            _ => v.clone(),
        },
        Value::Array(items) => Value::Array(items.iter().map(whole_numbers).collect()),
        Value::Object(map) => Value::Object(
            map.iter()
                .map(|(k, v)| (k.clone(), whole_numbers(v)))
                .collect(),
        ),
        _ => v.clone(),
    }
}
pub(super) fn mcp_scoped(pair: &str) -> bool {
    operations()
        .into_iter()
        .find(|o| pair.split_once('/') == Some((o.resource, o.action)))
        .is_some_and(|op| op.write || op.scope == Scope::Project)
}
pub(super) fn mcp(pair: &str, a: &Value) -> Result<(&'static str, String, Option<Value>)> {
    let op = operations()
        .into_iter()
        .find(|o| pair.split_once('/') == Some((o.resource, o.action)))
        .ok_or_else(|| usage("Unknown operation"))?;
    let number = |k: &str| a[k].as_i64().unwrap_or_default();
    let org = match number("organization_id") {
        0 => String::new(),
        n => n.to_string(),
    };
    let (id, child) = (number("id"), number("child_id"));
    let body = (!a["data"].is_null()).then(|| whole_numbers(&a["data"]));
    validate_request(
        &op,
        &org,
        id,
        child,
        a["from"].as_str().unwrap_or_default(),
        a["to"].as_str().unwrap_or_default(),
        body.as_ref(),
    )
    .map_err(usage)?;
    let mut path = op
        .path
        .replace(":id", &id.to_string())
        .replace(":child", &child.to_string());
    if op.scope == Scope::Organization {
        path = format!("organizations/{org}/{path}")
    }
    let body = if op.body {
        body
    } else if op.method == "POST" {
        Some(json!({}))
    } else {
        None
    };
    Ok((op.method, path, body))
}
