//! The exceptions of an upload, and the rules that tell of a new one or of one that came back.

use std::{
    cell::RefCell,
    collections::BTreeMap,
    mem,
    sync::{Arc, Mutex},
    thread,
    time::Duration,
};

use serde::Deserialize;
use serde_json::{Map, Value};

use super::Signal;
use crate::{
    app::App,
    db::telemetry,
    error::Result,
    ext,
    json::or_default,
    models::{
        message::{Attribute, Email, Exception, Message, Severity},
        notification_rule::{Kind, Rule},
    },
    monitoring,
    repositories::transactional::notification_rules,
    services::issue_owner,
    time::{date, display_date},
    unwind::{self, Lock},
};

/// How many times each hash occurred.
type Counts = BTreeMap<String, i64>;

/// Collects the exceptions of one upload while they are stored.
pub struct Events<'a> {
    counts: RefCell<Counts>,
    upload: &'a ext::Upload,
}

impl<'a> Events<'a> {
    pub fn new(upload: &'a ext::Upload) -> Self {
        Self {
            counts: RefCell::default(),
            upload,
        }
    }

    /// Whether the plan still stores exceptions.
    pub fn allowed(&self) -> bool {
        self.upload.allowed.exceptions
    }

    pub fn add(&self, hash: String, stack: &str, version: &str, message: bool) {
        self.upload.exception(&hash, stack, version, message);
        *self.counts.borrow_mut().entry(hash).or_default() += 1;
    }

    /// Alerts about what was stored. The upload is committed, so a failure here must not make the SDK
    /// send it again.
    pub fn publish(self, app: &App, project: &str) {
        let counts = self.counts.into_inner();
        if counts.is_empty() {
            return;
        }
        if app.late_events.behind() {
            return app.late_events.add(project, counts);
        }
        let rules = app
            .lookup()
            .and_then(|db| Ok(notification_rules::waiting_for(&db, project, &KINDS)?));
        match rules {
            Err(error) if error.is_transient() => app.late_events.add(project, counts),
            rules => report(rules.and_then(|rules| evaluate(app, project, &rules, counts))),
        }
    }
}

const KINDS: [Kind; 2] = [Kind::NewError, Kind::ErrorRegression];

fn report(result: Result<()>) {
    if let Err(error) = result {
        monitoring::capture_error("failed to load event notification rules", &error);
    }
}

/// The exceptions whose rules could not be read at once. An upload does not keep its place in the
/// queue of uploads for a main database that is stuck, so a thread waits for it. As long as that is
/// behind, later uploads leave theirs to it without asking the database.
#[derive(Default)]
pub struct Late {
    waiting: Mutex<Waiting>,
    arrived: Signal,
}

#[derive(Default)]
struct Waiting {
    projects: BTreeMap<String, Counts>,
    behind: bool,
}

impl Late {
    fn behind(&self) -> bool {
        self.waiting.guard().behind
    }

    fn add(&self, project: &str, counts: Counts) {
        let mut waiting = self.waiting.guard();
        waiting.behind = true;
        let known = waiting.projects.entry(project.to_owned()).or_default();
        for (hash, count) in counts {
            *known.entry(hash).or_default() += count;
        }
        drop(waiting);
        self.arrived.notify();
    }

    fn take(&self) -> BTreeMap<String, Counts> {
        let mut waiting = self.waiting.guard();
        waiting.behind = !waiting.projects.is_empty();
        mem::take(&mut waiting.projects)
    }
}

pub fn start(app: &Arc<App>) {
    let app = Arc::downgrade(app);
    thread::spawn(move || {
        while let Some(app) = app.upgrade() {
            let projects = app.late_events.take();
            if projects.is_empty() {
                app.late_events.arrived.wait(Duration::from_secs(60));
            }
            for (project, counts) in projects {
                unwind::tick(|| report(evaluate_late(&app, &project, counts)));
            }
        }
    });
}

fn evaluate_late(app: &App, project: &str, counts: Counts) -> Result<()> {
    let rules = notification_rules::waiting_for(&*app.read()?, project, &KINDS)?;
    evaluate(app, project, &rules, counts)
}

