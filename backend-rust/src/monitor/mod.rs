pub mod status;
use super::*;
#[cfg(feature = "pgch")]
use crate::remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;

mod adapters;
mod delivery;
pub(crate) mod events;
mod failure;
mod host;
pub(crate) mod mail;
mod network;
pub mod paging;
pub(crate) mod rules;
pub use events::Events;
mod lifecycle;
pub mod runner;
mod worker;
pub use lifecycle::Executor;
pub use worker::start;

// The outbox drain and the escalator sleep between polls unless new work is committed.
pub(crate) struct Signal(std::sync::Mutex<bool>, std::sync::Condvar);
pub(crate) static OUTBOX: Signal = Signal(std::sync::Mutex::new(false), std::sync::Condvar::new());
pub(crate) static ESCALATOR: Signal =
    Signal(std::sync::Mutex::new(false), std::sync::Condvar::new());
impl Signal {
    pub fn notify(&self) {
        *self.0.guard() = true;
        self.1.notify_all();
    }
    pub fn wait(&self, timeout: Duration) {
        let woken = self.0.guard();
        let (mut woken, _) = self
            .1
            .wait_timeout_while(woken, timeout, |woken| !*woken)
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        *woken = false;
    }
}
pub(crate) fn wake() {
    OUTBOX.notify();
    ESCALATOR.notify();
}

const CHECKS: &str = "synthetics/checks";
const RULES: &str = "notification-rules";
const CHANNELS: &str = "notification-channels";

pub fn route(c: &Call) -> Option<(&str, Option<&str>, &str, bool)> {
    let path = c.path.as_str();
    let method = c.method.as_str();
    if matches!(
        (method, path),
        ("GET", "synthetics/open-count") | ("POST", "notification-history" | "synthetics/overview")
    ) {
        return Some((path, None, "", false));
    }
    for base in [CHECKS, RULES, CHANNELS] {
        if path == base && matches!(method, "POST" | "GET") {
            return Some((base, None, "", method == "POST"));
        }
        if let Some(tail) = path.strip_prefix(base).and_then(|s| s.strip_prefix('/')) {
            let (n, action) = tail.split_once('/').unwrap_or((tail, ""));
            let write = match (method, base, action) {
                ("GET", CHECKS, "") | ("POST", CHECKS, "results" | "series") => false,
                ("PUT" | "DELETE", _, "")
                | ("POST", CHECKS, "run")
                | ("POST", CHANNELS, "test")
                | ("POST", RULES, "toggle" | "snooze") => true,
                _ => return None,
            };
            return Some((base, Some(n), action, write));
        }
    }
    None
}

// Go reads a check id as a positive number and a channel or rule id as any number.
fn row_id(base: &str, n: Option<&str>) -> Result<Option<i64>> {
    let Some(n) = n else { return Ok(None) };
    let id = n.parse().ok().filter(|id| base != CHECKS || *id > 0);
    let reason = match base {
        CHECKS => "Invalid check id",
        CHANNELS => "Invalid channel id",
        _ => "Invalid rule id",
    };
    id.map(Some).ok_or_else(|| err(400, reason))
}

fn table(base: &str) -> &'static str {
    match base {
        CHANNELS => "notification_channels",
        RULES => "notification_rules",
        CHECKS => "synthetic_checks",
        _ => unreachable!(),
    }
}

