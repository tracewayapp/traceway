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
                action = action.arg(flag("minutes").default_value("60"));
            }
            group = group.subcommand(action);
        }
        if ops.iter().any(|o| o.resource == resource && o.body) {
            group = group.subcommand(timeline(
                Command::new("validate")
                    .about("Check request structure offline")
                    .arg(Arg::new("action").required(true))
                    .arg(Arg::new("id"))
                    .arg(Arg::new("child"))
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

fn positive(v: &str, name: &str) -> Result<i64> {
    v.parse()
        .ok()
        .filter(|n| *n > 0)
        .ok_or_else(|| usage(format!("{name} must be a positive integer")))
}
fn range(from: &str, to: &str, days: Option<i64>) -> Result<()> {
    let parse = |s| {
        chrono::DateTime::parse_from_rfc3339(s).map_err(|_| usage("expected RFC3339 timestamps"))
    };
    let (a, b) = (parse(from)?, parse(to)?);
    if b <= a || days.is_some_and(|d| b - a > chrono::Duration::days(d)) {
        return Err(usage("invalid time range"));
    }
    Ok(())
}
pub fn read_file(path: &str) -> Result<String> {
    let mut data = String::new();
    if path == "-" {
        io::stdin().read_to_string(&mut data).map_err(io_error)?;
    } else {
        data = std::fs::read_to_string(path).map_err(|e| usage(e.to_string()))?
    }
    Ok(data)
}
pub fn document(path: &str) -> Result {
    serde_json::from_str(&read_file(path)?).map_err(|e| usage(e.to_string()))
}
fn contains(words: &str, key: &str) -> bool {
    words.split_whitespace().any(|word| word == key)
}
fn status_page(action: &str, obj: &serde_json::Map<String, Value>) -> Result<()> {
    let required = ["name", "slug", "checkIds", "expectedUpdatedAt"];
    let required = &required[..if action == "update" { 4 } else { 3 }];
    let known = |k: &str| required.contains(&k) || contains("isPublic description customDomain", k);
    if let Some(k) = obj.keys().find(|k| !known(k)) {
        return Err(usage(format!("unknown status-pages field {k:?}")));
    }
    if let Some(k) = required
        .iter()
        .find(|k| obj.get(**k).is_none_or(Value::is_null))
    {
        return Err(usage(format!("{k} is required")));
    }
    for (k, v) in obj {
        let problem = match k.as_str() {
            "isPublic" if !v.is_boolean() => "must be a boolean",
            // Go's time.Time only reads the upper-case RFC 3339 separators.
            "expectedUpdatedAt"
                if !v.as_str().is_some_and(|s| {
                    !s.contains(['t', 'z', ' ']) && chrono::DateTime::parse_from_rfc3339(s).is_ok()
                }) =>
            {
                "must be an RFC3339 timestamp from the status page list"
            }
            "checkIds" => {
                let ids = v.as_array().filter(|ids| {
                    (1..=50).contains(&ids.len())
                        && ids.iter().all(|id| id.is_null() || id.as_i64().is_some())
                });
                match ids {
                    None => "must be an array of 1 to 50 monitor IDs",
                    Some(ids) if ids.iter().any(|id| id.as_i64().is_none_or(|n| n < 1)) => {
                        "must contain positive monitor IDs"
                    }
                    _ => continue,
                }
            }
            "isPublic" | "expectedUpdatedAt" => continue,
            _ => match v.as_str() {
                None => "must be a string",
                Some(s) if s.trim().is_empty() && matches!(k.as_str(), "name" | "slug") => {
                    "must not be empty"
                }
                _ => continue,
            },
        };
        return Err(usage(format!("{k} {problem}")));
    }
    Ok(())
}
fn status_page_notes(action: &str, body: Option<&Value>) -> String {
    let Some(page) = body else {
        return " This permanently deletes the page's manual incidents and their timeline updates. Monitor incidents are kept.".into();
    };
    let text = |k: &str| page[k].as_str().unwrap_or_default().trim().to_lowercase();
    let mut notes =
        " The page is private: without isPublic true its public address answers 404.".to_owned();
    if page["isPublic"] == true {
        notes = format!(" This page is PUBLIC at /status/{}", text("slug"));
        let domain = text("customDomain");
        if !domain.is_empty() {
            notes += &format!(" with custom domain {domain}");
        }
        notes += ".";
    }
    if action == "update" {
        notes += " Changing slug or customDomain changes the page's public address.";
    }
    notes
}
fn validate(resource: &str, action: &str, body: &Value) -> Result<()> {
    let obj = body
        .as_object()
        .ok_or_else(|| usage("body must be a JSON object"))?;
    if resource == "status-pages" {
        return status_page(action, obj);
    }
    let (required, optional) = match (resource, action) {
        ("monitors", "create") => (
            "name checkType intervalSeconds timeoutSeconds failureThreshold config",
            "enabled",
        ),
        ("monitors", _) => (
            "name intervalSeconds timeoutSeconds failureThreshold",
            "checkType config enabled",
        ),
        ("channels", _) => ("name channelType config", "enabled"),
        ("alerts", _) => ("name channelId ruleType config", "severity cooldownMinutes"),
        ("teams", "set-members") => ("userIds", ""),
        ("teams", "set-projects") => ("projectIds", ""),
        ("teams", _) => ("name", "description memberUserIds projectIds"),
        ("schedules", "create-override") => ("userId startAt endAt", ""),
        ("schedules", _) => ("teamId name timezone definition", "description"),
        ("escalation-policies", _) => ("name definition", ""),
        ("contact-methods", "verify") => ("code", ""),
        ("contact-methods", "update") => ("", "methodType config enabled"),
        ("contact-methods", _) => ("methodType config", "enabled"),
        ("notification-chains", _) => ("high low", ""),
        ("notification-history", _) => ("pagination", "search fromDate toDate"),
        ("slos", "series") => ("fromDate toDate", "intervalMinutes"),
        ("slos", "preview") => ("sliKind sliConfig", "bucketMinutes"),
        ("slos", _) => (
            "name sliKind sliConfig targetPercent windowDays",
            "description enabled bucketMinutes",
        ),
        _ => return Err(usage("unexpected JSON body")),
    };
    if obj.is_empty() {
        return Err(usage("at least one field is required"));
    }
    for key in required.split_whitespace() {
        if body[key].is_null() {
            return Err(usage(format!("{key} is required")));
        }
    }
    for (k, v) in obj {
        if !contains(required, k) && !contains(optional, k) {
            return Err(usage(format!("unknown {resource} field {k:?}")));
        }
        let n = v.as_i64().unwrap_or(-1);
        let valid = match k.as_str() {
            "config" | "definition" | "sliConfig" => v.is_object(),
            "intervalSeconds" => (30..=86400).contains(&n),
            "timeoutSeconds" => (1..=120).contains(&n),
            "failureThreshold" => (1..=10).contains(&n),
            "intervalMinutes" | "channelId" | "teamId" | "userId" => n > 0,
            "cooldownMinutes" => n >= 0,
            "targetPercent" => v.as_f64().is_some_and(|f| f > 0. && f < 100.),
            "windowDays" => matches!(n, 7 | 30 | 90),
            "bucketMinutes" => matches!(n, 1 | 5 | 15 | 60),
            "enabled" => v.is_boolean(),
            "description" | "severity" | "search" | "fromDate" | "toDate" => v.is_string(),
            "code" => v
                .as_str()
                .is_some_and(|s| s.len() == 6 && s.bytes().all(|c| c.is_ascii_digit())),
            "userIds" | "memberUserIds" => v
                .as_array()
                .is_some_and(|a| a.iter().all(|v| v.as_i64().is_some_and(|i| i > 0))),
            "projectIds" => v.as_array().is_some_and(|a| {
                a.iter()
                    .all(|v| v.as_str().is_some_and(|s| !s.trim().is_empty()))
            }),
            "high" | "low" => v.as_array().is_some_and(|a| {
                a.len() <= 10
                    && a.iter().all(|step| {
                        step.as_object().is_some_and(|o| {
                            o.keys()
                                .all(|k| contains("id contactMethodId delayMinutes", k))
                        }) && step["contactMethodId"].as_i64().is_some_and(|n| n > 0)
                            && (step.get("delayMinutes").is_none()
                                || step["delayMinutes"].as_u64().is_some_and(|n| n <= 120))
                    })
            }),
            "pagination" => {
                v["page"].as_u64().is_some_and(|n| n > 0)
                    && v["pageSize"]
                        .as_u64()
                        .is_some_and(|n| (1..=100).contains(&n))
            }
            _ => v.as_str().is_some_and(|s| !s.trim().is_empty()),
        };
        if !valid {
            return Err(usage(format!("invalid {k}")));
        }
    }
    if let Some(kind) = body["sliKind"].as_str() {
        let keys = match kind {
            "endpoint" => "endpoint good latencyThresholdMs",
            "span" => "serviceName name kind attributes good latencyThresholdMs",
            "task" => "taskName",
            "session" => "appVersion includeMessages",
            "monitor" => "checkIds",
            "metric" if body["bucketMinutes"].is_null() => {
                return Err(usage("bucketMinutes required for metric SLOs"));
            }
            "metric" => "metricName aggregation operator threshold tags missingIsBad",
            _ => return Err(usage("invalid sliKind")),
        };
        if let Some(k) = body["sliConfig"]
            .as_object()
            .unwrap()
            .keys()
            .find(|k| !contains(keys, k))
        {
            return Err(usage(format!("unknown {kind} sliConfig field {k:?}")));
        }
    }
    if action == "create-override" {
        range(
            body["startAt"].as_str().unwrap(),
            body["endAt"].as_str().unwrap(),
            None,
        )?;
    }
    if action == "series" {
        range(
            body["fromDate"].as_str().unwrap(),
            body["toDate"].as_str().unwrap(),
            None,
        )?;
    }
    Ok(())
}

impl Invocation {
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
        let action = if offline {
            self.value("action")
        } else {
            &self.action
        };
        let op = operations()
            .into_iter()
            .find(|op| op.resource == self.resource && op.action == action)
            .ok_or_else(|| usage("unknown action"))?;
        if op.write && !WRITE && !offline {
            return Err(usage("Use traceway-write for mutations"));
        }
        let mut path = op.path;
        for (marker, field) in [(":id", "id"), (":child", "child")] {
            let value = self.value(field);
            if path.contains(marker) {
                let id = positive(value, field)?;
                path = path.replace(marker, &id.to_string());
            } else if !value.is_empty() {
                return Err(usage("unexpected id"));
            }
        }
        if op.scope == Scope::Organization {
            let org = positive(self.value("organization"), "organizationId")?;
            path = format!("organizations/{org}/{path}")
        }
        let mut query = vec![];
        if action == "timeline" {
            let (from, to) = (self.value("from"), self.value("to"));
            range(from, to, Some(62))?;
            query.extend([("from", from), ("to", to)]);
        }
        let body = if op.body {
            let doc = document(self.value("file"))?;
            validate(&self.resource, action, &doc)?;
            Some(doc)
        } else if op.method == "POST" {
            Some(match action {
                "enable" | "disable" => json!({"enabled":action=="enable"}),
                "snooze" => {
                    json!({"durationMinutes":self.value("minutes").parse::<u64>().map_err(|_|usage("invalid minutes"))?})
                }
                _ => json!({}),
            })
        } else {
            None
        };
        if offline {
            return Ok(
                json!({"valid":true,"validation":"structure only; server validates references and nested configuration"}),
            );
        }
        let mut session = Session::load(WRITE, args.profile.as_deref())?;
        session.require_profile()?;
        let project_id = if op.scope == Scope::Project || op.write {
            project(&session, args)?
        } else {
            project(&session, args).unwrap_or_default()
        };
        query.push(("projectId", &project_id));
        if op.write {
            let notes;
            let consequence = match (op.resource, action) {
                ("status-pages", _) => {
                    notes = status_page_notes(action, body.as_ref());
                    &notes
                }
                ("channels", "delete") => " All attached rules will be deleted.",
                ("monitors", "delete") => {
                    " This removes incidents and queued runs and resolves open monitor pages."
                }
                ("slos", "delete") => " Referencing alerts will be deleted.",
                ("slos", "update") => " Changing the definition may reset SLO history.",
                ("contact-methods", "create") | (_, "resend-code" | "test") => {
                    " This can send a real notification."
                }
                (_, "update" | "replace" | "set-members" | "set-projects") => {
                    " This replaces the submitted configuration."
                }
                _ => "",
            };
            confirm(
                args,
                format!("Confirm {action} on {path} for project {project_id}?{consequence}"),
            )?;
        }
        session.method(op.method, &path, &query, body)
    }
}

pub(super) fn mcp(pair: &str, a: &Value) -> Result<(&'static str, String, Option<Value>, bool)> {
    let (resource, action) = pair
        .split_once('/')
        .ok_or_else(|| usage("Invalid operation"))?;
    let op = operations()
        .into_iter()
        .find(|o| o.resource == resource && o.action == action)
        .ok_or_else(|| usage("Unknown operation"))?;
    let id = |name: &str| {
        a[name]
            .as_i64()
            .filter(|n| *n > 0)
            .ok_or_else(|| usage(format!("{name} must be a positive integer")))
    };
    let mut path = op.path;
    if op.scope == Scope::Organization {
        path = format!("organizations/{}/{path}", id("organization_id")?)
    }
    for (marker, key) in [(":id", "id"), (":child", "child_id")] {
        if path.contains(marker) {
            path = path.replace(marker, &id(key)?.to_string())
        }
    }
    let body = if op.body {
        validate(resource, action, &a["data"])?;
        Some(a["data"].clone())
    } else if op.method == "POST" {
        Some(json!({}))
    } else {
        None
    };
    Ok((
        op.method,
        path,
        body,
        op.write || op.scope == Scope::Project,
    ))
}