fn evaluate(app: &App, project: &str, rules: &[Rule], counts: Counts) -> Result<()> {
    for (hash, arrived) in counts {
        let awake = |rule: &&Rule| !app.rules.cooling(rule.id, &hash);
        let rules: Vec<_> = rules.iter().filter(awake).collect();
        if rules.is_empty() {
            continue;
        }
        let issue = Issue::find(app, project, &hash, arrived)?;
        if !issue.new && !issue.archived {
            continue;
        }
        let occurrence = Occurrence::newest(app, project, hash)?;
        for rule in rules {
            let due = match rule.kind {
                Kind::NewError => issue.new && !occurrence.ignored_by(rule)?,
                _ => issue.archived,
            };
            if due {
                alert(app, rule, occurrence.message(app, rule))?;
            }
        }
    }
    Ok(())
}

fn alert(app: &App, rule: &Rule, message: Message) -> Result<()> {
    let hash = message.dedup_token.clone();
    // Claimed before the alert is written, so of two uploads of one new error a single one alerts.
    if !app.rules.claim(rule.id, &hash, rule.cooldown_minutes) {
        return Ok(());
    }
    let dispatched = || -> Result<_> {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let history = rule.dispatch(&tx, &message)?;
        tx.commit()?;
        Ok(history)
    };
    let history = dispatched().inspect_err(|_| app.rules.release(rule.id, &hash))?;
    if let Some(Err(error)) = history.map(|history| history.record(app)) {
        monitoring::capture_error("failed to record fired notification", &error);
    }
    super::wake();
    Ok(())
}

struct Issue {
    /// It has no occurrence that this upload did not bring, counted from when it was archived.
    new: bool,
    archived: bool,
}

impl Issue {
    fn find(app: &App, project: &str, hash: &str, arrived: i64) -> Result<Self> {
        let store = app.view(None)?;
        let archived: i64 = store.query_row(
            "SELECT count(*) FROM archived_exceptions WHERE project_id=? AND exception_hash=?",
            telemetry::params![project, hash],
            |row| row.get(0),
        )?;
        let archived = archived > 0;
        let since = if archived {
            "AND recorded_at>(SELECT max(archived_at) FROM archived_exceptions
                WHERE project_id=?1 AND exception_hash=?2)"
        } else {
            ""
        };
        let occurrences: i64 = store.query_row(
            &format!(
                "SELECT count(*) FROM exceptions_v2 WHERE project_id=?1 AND exception_hash=?2 {since}"
            ),
            telemetry::params![project, hash],
            |row| row.get(0),
        )?;
        Ok(Self {
            new: occurrences <= arrived,
            archived,
        })
    }
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct NewErrorSettings {
    #[serde(deserialize_with = "or_default")]
    ignore_patterns: Vec<String>,
}

struct Occurrence {
    id: String,
    project: String,
    hash: String,
    at: String,
    stack: String,
    version: String,
    server: String,
    trace_label: &'static str,
    trace_name: String,
    attributes: Map<String, Value>,
}

impl Occurrence {
    fn newest(app: &App, project: &str, hash: String) -> Result<Self> {
        let (trace, span, recorded, mut occurrence) = app.view(None)?.query_row(
            "SELECT id,trace_id,span_id,stack_trace,recorded_at,app_version,server_name,attributes
            FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT 1",
            telemetry::params![project, hash],
            |row| {
                let attributes = match row.get("attributes")? {
                    Value::Object(attributes) => attributes,
                    _ => Map::new(),
                };
                let occurrence = Self {
                    id: row.get("id")?,
                    project: project.into(),
                    hash: hash.clone(),
                    at: String::new(),
                    stack: row.get("stack_trace")?,
                    version: row.get("app_version")?,
                    server: row.get("server_name")?,
                    trace_label: "Endpoint",
                    trace_name: String::new(),
                    attributes,
                };
                let trace: String = row.get("trace_id")?;
                let span: String = row.get("span_id")?;
                Ok((trace, span, display_date(row.get("recorded_at")?), occurrence))
            },
        )?;
        let at = date(&recorded)?;
        occurrence.at = at.format("%Y-%m-%d %H:%M:%S UTC").to_string();
        let owner =
            issue_owner::find(app, project, &trace, &span, &recorded).unwrap_or_else(|error| {
                let id = &occurrence.id;
                monitoring::capture_error(
                    &format!("failed to resolve the entity of exception {id} for a notification"),
                    &error,
                );
                None
            });
        if let Some(owner) = owner {
            occurrence.trace_name = owner.name;
            occurrence.trace_label = match owner.trace_type {
                "task" => "Task",
                "ai_trace" => "AI trace",
                _ => "Endpoint",
            };
        }
        Ok(occurrence)
    }