fn row(r: &Row, base: &str) -> rusqlite::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    let date = |k: &str| r.get::<_, Option<String>>(k).map(|d| d.map(display_date));
    let n = |k: &str| r.get::<_, i64>(k);
    let enabled = r.get::<_, bool>("enabled")?;
    let config = r.get::<_, crate::go_json::Column>("config").map(|c| c.0)?;
    let created_by = || r.get::<_, Option<i64>>("created_by");
    Ok(match base {
        CHECKS => {
            json!({"id":n("id")?,"projectId":s("project_id")?,"name":s("name")?,"checkType":s("check_type")?,
            "enabled":enabled,"intervalSeconds":n("interval_seconds")?,"timeoutSeconds":n("timeout_seconds")?,
            "config":config,"failureThreshold":n("failure_threshold")?,"currentStatus":s("current_status")?,
            "consecutiveFailures":n("consecutive_failures")?,"lastRunAt":date("last_run_at")?,
            "lastStateChangeAt":date("last_state_change_at")?,"nextRunAt":date("next_run_at")?,
            "createdAt":date("created_at")?,"updatedAt":date("updated_at")?})
        }
        RULES => {
            json!({"id":n("id")?,"projectId":s("project_id")?,"channelId":n("channel_id")?,"name":s("name")?,
            "ruleType":s("rule_type")?,"config":config,"enabled":enabled,"cooldownMinutes":n("cooldown_minutes")?,
            "severity":s("severity")?,"snoozedUntil":date("snoozed_until")?,"createdBy":created_by()?,
            "createdAt":date("created_at")?,"updatedAt":date("updated_at")?})
        }
        _ => {
            json!({"id":n("id")?,"projectId":s("project_id")?,"name":s("name")?,"channelType":s("channel_type")?,
            "config":config,"enabled":enabled,"createdBy":created_by()?,
            "createdAt":date("created_at")?,"updatedAt":date("updated_at")?})
        }
    })
}
fn find(db: &Connection, base: &str, project: &str, id: i64) -> Result<Option<Value>> {
    let sql = format!("SELECT * FROM {} WHERE project_id=? AND id=?", table(base));
    Ok(db
        .query_row(&sql, params![project, id], |r| row(r, base))
        .optional()?)
}
fn one(db: &Connection, base: &str, project: &str, id: i64) -> Result {
    let reason = match base {
        CHECKS => "Check not found",
        CHANNELS => "channel not found",
        _ => "rule not found",
    };
    find(db, base, project, id)?.ok_or(err(404, reason))
}
pub(crate) fn list(db: &Connection, base: &str, project: &str) -> Result {
    let sql = match base {
        CHECKS => "SELECT * FROM synthetic_checks WHERE project_id=? ORDER BY name,id",
        RULES => {
            "SELECT r.*,c.name AS channel_name,c.channel_type FROM notification_rules r JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id WHERE r.project_id=? ORDER BY r.created_at DESC,r.id DESC"
        }
        CHANNELS => {
            "SELECT * FROM notification_channels WHERE project_id=? ORDER BY created_at DESC,id DESC"
        }
        _ => return Err(invalid()),
    };
    let mut stmt = db.prepare(sql)?;
    let items = stmt
        .query_map([project], |r| {
            let mut item = row(r, base)?;
            if base == RULES {
                item["channelName"] = json!(r.get::<_, String>("channel_name")?);
                item["channelType"] = json!(r.get::<_, String>("channel_type")?);
            }
            Ok(item)
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let key = match base {
        CHECKS => "checks",
        RULES => "rules",
        _ => "channels",
    };
    Ok(json!({key:items}))
}
fn get_check(db: &Connection, project: &str, id: i64) -> Result {
    let check = one(db, CHECKS, project, id)?;
    let mut statement=db.prepare("SELECT i.*, (SELECT id FROM post_mortems p WHERE p.incident_id=i.id) pm, (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) n FROM check_incidents i WHERE check_id=? ORDER BY started_at DESC,id DESC LIMIT 20")?;
    let incidents=statement.query_map(params![id],|r|Ok(json!({
        "id":r.get::<_,i64>("id")?,"checkId":id,"projectId":r.get::<_,Option<String>>("project_id")?,"statusPageId":r.get::<_,Option<i64>>("status_page_id")?,
        "title":r.get::<_,String>("title")?,"startedAt":display_date(r.get("started_at")?),
        "resolvedAt":r.get::<_,Option<String>>("resolved_at")?.map(display_date),"errorMessage":r.get::<_,String>("error_message")?,
        "updatesCount":r.get::<_,i64>("n")?,"postMortemId":r.get::<_,Option<i64>>("pm")?
    })))?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"check":check,"incidents":incidents}))
}

fn text<'a>(v: &'a Value, key: &str) -> &'a str {
    v[key].as_str().unwrap_or_default()
}
fn number(v: &Value, key: &str) -> i64 {
    v[key].as_i64().unwrap_or_default()
}

