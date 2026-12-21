use super::*;
use chrono::Duration as Delta;
use std::collections::{BTreeMap, BTreeSet};
mod metric;
mod poll;
pub(crate) use poll::phrase;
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
pub fn known(kind: &str) -> bool {
    matches!(
        kind,
        "error_rate_threshold"
            | "endpoint_p95_threshold"
            | "endpoint_p99_threshold"
            | "apdex_drop"
            | "metric_threshold"
            | "metric_release_regression"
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
            | "check_down"
            | "slo_burn_rate"
            | "slo_budget_consumed"
    )
}
// `cfg` is None when the request has no config at all, which Go cannot decode.
pub fn validate(db: &Connection, p: &str, kind: &str, cfg: Option<&Value>) -> Result<()> {
    let fields: &[(&str, Go)] = match kind {
        "metric_release_regression" => &[
            ("metricName", Go::Text),
            ("aggregation", Go::Text),
            ("thresholdPercent", Go::Float),
            ("groupBy", Go::Texts),
        ],
        "metric_threshold" => &[
            ("aggregation", Go::Text),
            ("tags", Go::Dict),
            ("groupBy", Go::Texts),
        ],
        "slo_burn_rate" => &[
            ("sloId", Go::Int),
            ("longWindowMinutes", Go::Int),
            ("shortWindowMinutes", Go::Int),
            ("burnRateThreshold", Go::Float),
        ],
        "slo_budget_consumed" => &[("sloId", Go::Int), ("consumedPercent", Go::Float)],
        _ => return Ok(()),
    };
    let decodes = |v: &&Value| (v.is_null() || v.is_object()) && unfit(v, fields, "").is_none();
    let Some(cfg) = cfg.filter(decodes) else {
        return Err(validation("The rule configuration is not valid JSON."));
    };
    if kind.starts_with("metric_") {
        return metric::validate(kind, cfg);
    }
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
    } else if !(value(cfg, "consumedPercent") > 0. && value(cfg, "consumedPercent") <= 100.) {
        return Err(validation(
            "Budget consumed must be between 1 and 100 percent.",
        ));
    }
    let slo = number(cfg, "sloId");
    if slo < 1 {
        return Err(validation("Select an SLO."));
    }
    if !db
        .prepare("SELECT 1 FROM slos WHERE project_id=? AND id=?")?
        .exists(params![p, slo])?
    {
        return Err(validation("SLO not found in this project."));
    }
    Ok(())
}
// A rule's own cooldown, as opposed to one of its series or AI subjects.
const RULE: &str = "\0rule";
static IMPACT: std::sync::LazyLock<std::sync::Mutex<HashMap<i64, BTreeSet<String>>>> =
    std::sync::LazyLock::new(Default::default);

pub(crate) fn clear(app: &App, id: i64) -> Result<()> {
    app.issue_cooldowns
        .guard()
        .retain(|(rule, _), _| *rule != id);
    IMPACT.guard().remove(&id);
    Ok(())
}

fn cooldown_until(minutes: i64, since: DateTime<Utc>) -> Option<Instant> {
    let end = since.checked_add_signed(Delta::try_minutes(minutes.max(0))?)?;
    let left = (end - Utc::now()).to_std().ok()?;
    Instant::now().checked_add(left)
}

