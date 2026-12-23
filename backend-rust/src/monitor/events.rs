use super::*;
use std::cell::RefCell;
use std::collections::BTreeMap;

pub struct Events<'a> {
    counts: RefCell<BTreeMap<String, i64>>,
    upload: &'a ext::Upload,
}

impl<'a> Events<'a> {
    pub fn new(upload: &'a ext::Upload) -> Self {
        Self {
            counts: Default::default(),
            upload,
        }
    }
    /// Whether the plan still stores exceptions.
    pub fn allowed(&self) -> bool {
        self.upload.allowed.exceptions
    }
    pub fn add(&self, hash: String, stack: &str, version: &str, message: bool) {
        self.upload.exception(&hash, stack, version, message);
        *self.counts.borrow_mut().entry(hash).or_default() += 1
    }
    pub fn publish(self, app: &App, project: &str) {
        let counts = self.counts.into_inner();
        if counts.is_empty() {
            return;
        }
        // The export has already committed. A failed alert must not cause the SDK to replay it.
        if app.late_events.waiting.guard().behind {
            return app.late_events.add(project, counts);
        }
        let rules = app.lookup().and_then(|db| rules(&db, project));
        if matches!(&rules, Err(e) if e.2.is_some()) {
            return app.late_events.add(project, counts);
        }
        report(rules.and_then(|rules| evaluate(app, project, rules, counts)));
    }
}

static LATE: Signal = Signal(std::sync::Mutex::new(false), std::sync::Condvar::new());

fn report(result: Result<()>) {
    if let Err(e) = result {
        monitoring::capture_error("failed to load event notification rules", &e.1)
    }
}

/// Exceptions by project and hash whose rules could not be read at once. An upload does not hold its
/// ingest slot for a main database that is stuck: a thread waits instead, as Go's goroutines do. While it
/// is behind, later uploads leave theirs to it without asking.
#[derive(Default)]
pub struct Late {
    waiting: Mutex<Waiting>,
}
#[derive(Default)]
struct Waiting {
    counts: BTreeMap<String, BTreeMap<String, i64>>,
    behind: bool,
}
impl Late {
    fn add(&self, project: &str, counts: BTreeMap<String, i64>) {
        let mut waiting = self.waiting.guard();
        waiting.behind = true;
        let known = waiting.counts.entry(project.to_owned()).or_default();
        for (hash, count) in counts {
            *known.entry(hash).or_default() += count;
        }
        drop(waiting);
        LATE.notify();
    }
}
pub fn start(app: &Arc<App>) {
    let app = Arc::downgrade(app);
    std::thread::spawn(move || {
        while let Some(state) = app.upgrade() {
            let batch = {
                let mut waiting = state.late_events.waiting.guard();
                waiting.behind = !waiting.counts.is_empty();
                std::mem::take(&mut waiting.counts)
            };
            let idle = batch.is_empty();
            for (project, counts) in batch {
                crate::unwind::tick(|| {
                    let rules = state.read().and_then(|db| rules(&db, &project));
                    report(rules.and_then(|rules| evaluate(&state, &project, rules, counts)));
                });
            }
            drop(state);
            if idle {
                LATE.wait(Duration::from_secs(60));
            }
        }
    });
}