// The JSON a Go struct field decodes from: json.Unmarshal refuses any other type but null.
#[derive(Clone, Copy)]
enum Go {
    Text,
    Int,
    Float,
    Flag,
    Texts,
    Ints,
    Dict,
    Nested(&'static [(&'static str, Go)]),
}
fn json_kind(v: &Value) -> &'static str {
    match v {
        Value::Array(_) => "array",
        Value::String(_) => "string",
        Value::Bool(_) => "bool",
        Value::Object(_) => "object",
        _ => "number",
    }
}
// What json.Unmarshal says about the first field of `cfg` that does not fit its Go type.
fn unfit(cfg: &Value, fields: &[(&str, Go)], owner: &str) -> Option<String> {
    fields.iter().find_map(|&(key, kind)| {
        let field = format!("{owner}.{key}");
        let refuse = |v: &Value, ty: &str, at: &str| {
            let json = json_kind(v);
            let n = if ty == "int" && v.is_number() {
                format!(" {v}")
            } else {
                String::new()
            };
            // Go leaves "Go struct field" out when the path ends in an array index.
            let (what, sep) = match at {
                "" => ("Go struct field ", ""),
                at if at.bytes().all(|b| b.is_ascii_digit()) => ("", "."),
                _ => ("Go struct field ", "."),
            };
            format!("json: cannot unmarshal {json}{n} into {what}{field}{sep}{at} of type {ty}")
        };
        let item = |items: Vec<(String, &Value)>, ty: &str| {
            let fits = |v: &Value| {
                v.is_null()
                    || if ty == "int" {
                        v.is_i64()
                    } else {
                        v.is_string()
                    }
            };
            let bad = items.iter().find(|(_, v)| !fits(v));
            bad.map(|(at, v)| refuse(v, ty, at))
        };
        fn listed(a: &[Value]) -> Vec<(String, &Value)> {
            a.iter()
                .enumerate()
                .map(|(i, v)| (i.to_string(), v))
                .collect()
        }
        match (kind, &cfg[key]) {
            (_, Value::Null)
            | (Go::Text, Value::String(_))
            | (Go::Flag, Value::Bool(_))
            | (Go::Float, Value::Number(_)) => None,
            (Go::Int, v) if v.is_i64() => None,
            (Go::Texts, Value::Array(a)) => item(listed(a), "string"),
            (Go::Ints, Value::Array(a)) => item(listed(a), "int"),
            (Go::Dict, Value::Object(o)) => {
                item(o.iter().map(|(k, v)| (k.clone(), v)).collect(), "string")
            }
            (Go::Nested(inner), v @ Value::Object(_)) => unfit(v, inner, &field),
            (kind, v) => Some(refuse(
                v,
                match kind {
                    Go::Text => "string",
                    Go::Int => "int",
                    Go::Float => "float64",
                    Go::Flag => "bool",
                    Go::Texts => "[]string",
                    Go::Ints => "[]int",
                    Go::Dict => "map[string]string",
                    Go::Nested(_) => "struct",
                },
                "",
            )),
        }
    })
}
// What json.Unmarshal leaves in the Go struct, compared as reflect.DeepEqual would.
fn decoded(cfg: &Value, fields: &[(&str, Go)]) -> Value {
    let list = |v: &Value, item: fn(&Value) -> Value| {
        v.as_array()
            .map_or(Value::Null, |a| a.iter().map(item).collect())
    };
    let fields = fields.iter().map(|&(key, kind)| {
        let v = &cfg[key];
        let value = match kind {
            Go::Text => json!(v.as_str().unwrap_or_default()),
            Go::Int => json!(v.as_i64().unwrap_or_default()),
            Go::Float => json!(v.as_f64().unwrap_or_default()),
            Go::Flag => json!(v.as_bool().unwrap_or_default()),
            Go::Texts => list(v, |x| json!(x.as_str().unwrap_or_default())),
            Go::Ints => list(v, |x| json!(x.as_i64().unwrap_or_default())),
            Go::Dict => v.as_object().map_or(Value::Null, |o| {
                o.iter()
                    .map(|(k, x)| (k.clone(), json!(x.as_str().unwrap_or_default())))
                    .collect()
            }),
            Go::Nested(inner) => decoded(v, inner),
        };
        (key.to_owned(), value)
    });
    Value::Object(fields.collect())
}
// Gin answers 400 for a body that is not an object of these fields in their Go types.
fn bind(data: &[u8], fields: &[(&str, Go)]) -> Result<Value> {
    let input = match parse(data)? {
        Value::Null => json!({}),
        input => input,
    };
    if !input.is_object() || unfit(&input, fields, "").is_some() {
        return Err(invalid());
    }
    Ok(input)
}
fn named(input: &Value) -> Result<&str> {
    let name = text(input, "name").trim();
    if name.is_empty() {
        return Err(validation("Name is required."));
    }
    if name.len() > 200 {
        return Err(validation("Name must be 200 characters or fewer."));
    }
    Ok(name)
}

