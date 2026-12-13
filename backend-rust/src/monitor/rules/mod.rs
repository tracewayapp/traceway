use super::*;
use chrono::Duration as Delta;
use std::collections::{BTreeMap, BTreeSet};
mod metric;
mod poll;
mod series;

fn value(cfg: &Value, k: &str) -> f64 {
    cfg[k].as_f64().unwrap_or_default()
}
fn positive(cfg: &Value, k: &str, default: i64) -> i64 {
    cfg[k].as_i64().filter(|n| *n > 0).unwrap_or(default)
}
fn array<'a>(cfg: &'a Value, k: &str) -> &'a [Value] {
    cfg[k].as_array().map(Vec::as_slice).unwrap_or_default()
}
pub fn validate(db: &Connection, p: &str, kind: &str, cfg: &Value) -> Result<()> {
    match kind {
        "slo_burn_rate" | "slo_budget_consumed" => {
            if kind == "slo_burn_rate" {
                let long = number(cfg, "longWindowMinutes");
                if !(5..=10080).contains(&long) {
                    return Err(validation(
                        "Long window must be between 5 minutes and 7 days.",
                    ));
                }
                if !(1..long).contains(&number(cfg, "shortWindowMinutes")) {
                    return Err(validation(
                        "Short window must be at least 1 minute and shorter than the long window.",
                    ));
                }
                if value(cfg, "burnRateThreshold") <= 0. {
                    return Err(validation("Burn rate threshold must be above 0."));
                }
            } else if !(value(cfg, "consumedPercent") > 0. && value(cfg, "consumedPercent") <= 100.)
            {
                return Err(validation(
                    "Budget consumed must be between 1 and 100 percent.",
                ));
            }
            if !db
                .prepare("SELECT 1 FROM slos WHERE project_id=? AND id=?")?
                .exists(params![p, number(cfg, "sloId")])?
            {
                return Err(validation("SLO not found."));
            }
        }
        "metric_threshold" | "metric_release_regression" => metric::validate(kind, cfg)?,
        "error_rate_threshold"
        | "endpoint_p95_threshold"
        | "endpoint_p99_threshold"
        | "apdex_drop"
        | "no_data"
        | "error_count_threshold"
        | "task_duration_threshold"
        | "task_failure_rate"
        | "throughput_drop"
        | "endpoint_error_rate"
        | "new_error"
        | "error_regression"
        | "impact_score_critical"
        | "impact_score_high"
        | "impact_score_medium"
        | "ai_trace_cost"
        | "ai_conversation_cost"
        | "ai_flagged_content"
        | "check_down" => (),
        _ => return Err(validation("Unsupported rule type")),
    }
    Ok(())
}
struct Rule {
    id: i64,
    project: String,
    kind: String,
    name: String,
    severity: String,
    cooldown: i64,
    cfg: Value,
    adapter: String,
    config: String,
    channel: String,
    project_name: String,
    revision: String,
}
fn load(app: &App, p: Option<&str>) -> Result<Vec<Rule>> {
    let filter = if p.is_some() {
        "r.project_id=?2 AND r.rule_type IN ('ai_trace_cost','ai_conversation_cost','ai_flagged_content')"
    } else {
        "r.rule_type NOT IN ('ai_trace_cost','ai_conversation_cost','ai_flagged_content','check_down','new_error','error_regression')"
    };
    let db = app.db()?;
    let mut stmt=db.prepare(&format!("SELECT r.id,r.project_id,r.rule_type,r.name,r.severity,r.cooldown_minutes,r.config,c.channel_type,CAST(c.config AS TEXT),c.name,p.name,r.updated_at FROM notification_rules r JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id JOIN projects p ON p.id=r.project_id WHERE r.enabled=true AND c.enabled=true AND (r.snoozed_until IS NULL OR r.snoozed_until<=?1) AND {filter} ORDER BY r.id"))?;
    let mut rows = if let Some(project) = p {
        stmt.query(params![now(), project])?
    } else {
        stmt.query([now()])?
    };
    let mut rules = vec![];
    while let Some(r) = rows.next()? {
        rules.push(Rule {
            id: r.get(0)?,
            project: r.get(1)?,
            kind: r.get(2)?,
            name: r.get(3)?,
            severity: r.get(4)?,
            cooldown: r.get(5)?,
            cfg: r.get(6)?,
            adapter: r.get(7)?,
            config: r.get(8)?,
            channel: r.get(9)?,
            project_name: r.get(10)?,
            revision: r.get(11)?,
        })
    }
    Ok(rules)
}
impl Rule {
    fn message(&self, title: String, path: &str, key: &str, critical: bool) -> Value {
        let severity = if !self.severity.is_empty() {
            &self.severity
        } else if critical {
            "critical"
        } else {
            "warning"
        };
        let separator = if path.contains('?') { '&' } else { '?' };
        let url = format!(
            "{}{path}{separator}projectId={}",
            self.url_base(),
            self.project
        );
        json!({"Subject":format!("[{}] {title}",self.project_name),"Body":title,"Severity":severity,"URL":url,"RuleType":self.kind,"RuleName":self.name,"DedupToken":key,"Email":{"Template":"alert","Alert":{"ProjectName":self.project_name,"Headline":title}}})
    }
    fn url_base(&self) -> String {
        env::var("APP_BASE_URL")
            .unwrap_or_default()
            .trim_end_matches('/')
            .to_owned()
    }
    fn enqueue(&self, db: &Connection, msg: &Value) -> Result<()> {
        if self.adapter == "escalation" {
            paging::trigger(db, &self.project, self.id, &self.config, msg)?;
            return Ok(());
        }
        db.execute("INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,rule_id,project_id,channel_name,created_at) VALUES('rule',?,?,?,?,?,?,?,?4)",params![self.adapter,self.config,msg,now(),self.id,self.project,self.channel])?;
        Ok(())
    }
    fn fire(&self, app: &App, mut msg: Value) -> Result<()> {
        let key = (self.id, text(&msg, "DedupToken").to_owned());
        let recovering = msg["Recovered"] == true;
        let mut cooldowns = app.issue_cooldowns.lock().map_err(internal)?;
        cooldowns.retain(|_, until| *until > Instant::now());
        if !recovering && cooldowns.contains_key(&key) {
            return Ok(());
        }
        let mut db = app.db()?;
        let tx = db.transaction()?;
        if self.kind.starts_with("slo_") {
            let at = now();
            let changed = if recovering {
                tx.execute("UPDATE notification_rule_states SET firing=false,since=NULL,updated_at=? WHERE rule_id=? AND firing=true",params![at,self.id])?
            } else {
                tx.execute("INSERT INTO notification_rule_states(rule_id,firing,since,updated_at) VALUES(?,true,?,?) ON CONFLICT(rule_id) DO UPDATE SET firing=true,since=excluded.since,updated_at=excluded.updated_at WHERE notification_rule_states.firing=false",params![self.id,at,at])?
            };
            if changed == 0 {
                return Ok(());
            }
        }
        if recovering {
            msg["Severity"] = json!("info")
        }
        self.enqueue(&tx, &msg)?;
        tx.commit()?;
        if !recovering
            && let Some(until) = Instant::now().checked_add(Duration::from_secs(
                (self.cooldown.max(0) as u64).saturating_mul(60),
            ))
        {
            cooldowns.insert(key, until);
        }
        Ok(())
    }
}