// Rule cooldowns survive restarts: the last delivered or queued notification of each rule still holds it.
fn seed(app: &App) -> Result<()> {
    let mut fired = BTreeMap::<i64, DateTime<Utc>>::new();
    let mut note = |rule: i64, at: String| {
        if let Ok(at) = date(&display_date(at)) {
            let last = fired.entry(rule).or_insert(at);
            *last = (*last).max(at);
        }
    };
    {
        let store = app.store()?;
        let mut stmt = store.prepare(
            "SELECT rule_id,max(fired_at) FROM fired_notifications WHERE status='sent' GROUP BY rule_id",
        )?;
        let mut rows = stmt.query(telemetry::params![])?;
        while let Some(r) = rows.next()? {
            note(r.get(0)?, r.get(1)?);
        }
    }
    let db = app.read()?;
    let mut stmt =
        db.prepare("SELECT rule_id,created_at FROM notification_outbox WHERE rule_id IS NOT NULL")?;
    let mut rows = stmt.query([])?;
    while let Some(r) = rows.next()? {
        note(r.get(0)?, r.get(1)?);
    }
    let mut stmt = db.prepare("SELECT id,cooldown_minutes FROM notification_rules")?;
    let mut rows = stmt.query([])?;
    let mut cooldowns = app.issue_cooldowns.guard();
    while let Some(r) = rows.next()? {
        let id: i64 = r.get(0)?;
        let minutes: i64 = r.get(1)?;
        if let Some(until) = fired.get(&id).and_then(|at| cooldown_until(minutes, *at)) {
            cooldowns.insert((id, RULE.to_owned()), until);
        }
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
    let db = app.read()?;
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
        self.alert(
            title.clone(),
            title,
            if critical { "critical" } else { "warning" },
            path,
            key,
            json!({}),
        )
    }
    // The fields mirror Go's message builders: the subject gets the project prefix, the headline is the body.
    fn alert(
        &self,
        subject: String,
        headline: String,
        severity: &str,
        path: &str,
        key: &str,
        fields: Value,
    ) -> Value {
        let severity = if self.severity.is_empty() {
            severity
        } else {
            &self.severity
        };
        let mut alert = json!({"ProjectName":self.project_name,"Headline":headline});
        if let Some(fields) = fields.as_object() {
            for (k, v) in fields {
                alert[k] = v.clone();
            }
        }
        json!({"Subject":format!("[{}] {subject}",self.project_name),"Body":headline,"Severity":severity,"URL":self.link(path),"RuleType":self.kind,"RuleName":self.name,"DedupToken":key,"Email":{"Template":"alert","Alert":alert}})
    }
    fn link(&self, path: &str) -> String {
        let separator = if path.contains('?') { '&' } else { '?' };
        format!(
            "{}{path}{separator}projectId={}",
            self.url_base(),
            self.project
        )
    }
    fn url_base(&self) -> String {
        env::var("APP_BASE_URL")
            .unwrap_or_default()
            .trim()
            .trim_end_matches('/')
            .to_owned()
    }
    fn per_series(&self) -> bool {
        self.kind.starts_with("ai_")
            || self.kind == "metric_release_regression"
            || (self.kind == "metric_threshold" && !array(&self.cfg, "groupBy").is_empty())
    }
    fn stateful(&self) -> bool {
        self.kind.starts_with("slo_")
    }
    fn enqueue(&self, db: &Connection, msg: &Value) -> Result<Option<delivery::PageHistory>> {
        if self.adapter == "escalation" {
            let (status, error) =
                match paging::trigger(db, &self.project, self.id, &self.config, msg)? {
                    paging::PageOutcome::Opened => ("sent", String::new()),
                    paging::PageOutcome::Deduped => ("deduped", String::new()),
                    paging::PageOutcome::MissingPolicy(reason) => ("failed", reason),
                    paging::PageOutcome::Recovered => return Ok(None),
                };
            return Ok(Some(delivery::PageHistory {
                rule: self.id,
                kind: self.kind.clone(),
                channel: self.channel.clone(),
                message: msg.clone(),
                status,
                error,
            }));
        }
        db.execute("INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,rule_id,project_id,channel_name,created_at) VALUES('rule',?,?,?,?,?,?,?,?4)",params![self.adapter,self.config,msg,now(),self.id,self.project,self.channel])?;
        Ok(None)
    }
    fn fire(&self, app: &App, mut msg: Value) -> Result<()> {
        let recovering = msg["Recovered"] == true;
        let token = if self.per_series() {
            text(&msg, "DedupToken")
        } else {
            RULE
        };
        let key = (self.id, token.to_owned());
        let cooling = |app: &App| -> Result<bool> {
            let mut cooldowns = app.issue_cooldowns.guard();
            cooldowns.retain(|_, until| *until > Instant::now());
            Ok(cooldowns.contains_key(&key))
        };
        if !recovering && (self.per_series() || self.stateful()) && cooling(app)? {
            return Ok(());
        }
        let cool = |app: &App| -> Result<()> {
            let until = Instant::now().checked_add(Duration::from_secs(
                (self.cooldown.max(0) as u64).saturating_mul(60),
            ));
            if let Some(until) = until {
                app.issue_cooldowns.guard().insert(key.clone(), until);
            }
            Ok(())
        };
        // AI rules hold their subject before dispatch, so a failing delivery retries once per cooldown.
        if !recovering && self.kind.starts_with("ai_") {
            cool(app)?;
        }
        let mut db = app.db()?;
        let tx = db.transaction()?;
        if self.stateful() {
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
        let history = self.enqueue(&tx, &msg)?;
        let failed = history.as_ref().is_some_and(|h| h.status == "failed");
        if failed {
            drop(tx);
        } else {
            tx.commit()?;
        }
        drop(db);
        super::wake();
        if let Some(history) = history {
            history.record(app, &self.project)?;
        }
        if !recovering && !failed && !self.kind.starts_with("ai_") {
            cool(app)?;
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
            let cost = value(call, "cost");
            let msg = match r.kind.as_str() {
                "ai_trace_cost"
                    if threshold > 0.
                        && cost >= threshold
                        && (matches!(text(&r.cfg, "traceName"), "" | "*")
                            || text(&r.cfg, "traceName") == name) =>
                {
                    let (cost, limit) = (price(cost), price(threshold));
                    r.alert(
                        format!("AI trace {name} cost {cost} exceeds {limit}"),
                        format!(
                            "The AI trace {name:?} cost {cost}, exceeding the threshold of {limit}."
                        ),
                        if value(call, "cost") >= threshold * 3. {
                            "critical"
                        } else {
                            "warning"
                        },
                        "/ai-traces?preset=60m",
                        name,
                        json!({"ScopeLabel":"AI trace","Scope":name,"Observed":cost,"Threshold":limit}),
                    )
                }
                "ai_conversation_cost" if threshold > 0. && !id.is_empty() && seen.insert(id) => {
                    let cost:f64=app.store()?.query_row("SELECT COALESCE(SUM(total_cost),0) FROM ai_traces_v2 WHERE project_id=? AND conversation_id=? AND recorded_at BETWEEN ? AND ?",telemetry::params![p,id,stamp(Utc::now()-Delta::days(1)),now()],|row|row.get(0))?;
                    if cost < threshold {
                        continue;
                    }
                    let severity = if cost >= threshold * 3. {
                        "critical"
                    } else {
                        "warning"
                    };
                    let (cost, limit) = (price(cost), price(threshold));
                    r.alert(
                        format!("AI conversation cost {cost} exceeds {limit}"),
                        format!(
                            "The AI conversation {id:?} has cost {cost} over the last 24 hours, exceeding the threshold of {limit}."
                        ),
                        severity,
                        "/ai-traces/conversations?preset=24h",
                        id,
                        json!({"ScopeLabel":"Conversation","Scope":id,"Observed":format!("{cost} in 24 hours"),"Threshold":limit}),
                    )
                }
                "ai_flagged_content" => {
                    let include = array(&r.cfg, "terms")
                        .iter()
                        .filter_map(Value::as_str)
                        .map(|x| x.trim().to_lowercase())
                        .filter(|x| !x.is_empty())
                        .collect::<BTreeSet<_>>();
                    let terms: Vec<_> = text(call, "terms")
                        .split(',')
                        .filter(|s| !s.is_empty() && (include.is_empty() || include.contains(*s)))
                        .collect();
                    if terms.is_empty() {
                        continue;
                    }
                    let list = terms.join(", ");
                    let user = text(call, "user");
                    let mut body = if id.is_empty() {
                        format!("An AI conversation matched flagged terms: {list}.")
                    } else {
                        format!("AI conversation {id:?} matched flagged terms: {list}.")
                    };
                    if !user.is_empty() {
                        body.push_str(&format!(" User: {user}."));
                    }
                    let subject = flagged_subject(id, name);
                    let mut msg = r.alert(
                        format!("AI conversation flagged: {list}"),
                        body,
                        "warning",
                        "/ai-traces/conversations?preset=24h&flagged=1",
                        subject,
                        json!({}),
                    );
                    msg["Email"] = json!({"Template":"ai_flagged","Flagged":{"ProjectName":r.project_name,"ConversationId":id,"UserId":user,"Terms":terms}});
                    msg
                }
                _ => continue,
            };
            r.fire(app, msg)?;
        }
    }
    Ok(())
}
// A flagged call without a conversation is deduplicated on its trace name, never with every other such call.
fn flagged_subject<'a>(conversation: &'a str, trace: &'a str) -> &'a str {
    if conversation.is_empty() {
        trace
    } else {
        conversation
    }
}
fn seconds(value: Option<String>, default: u64) -> u64 {
    value
        .and_then(|x| x.parse::<u64>().ok())
        .filter(|x| *x >= 5)
        .unwrap_or(default)
}
pub fn poll_seconds(key: &str, default: u64) -> u64 {
    seconds(env::var(key).ok(), default)
}
pub fn start(app: &Arc<App>) {
    if let Err(e) = seed(app) {
        monitoring::capture_error("failed to seed notification cooldowns", &e.1)
    }
    monitoring::log("Starting notification evaluator");
    let weak = Arc::downgrade(app);
    let secs = poll_seconds("NOTIFICATION_POLL_SECONDS", 60);
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(Duration::from_secs(secs));
            let Some(app) = weak.upgrade() else { break };
            crate::unwind::tick(|| {
                monitoring::task("notifications.evaluate", |t| match load(&app, None) {
                    Ok(rules) => {
                        if rules.is_empty() {
                            t.skip();
                        }
                        for rule in rules {
                            let cooling = || -> Result<bool> {
                                let mut cooldowns = app.issue_cooldowns.guard();
                                cooldowns.retain(|_, until| *until > Instant::now());
                                Ok(cooldowns.contains_key(&(rule.id, RULE.to_owned())))
                            };
                            if !rule.stateful() && !rule.per_series() && cooling().unwrap_or(false)
                            {
                                continue;
                            }
                            if let Err(e) = poll::evaluate(&app, &rule) {
                                monitoring::capture_error(
                                    &format!("notification evaluator error (rule={})", rule.id),
                                    &e.1,
                                )
                            }
                        }
                    }
                    Err(e) => {
                        monitoring::capture_error("failed to load polled notification rules", &e.1);
                    }
                })
            });
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn seeded_cooldown_runs_from_the_last_notification() {
        assert!(cooldown_until(15, Utc::now() - Delta::minutes(20)).is_none());
        let left = cooldown_until(15, Utc::now() - Delta::minutes(5)).unwrap() - Instant::now();
        assert!((590..=600).contains(&left.as_secs()));
        assert!(cooldown_until(0, Utc::now()).is_none());
    }
    #[test]
    fn poll_intervals_have_a_floor() {
        assert_eq!(seconds(Some("7".into()), 15), 7);
        assert_eq!(seconds(Some("4".into()), 15), 15);
        assert_eq!(seconds(Some("x".into()), 30), 30);
        assert_eq!(seconds(None, 30), 30);
    }
    #[test]
    fn flagged_calls_without_a_conversation_use_the_trace() {
        assert_eq!(flagged_subject("", "assistant"), "assistant");
        assert_eq!(flagged_subject("room", "assistant"), "room");
    }
}