const CHECK: &[(&str, Go)] = &[
    ("name", Go::Text),
    ("checkType", Go::Text),
    ("enabled", Go::Flag),
    ("intervalSeconds", Go::Int),
    ("timeoutSeconds", Go::Int),
    ("failureThreshold", Go::Int),
];
fn check_type<'a>(id: i64, input: &'a Value, old: &'a Value) -> &'a str {
    text(if id == 0 { input } else { old }, "checkType")
}
fn valid_check(id: i64, input: &Value, old: &Value) -> Result<()> {
    let kind = check_type(id, input, old);
    let interval = number(input, "intervalSeconds");
    let timeout = number(input, "timeoutSeconds");
    let threshold = number(input, "failureThreshold");
    if !matches!(kind, "http" | "tcp" | "browser") {
        return Err(validation("Check type must be one of: http, tcp, browser."));
    }
    if !(30..=86400).contains(&interval) {
        return Err(validation(
            "Interval must be between 30 seconds and 24 hours.",
        ));
    }
    if !(1..=120).contains(&timeout) {
        return Err(validation("Timeout must be between 1 and 120 seconds."));
    }
    if !(1..=10).contains(&threshold) {
        return Err(validation("Failure threshold must be between 1 and 10."));
    }
    if id == 0 && input.get("config").is_none() {
        return Err(validation("Check configuration is required."));
    }
    let config = input.get("config").unwrap_or(&old["config"]);
    // A saved probe can predate Host validation: settings edits and pausing keep it.
    let resuming = old["enabled"] == false && input["enabled"] == true;
    let host = id == 0 || resuming || !worker::same_probe(&old["config"], config);
    worker::validate(kind, config, host)?;
    if kind == "browser" && id == 0 {
        runner::require_browser()?;
    }
    Ok(())
}
fn save_check(
    db: &Connection,
    id: i64,
    project: &str,
    input: &Value,
    old: &Value,
    name: &str,
) -> Result<()> {
    valid_check(id, input, old)?;
    let kind = check_type(id, input, old);
    let interval = number(input, "intervalSeconds");
    let timeout = number(input, "timeoutSeconds");
    let threshold = number(input, "failureThreshold");
    let config = input.get("config").unwrap_or(&old["config"]);
    let enabled = input["enabled"]
        .as_bool()
        .or(old["enabled"].as_bool())
        .unwrap_or(true);
    let at = now();
    if id == 0 {
        db.execute("INSERT INTO synthetic_checks(project_id,name,check_type,enabled,interval_seconds,timeout_seconds,config,failure_threshold,next_run_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?9,?9,?9)",
            params![project,name,kind,enabled,interval,timeout,config,threshold,at])?;
    } else {
        db.execute("UPDATE synthetic_checks SET name=?,enabled=?,interval_seconds=?,timeout_seconds=?,config=?,failure_threshold=?,updated_at=?7,next_run_at=?7 WHERE id=? AND project_id=?",params![name,enabled,interval,timeout,config,threshold,at,id,project])?;
        if !enabled && old["enabled"] == true {
            db.execute(
                "DELETE FROM check_runs WHERE check_id=? AND status='queued' AND claimed_by=''",
                [id],
            )?;
            db.execute(
                "UPDATE check_runs SET expires_at=created_at,status='claimed',claimed_at=coalesce(claimed_at,?) WHERE check_id=? AND claimed_by<>''",
                params![at, id],
            )?;
        }
    }
    Ok(())
}

// Go binds json.RawMessage as bytes. Its SQLite scanner cannot read TEXT into that type.
#[cfg(not(feature = "pgch"))]
fn notification_config(cfg: &Value) -> Vec<u8> {
    cfg.to_string().into_bytes()
}
// As text, because a bound JSON null would be an SQL one, which the column refuses.
#[cfg(feature = "pgch")]
fn notification_config(cfg: &Value) -> String {
    cfg.to_string()
}