    /// The first line without its message, such as `TypeError`.
    fn error_type(&self) -> &str {
        let line = self.stack.lines().next().unwrap_or("Unknown Error").trim();
        match line.split_once(':') {
            Some((kind, _)) if !kind.is_empty() => kind,
            _ => line,
        }
    }

    fn ignored_by(&self, rule: &Rule) -> Result<bool> {
        let settings: NewErrorSettings = rule.settings()?;
        let kind = self.error_type().to_lowercase();
        let mut patterns = settings
            .ignore_patterns
            .iter()
            .map(|pattern: &String| pattern.trim())
            .filter(|pattern| !pattern.is_empty());
        Ok(patterns.any(|pattern| kind.contains(&pattern.to_lowercase().replace('*', ""))))
    }

    /// What every channel but email says after the headline.
    fn details(&self, url: &str) -> String {
        let Self { id, hash, at, .. } = self;
        let mut text = format!("\n\nException ID: {id}\nHash: {hash}\nOccurred at: {at}");
        for (label, value) in [
            ("App version", &self.version),
            ("Server", &self.server),
            (self.trace_label, &self.trace_name),
        ] {
            if !value.is_empty() {
                text += &format!("\n{label}: {value}");
            }
        }
        if !self.stack.is_empty() {
            text += &format!("\n\nStack trace:\n{}", self.stack);
        }
        if !self.attributes.is_empty() {
            text += "\n\nAttributes:";
            for (key, value) in &self.attributes {
                text += &format!("\n  {key}: {}", value.as_str().unwrap_or_default());
            }
        }
        text + &format!("\n\nView details: {url}")
    }

    fn message(&self, app: &App, rule: &Rule) -> Message {
        let (title, headline) = if rule.kind == Kind::NewError {
            ("New error", "A new error has been detected")
        } else {
            (
                "Resolved error reappeared",
                "A previously resolved error has reappeared",
            )
        };
        let kind = self.error_type();
        let url = format!(
            "{}/issues/{}?projectId={}",
            app.url, self.hash, self.project
        );
        let attributes = self.attributes.iter().map(|(label, value)| Attribute {
            label: label.clone(),
            value: value.as_str().unwrap_or_default().into(),
        });
        let exception = Exception {
            project_name: rule.project_name.clone(),
            error_type: kind.into(),
            exception_id: self.id.clone(),
            hash: self.hash.clone(),
            occurred_at: self.at.clone(),
            app_version: self.version.clone(),
            server_name: self.server.clone(),
            trace_label: self.trace_label.into(),
            trace_name: self.trace_name.clone(),
            attributes: attributes.collect(),
            stack_trace: self.stack.clone(),
        };
        Message {
            subject: format!("[{}] {title}: {kind}", rule.project_name),
            body: format!("{headline}: {kind}{}", self.details(&url)),
            severity: rule.severity.or(Severity::Critical),
            rule_type: rule.kind.to_string(),
            rule_name: rule.name.clone(),
            url,
            email: Some(Email {
                template: rule.kind.to_string(),
                exception: Some(exception),
                ..Email::default()
            }),
            recovered: false,
            dedup_token: self.hash.clone(),
        }
    }
}