struct Rule {
    id: i64,
    name: String,
    kind: String,
    severity: String,
    cooldown: i64,
    config: Value,
    channel: String,
    adapter: String,
    adapter_type: String,
    project_name: String,
}
fn rules(db: &Connection, project: &str) -> Result<Vec<Rule>> {
    Ok(db.prepare("SELECT r.id,r.name,r.rule_type,r.severity,r.cooldown_minutes,r.config,c.name,CAST(c.config AS TEXT),p.name,c.channel_type
        FROM notification_rules r JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
        JOIN projects p ON p.id=r.project_id WHERE r.project_id=? AND r.rule_type IN ('new_error','error_regression')
        AND r.enabled=true AND c.enabled=true AND c.channel_type IN ('webhook','email','slack','telegram','github','pushover','escalation') AND (r.snoozed_until IS NULL OR r.snoozed_until<=?)")?
        .query_map(params![project,now()],|r|Ok(Rule{id:r.get(0)?,name:r.get(1)?,kind:r.get(2)?,severity:r.get(3)?,cooldown:r.get(4)?,config:r.get(5)?,channel:r.get(6)?,adapter:r.get(7)?,project_name:r.get(8)?,adapter_type:r.get(9)?}))?
        .collect::<rusqlite::Result<Vec<_>>>()?)
}
fn evaluate(
    app: &App,
    project: &str,
    rules: Vec<Rule>,
    counts: BTreeMap<String, i64>,
) -> Result<()> {
    if rules.is_empty() {
        return Ok(());
    }
    for (hash, batch) in counts {
        let rules: Vec<_> = {
            let mut cooldowns = app.issue_cooldowns.guard();
            cooldowns.retain(|_, until| *until > Instant::now());
            rules
                .iter()
                .filter(|rule| !cooldowns.contains_key(&(rule.id, hash.clone())))
                .collect()
        };
        if rules.is_empty() {
            continue;
        }
        let store = app.view(None)?;
        let archived: i64 = store.query_row(
            "SELECT count(*) FROM archived_exceptions WHERE project_id=? AND exception_hash=?",
            telemetry::params![project, hash],
            |r| r.get(0),
        )?;
        let count: i64 = if archived == 0 {
            store.query_row(
                "SELECT count(*) FROM exceptions_v2 WHERE project_id=? AND exception_hash=?",
                telemetry::params![project, hash],
                |r| r.get(0),
            )?
        } else {
            store.query_row("SELECT count(*) FROM exceptions_v2 WHERE project_id=? AND exception_hash=? AND recorded_at>(SELECT max(archived_at) FROM archived_exceptions WHERE project_id=? AND exception_hash=?)",telemetry::params![project,hash,project,hash],|r|r.get(0))?
        };
        if count > batch && archived == 0 {
            continue;
        }
        let (id,trace,span,stack,recorded,version,server,attributes)=store.query_row("SELECT id,trace_id,span_id,stack_trace,recorded_at,app_version,server_name,attributes FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT 1",telemetry::params![project,hash],
        |r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?,r.get::<_,String>(4)?,r.get::<_,String>(5)?,r.get::<_,String>(6)?,r.get::<_, crate::go_json::Column>(7).map(|c| c.0)?)))?;
        drop(store);
        let attributes = crate::go_json::sorted(attributes);
        let recorded = display_date(recorded);
        let owner = issues::owner(
            app,
            project,
            &json!({"traceId":trace,"spanId":span,"recordedAt":recorded}),
        )
        .unwrap_or_else(|e| {
            monitoring::capture_error(
                &format!("failed to resolve the entity of exception {id} for a notification"),
                &e.1,
            );
            None
        })
        .unwrap_or_default();
        let trace_name = text(&owner, "name");
        let trace_label = match text(&owner, "traceType") {
            "task" => "Task",
            "ai_trace" => "AI trace",
            _ => "Endpoint",
        };
        let line = stack.lines().next().unwrap_or("Unknown Error").trim();
        let kind = line
            .split_once(':')
            .filter(|(k, _)| !k.is_empty())
            .map_or(line, |(k, _)| k);
        let url = format!("{}/issues/{hash}?projectId={project}", app.url);
        let occurred = date(&recorded)?.format("%Y-%m-%d %H:%M:%S UTC").to_string();
        let mut details = format!("\n\nException ID: {id}\nHash: {hash}\nOccurred at: {occurred}");
        for (label, v) in [
            ("App version", &version),
            ("Server", &server),
            (trace_label, &trace_name.to_owned()),
        ] {
            if !v.is_empty() {
                details.push_str(&format!("\n{label}: {v}"))
            }
        }
        if !stack.is_empty() {
            details.push_str(&format!("\n\nStack trace:\n{stack}"))
        }
        if let Some(fields) = attributes.as_object().filter(|o| !o.is_empty()) {
            details.push_str("\n\nAttributes:");
            for (key, value) in fields {
                details.push_str(&format!(
                    "\n  {key}: {}",
                    value.as_str().unwrap_or_default()
                ))
            }
        }
        details.push_str(&format!("\n\nView details: {url}"));
        for rule in &rules {
            let key = (rule.id, hash.clone());
            let (title, headline) = if rule.kind == "new_error" {
                let ignore = rule.config["ignorePatterns"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .any(|pattern| {
                        kind.to_lowercase()
                            .contains(&pattern.to_lowercase().replace('*', ""))
                    });
                if count > batch || ignore {
                    continue;
                }
                ("New error", "A new error has been detected")
            } else {
                if archived == 0 {
                    continue;
                }
                (
                    "Resolved error reappeared",
                    "A previously resolved error has reappeared",
                )
            };
            let severity = if rule.severity.is_empty() {
                "critical"
            } else {
                &rule.severity
            };
            let fields = attributes
                .as_object()
                .into_iter()
                .flatten()
                .map(|(key, value)| json!({"Label":key,"Value":value}))
                .collect::<Vec<_>>();
            let email = json!({"Template":rule.kind,"Exception":{"ErrorType":kind,"ProjectName":rule.project_name,"ExceptionId":id,"Hash":hash,"OccurredAt":occurred,"AppVersion":version,"ServerName":server,"TraceLabel":trace_label,"TraceName":trace_name,"StackTrace":stack,"Attributes":fields}});
            let msg = json!({"Subject":format!("[{}] {title}: {kind}",rule.project_name),"Body":format!("{headline}: {kind}{details}"),
                "Email":email,"Severity":severity,"RuleName":rule.name,"RuleType":rule.kind,"DedupToken":hash,"URL":url});
            // Taken before the alert is written, so of two uploads of one new error a single one fires.
            let cooldown = Duration::from_secs((rule.cooldown.max(0) as u64).saturating_mul(60));
            if let Some(until) = Instant::now().checked_add(cooldown) {
                match app.issue_cooldowns.guard().entry(key.clone()) {
                    std::collections::hash_map::Entry::Occupied(e) if *e.get() > Instant::now() => {
                        continue;
                    }
                    std::collections::hash_map::Entry::Occupied(mut e) => {
                        e.insert(until);
                    }
                    std::collections::hash_map::Entry::Vacant(e) => {
                        e.insert(until);
                    }
                }
            }
            if let Err(e) = alert(app, project, rule, msg) {
                app.issue_cooldowns.guard().remove(&key);
                return Err(e);
            }
            super::wake();
        }
    }
    Ok(())
}

fn alert(app: &App, project: &str, rule: &Rule, msg: Value) -> Result<()> {
    if rule.adapter_type == "escalation" {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let (status, error) = match paging::trigger(&tx, project, rule.id, &rule.adapter, &msg)? {
            paging::PageOutcome::MissingPolicy(reason) => ("failed", reason),
            paging::PageOutcome::Opened => ("sent", String::new()),
            _ => ("deduped", String::new()),
        };
        tx.commit()?;
        drop(db);
        let history = delivery::PageHistory {
            rule: rule.id,
            kind: rule.kind.clone(),
            channel: rule.channel.clone(),
            message: msg,
            status,
            error,
        };
        if let Err(e) = history.record(app, project) {
            monitoring::capture_error("failed to record fired notification", &e.1)
        }
    } else {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        delivery::notify(
            &tx,
            project,
            (rule.id, &rule.channel),
            (&rule.adapter_type, &rule.adapter),
            &msg,
        )?;
        tx.commit()?;
    }
    Ok(())
}