fn resolve_rule(db: &Connection, old: &Value) -> Result<()> {
    let id = number(old, "id");
    let mut tokens = db
        .prepare("SELECT token FROM notification_rule_firing WHERE rule_id=?")?
        .query_map([id], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    if text(old, "ruleType").starts_with("slo_") {
        tokens.push(format!("slo:{}", number(&old["config"], "sloId")));
    }
    for token in tokens {
        paging::trigger(
            db,
            text(old, "projectId"),
            id,
            "",
            &json!({"DedupToken":token,"Recovered":true}),
        )?;
    }
    db.execute("DELETE FROM notification_rule_firing WHERE rule_id=?", [id])?;
    db.execute("DELETE FROM notification_rule_states WHERE rule_id=?", [id])?;
    Ok(())
}

fn edit(
    app: &App,
    c: &Call,
    p: &account::Project,
    user: &auth::Identity,
    (base, at, action): (&str, Option<i64>, &str),
) -> Result {
    let project = p.id.as_str();
    let uid = user.id;
    let id = at.unwrap_or(0);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut reset = false;
    // Go locks the monitor before its runs and pages, so both take the locks in one order.
    #[cfg(feature = "pgch")]
    if (base == RULES || base == CHECKS) && at.is_some() && action != "run" {
        tx.prepare(&format!(
            "SELECT id FROM {} WHERE project_id=? AND id=? FOR NO KEY UPDATE",
            table(base)
        ))?
        .exists(params![project, id])?;
    }
    if c.method == "DELETE" {
        let old = match find(&tx, base, project, id)? {
            None if base != CHECKS => return Ok(json!({"deleted":true})),
            Some(old) => old,
            None => one(&tx, base, project, id)?,
        };
        if base == RULES {
            resolve_rule(&tx, &old)?;
            reset = true;
        } else if base == CHECKS {
            let rule_ids=tx.prepare("SELECT id FROM notification_rules WHERE project_id=? AND rule_type='check_down'")?
                .query_map([project], |r| r.get::<_,i64>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
            for rule in rule_ids {
                paging::trigger(
                    &tx,
                    project,
                    rule,
                    "",
                    &json!({"DedupToken":format!("check:{id}"),"Recovered":true}),
                )?;
            }
        }
        tx.execute(
            &format!("DELETE FROM {} WHERE project_id=? AND id=?", table(base)),
            params![project, id],
        )?;
        tx.commit()?;
        drop(db);
        if reset {
            rules::clear(app, id)?;
        }
        return Ok(json!({"deleted":true}));
    }
    if action == "run" {
        let old = one(&tx, base, project, id)?;
        if old["checkType"] == "browser" {
            runner::require_browser()?;
        }
        worker::enqueue(&tx, project, id, text(&old, "checkType"))?;
        tx.commit()?;
        return Ok(json!({"queued":true}));
    }
    if action == "test" {
        let old = one(&tx, base, project, id)?;
        if old["channelType"] == "escalation" {
            paging::test_page(&tx, project, &old)?;
            tx.commit()?;
            ESCALATOR.notify();
            return Ok(json!({"success":true}));
        }
        drop(tx);
        drop(db);
        return delivery::test(&old);
    }
    let stored = |tx: &Connection| at.map_or(Ok(Value::Null), |id| one(tx, base, project, id));
    let mut answer = None;
    if action == "toggle" {
        let mut old = stored(&tx)?;
        let input = if c.body.trim_ascii().is_empty() {
            Value::Null
        } else {
            bind(&c.body, &[("enabled", Go::Flag)])?
        };
        let enabled = input["enabled"].as_bool().unwrap_or(old["enabled"] != true);
        if !enabled {
            resolve_rule(&tx, &old)?;
            reset = true;
        }
        tx.execute(
            "UPDATE notification_rules SET enabled=?,updated_at=? WHERE id=?",
            params![enabled, now(), id],
        )?;
        old["enabled"] = json!(enabled);
        answer = Some(old);
    } else if action == "snooze" {
        let input = bind(&c.body, &[("durationMinutes", Go::Int)])?;
        let mut old = stored(&tx)?;
        let mins = number(&input, "durationMinutes");
        let until = if mins <= 0 {
            None
        } else {
            Some(stamp(
                Utc::now()
                    .checked_add_signed(chrono::Duration::try_minutes(mins).ok_or_else(invalid)?)
                    .ok_or_else(invalid)?,
            ))
        };
        tx.execute(
            "UPDATE notification_rules SET snoozed_until=?,updated_at=? WHERE id=?",
            params![until, now(), id],
        )?;
        old["snoozedUntil"] = json!(until.map(display_date));
        answer = Some(old);
    } else if base == CHECKS {
        let input = bind(&c.body, CHECK)?;
        let old = stored(&tx)?;
        if user.kind != "session"
            && (if at.is_none() {
                input["checkType"] == "browser"
            } else {
                old["checkType"] == "browser" && input.get("config").is_some()
            })
        {
            return Err(err(
                403,
                "Browser probes run Playwright code on a runner. A person must write the test by hand, test it manually and review it before saving the probe in the dashboard.",
            ));
        }
        let name = named(&input)?;
        if at.is_none() {
            valid_check(0, &input, &Value::Null)?;
            ext::limit_check(&tx, p.org)?;
        }
        save_check(&tx, id, project, &input, &old, name)?;
    } else if base == CHANNELS {
        let input = bind(
            &gobind::finite(&c.body).unwrap_or_else(|| c.body.to_vec()),
            &[
                ("name", Go::Text),
                ("enabled", Go::Flag),
                ("channelType", Go::Text),
            ],
        )?;
        let name = named(&input)?;
        let kind = text(&input, "channelType");
        let raw = gobind::member(&c.body, "config");
        let cfg = &raw
            .as_deref()
            .and_then(|raw| crate::go_json::from_str(raw).ok())
            .unwrap_or_default();
        if kind == "escalation" {
            let policy = number(cfg, "policyId");
            if policy == 0 {
                return Err(validation("An escalation policy is required."));
            }
            if !tx.prepare("SELECT 1 FROM escalation_policies e JOIN projects p ON p.organization_id=e.organization_id WHERE p.id=? AND e.id=?")?.exists(params![project,policy])?{
                return Err(validation("Escalation policy not found in this project's organization."))
            }
        } else {
            adapters::validate(kind, &adapters::decode(kind, raw.as_deref())?)?;
        }
        if at.is_none() {
            let enabled = input["enabled"].as_bool().unwrap_or(true);
            tx.execute("INSERT INTO notification_channels(project_id,name,channel_type,config,enabled,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?7,?7)",params![project,name,kind,notification_config(cfg),enabled,uid,now()])?;
        } else {
            let old = stored(&tx)?;
            let enabled = input["enabled"]
                .as_bool()
                .or(old["enabled"].as_bool())
                .unwrap_or(true);
            tx.execute("UPDATE notification_channels SET name=?,channel_type=?,config=?,enabled=?,updated_at=? WHERE id=?",params![name,kind,notification_config(cfg),enabled,now(),id])?;
        }
    } else {
        let input = bind(
            &c.body,
            &[
                ("channelId", Go::Int),
                ("name", Go::Text),
                ("ruleType", Go::Text),
                ("cooldownMinutes", Go::Int),
                ("severity", Go::Text),
            ],
        )?;
        let name = named(&input)?;
        let kind = text(&input, "ruleType");
        if !rules::known(kind) {
            return Err(validation("Invalid rule type."));
        }
        let severity = text(&input, "severity");
        if !matches!(severity, "" | "info" | "critical" | "warning") {
            return Err(validation(
                "Severity must be critical, warning, info, or empty for auto.",
            ));
        }
        let old = stored(&tx)?;
        let channel = number(&input, "channelId");
        if find(&tx, CHANNELS, project, channel)?.is_none() {
            return Err(validation("Channel not found in this project."));
        }
        rules::validate(&tx, project, kind, input.get("config"))?;
        let cfg = &input["config"];
        let cooldown = number(&input, "cooldownMinutes");
        let cooldown = if cooldown <= 0 { 15 } else { cooldown };
        if at.is_none() {
            tx.execute("INSERT INTO notification_rules(project_id,name,channel_id,rule_type,config,severity,cooldown_minutes,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?9,?9)",params![project,name,channel,kind,notification_config(cfg),severity,cooldown,uid,now()])?;
        } else {
            if old["ruleType"] != kind
                || old["channelId"] != channel
                || !crate::go_json::same(&old["config"], cfg)
            {
                resolve_rule(&tx, &old)?;
                reset = true;
            }
            tx.execute("UPDATE notification_rules SET name=?,channel_id=?,rule_type=?,config=?,severity=?,cooldown_minutes=?,updated_at=? WHERE id=? AND project_id=?",params![name,channel,kind,notification_config(cfg),severity,cooldown,now(),id,project])?;
        }
    }
    let result = match answer {
        Some(old) => old,
        None => one(
            &tx,
            base,
            project,
            at.unwrap_or_else(|| tx.last_insert_rowid()),
        )?,
    };
    tx.commit()?;
    drop(db);
    if reset {
        rules::clear(app, id)?;
    }
    Ok(result)
}

pub fn handle(app: &App, c: &Call, p: &account::Project, user: &auth::Identity) -> Result {
    let (base, n, action, write) = route(c).ok_or_else(invalid)?;
    if write && p.readonly {
        return Err(err(403, "Access denied"));
    }
    let at = row_id(base, n)?;
    let id = at.unwrap_or(0);
    if write {
        return network::looked_up(|| edit(app, c, p, user, (base, at, action)));
    }
    if base == "synthetics/overview" || action == "series" {
        return aggregates(app, c, &p.id, id);
    }
    if action == "results" || base == "notification-history" {
        return history(app, c, &p.id, id);
    }
    let db = app.read()?;
    match base {
        "synthetics/open-count" => Ok(
            json!({"count":db.query_row("SELECT count(*) FROM synthetic_checks WHERE project_id=? AND enabled=true AND current_status='down'",[&p.id],|r|r.get::<_,i64>(0))?}),
        ),
        CHECKS if at.is_some() => get_check(&db, &p.id, id),
        _ => list(&db, base, &p.id),
    }
}

// SQLite folds only ASCII in LIKE and lower(), so an accented search is also tried as it was typed.
fn like_patterns(search: &str) -> Vec<String> {
    if search.is_empty() {
        return vec![];
    }
    let pattern = telemetry::like_pattern;
    if cfg!(any(feature = "pgch", feature = "duckdb")) {
        return vec![pattern(search)];
    }
    let lower = |c: char| c.to_lowercase().next().unwrap_or(c);
    let mut patterns = vec![pattern(&search.chars().map(lower).collect::<String>())];
    if search.chars().any(|c| !c.is_ascii() && lower(c) != c) {
        patterns.push(pattern(search));
    }
    patterns
}

fn history(app: &App, c: &Call, project: &str, id: i64) -> Result {
    let input: Value = parse(&c.body)?;
    let page = number(&input["pagination"], "page");
    let size = number(&input["pagination"], "pageSize");
    if page < 1 || !(1..=100).contains(&size) || page > i64::MAX / size {
        return Err(invalid());
    }
    let (from, to) = range(&input, id == 0)?;
    let status = text(&input, "status");
    if id > 0 && !matches!(status, "" | "up" | "down" | "missed") {
        return Err(err(400, "Invalid status filter"));
    }
    let patterns = if id > 0 {
        vec![]
    } else {
        like_patterns(text(&input, "search"))
    };
    let db = app.view(None)?;
    let (table, time) = if id > 0 {
        ("check_results", "recorded_at")
    } else {
        ("fired_notifications", "fired_at")
    };
    let mut condition = format!("{table} WHERE project_id=?1 AND {time} BETWEEN ?2 AND ?3");
    let mut args: Vec<&dyn telemetry::ToSql> = vec![&project, &from, &to];
    if id > 0 {
        condition.push_str(" AND (?4='' OR status=?4) AND check_id=?5");
        args.extend([&status as &dyn telemetry::ToSql, &id]);
    }
    for (i, pattern) in patterns.iter().enumerate() {
        let n = i + 4;
        let columns = ["rule_name", "channel_name", "subject"].map(|column| {
            if cfg!(feature = "pgch") {
                format!("{column} ILIKE ?{n}")
            } else if cfg!(feature = "duckdb") {
                format!("lower({column}) LIKE lower(?{n}) ESCAPE '\\'")
            } else {
                format!("lower({column}) LIKE ?{n} ESCAPE '\\'")
            }
        });
        condition += if i == 0 { " AND (" } else { " OR " };
        condition += &columns.join(" OR ");
        if i + 1 == patterns.len() {
            condition.push(')');
        }
        args.push(pattern);
    }
    let n = args.len();
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM {condition} ORDER BY {time} DESC LIMIT ?{} OFFSET ?{}",
        n + 1,
        n + 2
    ))?;
    let offset = (page - 1) * size;
    args.extend([&size as &dyn telemetry::ToSql, &offset]);
    let data: Vec<Value> = stmt.query_map(args.as_slice(),|r|{
        let s=|k:&str|r.get::<_,String>(k);
        let n=|k:&str|r.get::<_,i64>(k);
        Ok(if id>0{json!({"runId":n("run_id")?,"checkType":s("check_type")?,"recordedAt":display_date(s("recorded_at")?),"executedAt":display_date(s("executed_at")?),"status":s("status")?,"latencyMs":r.get::<_,f64>("latency_ms")?,"statusCode":n("status_code")?,"errorMessage":s("error_message")?,"executedBy":s("executed_by")?,"screenshotKey":s("screenshot_key")?,"outputKey":s("output_key")?,"tlsDaysRemaining":n("tls_days_remaining")?})}
        else{json!({"ruleId":n("rule_id")?,"ruleType":s("rule_type")?,"ruleName":s("rule_name")?,"channelType":s("channel_type")?,"channelName":s("channel_name")?,"severity":s("severity")?,"subject":s("subject")?,"body":s("body")?,"status":s("status")?,"errorMessage":s("error_message")?,"url":s("url")?,"createdAt":display_date(s("fired_at")?)})})
    })?.collect::<telemetry::Result<_>>()?;
    let found = data.len() as i64;
    // The last page tells the total, which a count of its own can miss by the rows arriving meanwhile.
    let total = if (found > 0 || page == 1) && found < size {
        offset + found
    } else {
        let count = format!("SELECT count(*) FROM {condition}");
        db.query_row(&count, &args[..n], |r| r.get::<_, i64>(0))?
    };
    Ok(
        json!({"data":data,"pagination":{"page":page,"pageSize":size,"total":total,"totalPages":(total+size-1)/size}}),
    )
}

