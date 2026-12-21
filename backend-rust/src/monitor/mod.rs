pub mod status;
use super::*;
#[cfg(feature = "pgch")]
use crate::remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;

mod adapters;
mod delivery;
mod events;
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
        if let Ok(mut woken) = self.0.lock() {
            *woken = true;
            self.1.notify_all();
        }
    }
    pub fn wait(&self, timeout: Duration) {
        let Ok(woken) = self.0.lock() else { return };
        if let Ok((mut woken, _)) = self.1.wait_timeout_while(woken, timeout, |woken| !*woken) {
            *woken = false;
        }
    }
}
pub(crate) fn wake() {
    OUTBOX.notify();
    ESCALATOR.notify();
}

const CHECKS: &str = "synthetics/checks";
const RULES: &str = "notification-rules";
const CHANNELS: &str = "notification-channels";

pub fn route(c: &Call) -> Option<(&str, i64, &str, bool)> {
    let path = c.path.as_str();
    let method = c.method.as_str();
    if matches!(
        (method, path),
        ("GET", "synthetics/open-count") | ("POST", "notification-history" | "synthetics/overview")
    ) {
        return Some((path, 0, "", false));
    }
    for base in [CHECKS, RULES, CHANNELS] {
        if path == base && matches!(method, "POST" | "GET") {
            return Some((base, 0, "", method == "POST"));
        }
        if let Some(tail) = path.strip_prefix(base).and_then(|s| s.strip_prefix('/')) {
            let (n, action) = tail.split_once('/').unwrap_or((tail, ""));
            let id = n.parse::<i64>().ok().filter(|x| *x > 0).unwrap_or(-1);
            let write = match (method, base, action) {
                ("GET", CHECKS, "") | ("POST", CHECKS, "results" | "series") => false,
                ("PUT" | "DELETE", _, "")
                | ("POST", CHECKS, "run")
                | ("POST", CHANNELS, "test")
                | ("POST", RULES, "toggle" | "snooze") => true,
                _ => return None,
            };
            return Some((base, id, action, write));
        }
    }
    None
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
    let mut value = json!({"id":n("id")?,"projectId":s("project_id")?,"name":s("name")?,
        "enabled":r.get::<_,bool>("enabled")?,"config":r.get::<_,Value>("config")?,
        "createdAt":date("created_at")?,"updatedAt":date("updated_at")?});
    let additional = match base {
        CHECKS => json!({"checkType":s("check_type")?,"currentStatus":s("current_status")?,
            "intervalSeconds":n("interval_seconds")?,"timeoutSeconds":n("timeout_seconds")?,
            "failureThreshold":n("failure_threshold")?,"consecutiveFailures":n("consecutive_failures")?,
            "lastRunAt":date("last_run_at")?,"lastStateChangeAt":date("last_state_change_at")?,"nextRunAt":date("next_run_at")?}),
        RULES => {
            json!({"channelId":n("channel_id")?,"ruleType":s("rule_type")?,"cooldownMinutes":n("cooldown_minutes")?,
            "severity":s("severity")?,"snoozedUntil":date("snoozed_until")?,"createdBy":r.get::<_,Option<i64>>("created_by")?})
        }
        _ => {
            json!({"channelType":s("channel_type")?,"createdBy":r.get::<_,Option<i64>>("created_by")?})
        }
    };
    value
        .as_object_mut()
        .unwrap()
        .extend(additional.as_object().unwrap().clone());
    Ok(value)
}
fn one(db: &Connection, base: &str, project: &str, id: i64) -> Result {
    db.query_row(
        &format!("SELECT * FROM {} WHERE project_id=? AND id=?", table(base)),
        params![project, id],
        |r| row(r, base),
    )
    .optional()?
    .ok_or(err(404, "Not found"))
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
                item["channelType"] = json!(r.get::<_, String>("channel_type")?);
                item["channelName"] = json!(r.get::<_, String>("channel_name")?);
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
    let mut statement=db.prepare("SELECT i.*, (SELECT id FROM post_mortems p WHERE p.incident_id=i.id AND p.project_id=i.project_id) pm, (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) n FROM check_incidents i WHERE project_id=? AND check_id=? ORDER BY started_at DESC LIMIT 100")?;
    let incidents=statement.query_map(params![project,id],|r|Ok(json!({
        "id":r.get::<_,i64>("id")?,"checkId":id,"projectId":project,
        "startedAt":display_date(r.get("started_at")?),"resolvedAt":r.get::<_,Option<String>>("resolved_at")?.map(display_date),
        "errorMessage":r.get::<_,String>("error_message")?,"title":r.get::<_,String>("title")?,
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

fn save_check(
    db: &Connection,
    id: i64,
    project: &str,
    input: &Value,
    old: &Value,
    name: &str,
) -> Result<()> {
    let kind = if id == 0 {
        text(input, "checkType")
    } else {
        text(old, "checkType")
    };
    let interval = number(input, "intervalSeconds");
    let timeout = number(input, "timeoutSeconds");
    let threshold = number(input, "failureThreshold");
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
    let config = input.get("config").unwrap_or(&old["config"]);
    worker::validate(kind, config)?;
    if kind == "browser" && id == 0 {
        runner::require_browser()?;
    }
    let enabled = input["enabled"]
        .as_bool()
        .or(old["enabled"].as_bool())
        .unwrap_or(true);
    let at = now();
    if id == 0 {
        db.execute("INSERT INTO synthetic_checks(project_id,name,check_type,enabled,interval_seconds,timeout_seconds,config,failure_threshold,next_run_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?9,?9,?9)",
            params![project,name,kind,enabled,interval,timeout,config,threshold,at])?;
    } else {
        db.execute("UPDATE synthetic_checks SET name=?,enabled=?,interval_seconds=?,timeout_seconds=?,config=?,failure_threshold=?,updated_at=? WHERE id=? AND project_id=?",params![name,enabled,interval,timeout,config,threshold,at,id,project])?;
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
#[cfg(feature = "pgch")]
fn notification_config(cfg: &Value) -> &Value {
    cfg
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

fn edit(app: &App, c: &Call, project: &str, user: &auth::Identity) -> Result {
    let uid = user.id;
    let (base, id, action, _) = route(c).ok_or_else(invalid)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut reset = false;
    #[cfg(feature = "pgch")]
    if base == RULES && id > 0 {
        tx.prepare(
            "SELECT id FROM notification_rules WHERE project_id=? AND id=? FOR NO KEY UPDATE",
        )?
        .exists(params![project, id])?;
    }
    let old = if id > 0 {
        one(&tx, base, project, id)?
    } else {
        Value::Null
    };
    if c.method == "DELETE" {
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
        if reset {
            rules::clear(app, id)?;
        }
        return Ok(json!({"deleted":true}));
    }
    if action == "run" {
        if old["checkType"] == "browser" {
            runner::require_browser()?;
        }
        worker::enqueue(&tx, project, id, text(&old, "checkType"))?;
        tx.commit()?;
        return Ok(json!({"queued":true}));
    }
    if action == "test" {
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
    let input: Value = parse(&c.body)?;
    if base == CHECKS
        && user.kind != "session"
        && (if id == 0 {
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
    if !input.is_object() {
        return Err(invalid());
    }
    if action == "toggle" {
        let enabled = input["enabled"].as_bool().ok_or_else(invalid)?;
        if !enabled {
            resolve_rule(&tx, &old)?;
            reset = true;
        }
        tx.execute(
            "UPDATE notification_rules SET enabled=?,updated_at=? WHERE id=?",
            params![enabled, now(), id],
        )?;
    } else if action == "snooze" {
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
    } else {
        let name = text(&input, "name").trim();
        if name.is_empty() {
            return Err(validation("Name is required."));
        }
        if name.len() > 200 {
            return Err(validation("Name must be 200 characters or fewer."));
        }
        let cfg = &input["config"];
        match base {
            CHECKS => save_check(&tx, id, project, &input, &old, name)?,
            CHANNELS => {
                let kind = text(&input, "channelType");
                adapters::validate(kind, cfg)?;
                if kind=="escalation" && !tx.prepare("SELECT 1 FROM escalation_policies e JOIN projects p ON p.organization_id=e.organization_id WHERE p.id=? AND e.id=?")?.exists(params![project,number(cfg,"policyId")])?{
                    return Err(validation("Escalation policy not found"))
                }
                if id == 0 {
                    tx.execute("INSERT INTO notification_channels(project_id,name,channel_type,config,enabled,created_by,created_at,updated_at) VALUES(?,?,?,?,true,?,?6,?6)",params![project,name,kind,notification_config(cfg),uid,now()])?;
                } else {
                    let enabled = input["enabled"]
                        .as_bool()
                        .or(old["enabled"].as_bool())
                        .unwrap_or(true);
                    tx.execute("UPDATE notification_channels SET name=?,channel_type=?,config=?,enabled=?,updated_at=? WHERE id=?",params![name,kind,notification_config(cfg),enabled,now(),id])?;
                }
            }
            RULES => {
                let kind = text(&input, "ruleType");
                rules::validate(&tx, project, kind, cfg)?;
                let channel = number(&input, "channelId");
                let target = one(&tx, CHANNELS, project, channel)
                    .map_err(|_| validation("Channel not found"))?;
                adapters::validate(text(&target, "channelType"), &target["config"])?;
                let severity = text(&input, "severity");
                if !matches!(severity, "" | "info" | "critical" | "warning") {
                    return Err(validation(
                        "Severity must be critical, warning, info, or empty for auto.",
                    ));
                }
                let cooldown = number(&input, "cooldownMinutes");
                let cooldown = if cooldown <= 0 { 15 } else { cooldown };
                if id == 0 {
                    tx.execute("INSERT INTO notification_rules(project_id,name,channel_id,rule_type,config,severity,cooldown_minutes,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?9,?9)",params![project,name,channel,kind,notification_config(cfg),severity,cooldown,uid,now()])?;
                } else {
                    if old["ruleType"] != kind
                        || old["channelId"] != channel
                        || old["config"] != *cfg
                    {
                        resolve_rule(&tx, &old)?;
                        reset = true;
                    }
                    tx.execute("UPDATE notification_rules SET name=?,channel_id=?,rule_type=?,config=?,severity=?,cooldown_minutes=?,updated_at=? WHERE id=? AND project_id=?",params![name,channel,kind,notification_config(cfg),severity,cooldown,now(),id,project])?;
                }
            }
            _ => return Err(invalid()),
        }
    }
    let result = one(
        &tx,
        base,
        project,
        if id == 0 { tx.last_insert_rowid() } else { id },
    )?;
    tx.commit()?;
    drop(db);
    if reset {
        rules::clear(app, id)?;
    }
    Ok(result)
}

pub fn handle(app: &App, c: &Call, p: &account::Project, user: &auth::Identity) -> Result {
    let (base, id, action, write) = route(c).ok_or_else(invalid)?;
    if write && p.readonly {
        return Err(err(403, "Access denied"));
    }
    if id < 0 {
        return Err(invalid());
    }
    if write {
        return edit(app, c, &p.id, user);
    }
    if base == "synthetics/overview" || action == "series" {
        return aggregates(app, c, &p.id, id);
    }
    if action == "results" || base == "notification-history" {
        return history(app, c, &p.id, id);
    }
    let db = app.db()?;
    match base {
        "synthetics/open-count" => Ok(
            json!({"count":db.query_row("SELECT count(*) FROM synthetic_checks WHERE project_id=? AND enabled=true AND current_status='down'",[&p.id],|r|r.get::<_,i64>(0))?}),
        ),
        CHECKS if id > 0 => get_check(&db, &p.id, id),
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
    let db = app.store()?;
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
    let total: i64 = db.query_row(
        &format!("SELECT count(*) FROM {condition}"),
        args.as_slice(),
        |r| r.get(0),
    )?;
    let n = args.len();
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM {condition} ORDER BY {time} DESC LIMIT ?{} OFFSET ?{}",
        n + 1,
        n + 2
    ))?;
    let offset = (page - 1) * size;
    args.extend([&size as &dyn telemetry::ToSql, &offset]);
    let data=stmt.query_map(args.as_slice(),|r|{
        let s=|k:&str|r.get::<_,String>(k);
        let n=|k:&str|r.get::<_,i64>(k);
        Ok(if id>0{json!({"runId":n("run_id")?,"checkType":s("check_type")?,"recordedAt":display_date(s("recorded_at")?),"executedAt":display_date(s("executed_at")?),"status":s("status")?,"latencyMs":r.get::<_,f64>("latency_ms")?,"statusCode":n("status_code")?,"errorMessage":s("error_message")?,"executedBy":s("executed_by")?,"screenshotKey":s("screenshot_key")?,"outputKey":s("output_key")?,"tlsDaysRemaining":n("tls_days_remaining")?})}
        else{json!({"ruleId":n("rule_id")?,"ruleName":s("rule_name")?,"ruleType":s("rule_type")?,"channelName":s("channel_name")?,"channelType":s("channel_type")?,"severity":s("severity")?,"subject":s("subject")?,"body":s("body")?,"status":s("status")?,"errorMessage":s("error_message")?,"url":s("url")?,"createdAt":display_date(s("fired_at")?)})})
    })?.collect::<telemetry::Result<Vec<_>>>()?;
    Ok(
        json!({"data":data,"pagination":{"page":page,"pageSize":size,"total":total,"totalPages":(total+size-1)/size}}),
    )
}

fn range(input: &Value, history: bool) -> Result<(String, String)> {
    let now = Utc::now();
    let bound = |key: &str, fallback: DateTime<Utc>| match input.get(key) {
        None | Some(Value::Null) => Ok(stamp(fallback)),
        Some(Value::String(s)) if s.is_empty() => Ok(stamp(fallback)),
        Some(Value::String(s)) => date(s).map(stamp).map_err(|_| {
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
        let store = app.store()?;
        let mut stmt = store.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params![project, from, to, id, id])?;
        while let Some(r) = rows.next()? {
            let key: i64 = r.get(0)?;
            let total: i64 = r.get(1)?;
            let up: i64 = r.get(2)?;
            let missed: i64 = r.get(3)?;
            let mut row =
                json!({"total":total,"up":up,"missed":missed,"avgLatencyMs":r.get::<_,f64>(4)?});
            if id > 0 {
                row["bucket"] = json!(DateTime::from_timestamp(key, 0).ok_or_else(invalid)?);
                row["maxLatencyMs"] = json!(r.get::<_, f64>(5)?);
            } else {
                row["down"] = json!(total - up - missed);
            }
            groups.insert(key, row);
        }
    }
    if id > 0 {
        return Ok(json!({"series":groups.into_values().collect::<Vec<_>>()}));
    }
    let mut data = list(&*app.db()?, CHECKS, project)?;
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