fn price(v: f64) -> String {
    if v < 0.01 {
        format!("${v:.4}")
    } else {
        format!("${v:.2}")
    }
}
pub fn ai(app: &App, p: &str, calls: Vec<Value>) -> Result<()> {
    if calls.is_empty() {
        return Ok(());
    }
    for r in load(app, Some(p))? {
        let threshold = value(&r.cfg, "thresholdCost");
        let mut seen = BTreeSet::new();
        for call in &calls {
            let id = text(call, "conversation");
            let name = text(call, "name");
            let path = format!(
                "/ai-traces/conversations/{}",
                url::form_urlencoded::byte_serialize(id.as_bytes()).collect::<String>()
            );
            let cost = value(call, "cost");
            let msg = match r.kind.as_str() {
                "ai_trace_cost"
                    if threshold > 0.
                        && cost >= threshold
                        && (matches!(text(&r.cfg, "traceName"), "" | "*")
                            || text(&r.cfg, "traceName") == name) =>
                {
                    r.message(
                        format!(
                            "AI trace {name} cost {} exceeds {}",
                            price(cost),
                            price(threshold)
                        ),
                        "/ai-traces",
                        name,
                        cost >= threshold * 3.,
                    )
                }
                "ai_conversation_cost" if threshold > 0. && !id.is_empty() && seen.insert(id) => {
                    let cost:f64=app.store()?.query_row("SELECT COALESCE(SUM(total_cost),0) FROM ai_traces_v2 WHERE project_id=? AND conversation_id=? AND recorded_at BETWEEN ? AND ?",telemetry::params![p,id,stamp(Utc::now()-Delta::days(1)),now()],|row|row.get(0))?;
                    if cost < threshold {
                        continue;
                    }
                    r.message(
                        format!(
                            "AI conversation cost {} exceeds {}",
                            price(cost),
                            price(threshold)
                        ),
                        &path,
                        id,
                        cost >= threshold * 3.,
                    )
                }
                "ai_flagged_content" => {
                    let include = array(&r.cfg, "terms");
                    let terms: Vec<_> = text(call, "terms")
                        .split(',')
                        .filter(|s| {
                            !s.is_empty()
                                && (include.is_empty()
                                    || include
                                        .iter()
                                        .filter_map(Value::as_str)
                                        .any(|x| x.trim().eq_ignore_ascii_case(s)))
                        })
                        .collect();
                    if terms.is_empty() {
                        continue;
                    }
                    let mut msg = r.message(
                        format!("AI conversation flagged: {}", terms.join(", ")),
                        &path,
                        id,
                        false,
                    );
                    msg["Email"] = json!({"Template":"ai_flagged","Flagged":{"ProjectName":r.project_name,"ConversationId":id,"UserId":call["user"],"Terms":terms}});
                    msg
                }
                _ => continue,
            };
            r.fire(app, msg)?;
        }
    }
    Ok(())
}
pub fn start(app: &Arc<App>) {
    let weak = Arc::downgrade(app);
    let secs = env::var("NOTIFICATION_POLL_SECONDS")
        .ok()
        .and_then(|x| x.parse::<u64>().ok())
        .filter(|x| *x >= 5)
        .unwrap_or(60);
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(Duration::from_secs(secs));
            let Some(app) = weak.upgrade() else { break };
            match load(&app, None) {
                Ok(rules) => {
                    for rule in rules {
                        if let Err(e) = poll::evaluate(&app, &rule) {
                            eprintln!("notification rule {} failed: {e:?}", rule.id)
                        }
                    }
                }
                Err(e) => eprintln!("failed to load notification rules: {e:?}"),
            }
        }
    });
}