fn range(input: &Value, history: bool) -> Result<(String, String)> {
    let now = Utc::now();
    let bound = |key: &str, fallback: DateTime<Utc>| match input.get(key) {
        None | Some(Value::Null) => Ok(stamp(fallback)),
        Some(Value::String(s)) if s.is_empty() => Ok(stamp(fallback)),
        Some(Value::String(s)) => gobind::time(s).map(stamp).map_err(|_| {
            err(
                400,
                &format!("Invalid {key}{}", if history { " format" } else { "" }),
            )
        }),
        _ => Err(invalid()),
    };
    let (start, end) = if history {
        (
            DateTime::UNIX_EPOCH,
            DateTime::from_timestamp(u32::MAX.into(), 0).unwrap(),
        )
    } else {
        (now - chrono::Duration::days(1), now)
    };
    Ok((bound("fromDate", start)?, bound("toDate", end)?))
}

fn aggregates(app: &App, c: &Call, project: &str, id: i64) -> Result {
    use gobind::Go::{Int, Text};
    let bound = match id {
        0 => gobind::bind(
            &c.body,
            "checkOverviewRequest",
            &[("fromDate", Text), ("toDate", Text)],
        ),
        _ => gobind::bind(
            &c.body,
            "checkSeriesRequest",
            &[
                ("fromDate", Text),
                ("toDate", Text),
                ("intervalMinutes", Int),
            ],
        ),
    };
    bound.map_err(|_| invalid())?;
    let input: Value = parse(&c.body)?;
    aggregate_range(app, &input, project, id)
}
fn aggregate_range(app: &App, input: &Value, project: &str, id: i64) -> Result {
    let (from, to) = range(input, false)?;
    let step = match number(input, "intervalMinutes") {
        n if n < 1 => 300,
        n => n.min(1440) * 60,
    };
    let grouping = if id > 0 {
        telemetry::bucket(step)
    } else {
        "check_id".to_owned()
    };
    let sql = format!(
        "SELECT {grouping} AS bucket,COUNT(*),
        CAST(SUM(CASE WHEN status='up' THEN 1 ELSE 0 END) AS BIGINT),
        CAST(SUM(CASE WHEN status='missed' THEN 1 ELSE 0 END) AS BIGINT),
        coalesce(avg(CASE WHEN status<>'missed' THEN latency_ms END),0),
        coalesce(max(CASE WHEN status<>'missed' THEN latency_ms END),0)
        FROM check_results WHERE project_id=? AND recorded_at BETWEEN ? AND ?
        AND (?=0 OR check_id=?) GROUP BY bucket ORDER BY bucket"
    );
    let mut groups = std::collections::BTreeMap::new();
    {
        let store = app.view(None)?;
        let mut stmt = store.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params![project, from, to, id, id])?;
        while let Some(r) = rows.next()? {
            let key: i64 = r.get(0)?;
            let total: i64 = r.get(1)?;
            let up: i64 = r.get(2)?;
            let missed: i64 = r.get(3)?;
            let avg = r.get::<_, f64>(4)?;
            let row = if id > 0 {
                json!({"bucket":DateTime::from_timestamp(key, 0).ok_or_else(invalid)?,"total":total,"up":up,
                    "missed":missed,"avgLatencyMs":avg,"maxLatencyMs":r.get::<_, f64>(5)?})
            } else {
                json!({"total":total,"up":up,"down":total - up - missed,"missed":missed,"avgLatencyMs":avg})
            };
            groups.insert(key, row);
        }
    }
    if id > 0 {
        return Ok(json!({"series":groups.into_values().collect::<Vec<_>>()}));
    }
    let mut data = list(&*app.read()?, CHECKS, project)?;
    for item in data["checks"].as_array_mut().unwrap() {
        item["aggregates"] = groups.remove(&number(item, "id")).unwrap_or(Value::Null);
    }
    Ok(data)
}

#[cfg(test)]
mod signal {
    use super::*;
    #[test]
    fn a_notified_worker_stops_waiting() {
        let signal = Signal(std::sync::Mutex::new(false), std::sync::Condvar::new());
        signal.notify();
        let at = Instant::now();
        signal.wait(Duration::from_secs(30));
        assert!(at.elapsed() < Duration::from_secs(5));
        let at = Instant::now();
        signal.wait(Duration::from_millis(50));
        assert!(at.elapsed() >= Duration::from_millis(50));
    }
}
