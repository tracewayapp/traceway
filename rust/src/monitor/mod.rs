use super::*;
#[cfg(feature = "pgch")]
use crate::remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;

mod delivery;
mod worker;
pub use worker::start;

const CHECKS: &str = "synthetics/checks";
const RULES: &str = "notification-rules";
const CHANNELS: &str = "notification-channels";

pub fn route(c: &Call) -> Option<(&str, i64, &str, bool)> {
    let path = c.path.as_str();
    let method = c.method.as_str();
    if matches!(
        (method, path),
        ("GET", "synthetics/open-count") | ("POST", "notification-history")
    ) {
        return Some((path, 0, "", false));
    }
    for base in [CHECKS, RULES, CHANNELS] {
        if path == base && matches!(method, "POST" | "GET") {
            return Some((base, 0, "", method == "POST"));
        }
        if let Some(tail) = path.strip_prefix(base).and_then(|s| s.strip_prefix('/')) {
            let (n, action) = tail.split_once('/').unwrap_or((tail, ""));
            let id = n.parse::<i64>().ok().filter(|x| *x > 0)?;
            let write = match (method, base, action) {
                ("GET", CHECKS, "") | ("POST", CHECKS, "results") => false,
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
fn list(db: &Connection, base: &str, project: &str) -> Result {
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM {} WHERE project_id=? ORDER BY id",
        table(base)
    ))?;
    let mut items = stmt
        .query_map([project], |r| row(r, base))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    if base == RULES {
        for rule in &mut items {
            let channel = one(db, CHANNELS, project, rule["channelId"].as_i64().unwrap())?;
            rule["channelType"] = channel["channelType"].clone();
            rule["channelName"] = channel["name"].clone();
        }
    }
    let key = match base {
        CHECKS => "checks",
        RULES => "rules",
        _ => "channels",
    };
    Ok(json!({key:items}))
}
fn get_check(db: &Connection, project: &str, id: i64) -> Result {
    let check = one(db, CHECKS, project, id)?;
    let mut statement=db.prepare("SELECT i.*, (SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id) n FROM check_incidents i WHERE project_id=? AND check_id=? ORDER BY started_at DESC LIMIT 100")?;
    let incidents=statement.query_map(params![project,id],|r|Ok(json!({
        "id":r.get::<_,i64>("id")?,"checkId":id,"projectId":project,
        "startedAt":display_date(r.get("started_at")?),"resolvedAt":r.get::<_,Option<String>>("resolved_at")?.map(display_date),
        "errorMessage":r.get::<_,String>("error_message")?,"title":r.get::<_,String>("title")?,
        "updatesCount":r.get::<_,i64>("n")?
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
    let kind = text(input, "checkType");
    if id != 0 && old["checkType"] != kind {
        return Err(validation("Check type cannot be changed."));
    }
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
    let config = &input["config"];
    worker::validate(kind, config)?;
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
                "DELETE FROM check_runs WHERE check_id=? AND status='queued'",
                [id],
            )?;
            db.execute(
                "UPDATE check_runs SET expires_at=? WHERE check_id=?",
                params![at, id],
            )?;
        }
    }
    Ok(())
}

fn edit(app: &App, c: &Call, project: &str, uid: i64) -> Result {
    let (base, id, action, _) = route(c).ok_or_else(invalid)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = if id > 0 {
        one(&tx, base, project, id)?
    } else {
        Value::Null
    };
    if c.method == "DELETE" {
        tx.execute(
            &format!("DELETE FROM {} WHERE project_id=? AND id=?", table(base)),
            params![project, id],
        )?;
        tx.commit()?;
        return Ok(json!({"deleted":true}));
    }
    if action == "run" {
        worker::enqueue(&tx, project, id, text(&old, "checkType"))?;
        tx.commit()?;
        return Ok(json!({"queued":true}));
    }
    if action == "test" {
        drop(tx);
        drop(db);
        return delivery::test(&old);
    }
    let input: Value = parse(&c.body)?;
    if !input.is_object() {
        return Err(invalid());
    }
    if action == "toggle" {
        let enabled = input["enabled"].as_bool().ok_or_else(invalid)?;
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
                if input["channelType"] != "webhook" {
                    return Err(validation("Unsupported channel type"));
                }
                if text(cfg, "url").is_empty() {
                    return Err(validation("webhook URL is required"));
                }
                let enabled = input["enabled"]
                    .as_bool()
                    .or(old["enabled"].as_bool())
                    .unwrap_or(true);
                if id == 0 {
                    tx.execute("INSERT INTO notification_channels(project_id,name,channel_type,config,enabled,created_by,created_at,updated_at) VALUES(?,?,'webhook',?,?,?,?6,?6)",params![project,name,cfg,enabled,uid,now()])?;
                } else {
                    tx.execute("UPDATE notification_channels SET name=?,config=?,enabled=?,updated_at=? WHERE id=? AND channel_type='webhook'",params![name,cfg,enabled,now(),id])?;
                }
            }
            RULES => {
                if input["ruleType"] != "check_down" {
                    return Err(validation("Unsupported rule type"));
                }
                let channel = number(&input, "channelId");
                let target = one(&tx, CHANNELS, project, channel)
                    .map_err(|_| validation("Channel not found"))?;
                if target["channelType"] != "webhook" {
                    return Err(validation("Unsupported channel type"));
                }
                let severity = text(&input, "severity");
                if !matches!(severity, "" | "info" | "critical" | "warning") {
                    return Err(validation(
                        "Severity must be critical, warning, info, or empty for auto.",
                    ));
                }
                let cooldown = number(&input, "cooldownMinutes");
                let cooldown = if cooldown <= 0 { 15 } else { cooldown };
                if id == 0 {
                    tx.execute("INSERT INTO notification_rules(project_id,name,channel_id,rule_type,config,severity,cooldown_minutes,created_by,created_at,updated_at) VALUES(?,?,?,'check_down',?,?,?,?,?8,?8)",params![project,name,channel,cfg,severity,cooldown,uid,now()])?;
                } else {
                    tx.execute("UPDATE notification_rules SET name=?,channel_id=?,config=?,severity=?,cooldown_minutes=?,updated_at=? WHERE id=? AND rule_type='check_down'",params![name,channel,cfg,severity,cooldown,now(),id])?;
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
    Ok(result)
}

pub fn handle(app: &App, c: &Call, p: &account::Project, user: &auth::Identity) -> Result {
    let (base, id, action, write) = route(c).ok_or_else(invalid)?;
    if write {
        return account::agent_write(app, c, p, user, if id == 0 { 201 } else { 200 }, || {
            if p.readonly {
                return Err(err(403, "Access denied"));
            }
            edit(app, c, &p.id, user.id)
        });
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

fn history(app: &App, c: &Call, project: &str, id: i64) -> Result {
    let input: Value = parse(&c.body)?;
    let page = number(&input["pagination"], "page");
    let size = number(&input["pagination"], "pageSize");
    if page < 1 || !(1..=100).contains(&size) || page > i64::MAX / size {
        return Err(invalid());
    }
    let from = stamp(date(text(&input, "fromDate"))?);
    let to = stamp(date(text(&input, "toDate"))?);
    let status = text(&input, "status");
    let db = app.store()?;
    let (table, time) = if id > 0 {
        ("check_results", "recorded_at")
    } else {
        ("fired_notifications", "fired_at")
    };
    let mut condition = format!(
        "{table} WHERE project_id=?1 AND {time} BETWEEN ?2 AND ?3 AND (?4='' OR status=?4)"
    );
    if id > 0 {
        condition.push_str(" AND check_id=?5")
    } else {
        condition.push_str(" AND ?5=0")
    }
    let total: i64 = db.query_row(
        &format!("SELECT count(*) FROM {condition}"),
        telemetry::params![project, from, to, status, id],
        |r| r.get(0),
    )?;
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM {condition} ORDER BY {time} DESC LIMIT ?6 OFFSET ?7"
    ))?;
    let data=stmt.query_map(telemetry::params![project,from,to,status,id,size,(page-1)*size],|r|{
        let s=|k:&str|r.get::<_,String>(k);
        let n=|k:&str|r.get::<_,i64>(k);
        Ok(if id>0{json!({"runId":n("run_id")?,"checkType":s("check_type")?,"recordedAt":display_date(s("recorded_at")?),"executedAt":display_date(s("executed_at")?),"status":s("status")?,"latencyMs":r.get::<_,f64>("latency_ms")?,"statusCode":n("status_code")?,"errorMessage":s("error_message")?,"executedBy":s("executed_by")?,"screenshotKey":s("screenshot_key")?,"outputKey":s("output_key")?,"tlsDaysRemaining":n("tls_days_remaining")?})}
        else{json!({"ruleId":n("rule_id")?,"ruleName":s("rule_name")?,"ruleType":s("rule_type")?,"channelName":s("channel_name")?,"channelType":s("channel_type")?,"severity":s("severity")?,"subject":s("subject")?,"body":s("body")?,"status":s("status")?,"errorMessage":s("error_message")?,"url":s("url")?,"createdAt":display_date(s("fired_at")?)})})
    })?.collect::<telemetry::Result<Vec<_>>>()?;
    Ok(
        json!({"data":data,"pagination":{"page":page,"pageSize":size,"total":total,"totalPages":(total+size-1)/size}}),
    )
}
