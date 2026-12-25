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
        issue::State,
        message::{Attribute, Email, Exception, Message, Severity},
        notification_rule::{Kind, Rule},
    },
    monitoring,
    repositories::{telemetry::issues, transactional::notification_rules},
    services::issue_owner,
    time::date,
    unwind::{self, Lock},
};

/// What the rules ask about the issues of an upload, by their hashes.
type Issues = BTreeMap<String, State>;

/// Collects the exceptions of one upload while they are stored.
pub struct Events<'a> {
    /// How often each hash occurred since the last commit.
    counts: RefCell<BTreeMap<String, i64>>,
    issues: RefCell<Issues>,
    upload: &'a ext::Upload,
}

impl<'a> Events<'a> {
    pub fn new(upload: &'a ext::Upload) -> Self {
        Self {
            counts: RefCell::default(),
            issues: RefCell::default(),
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

    /// Finds out which of the issues are new. That has to happen before the upload is committed:
    /// afterwards the occurrences of an upload that arrived at the same time count as well, and each
    /// takes the other for the first.
    pub fn before_commit(&self, tx: &telemetry::Connection, project: &str) {
        let counts = self.counts.take();
        let mut known = self.issues.borrow_mut();
        let looked_at: Vec<_> = counts
            .iter()
            .map(|(hash, count)| (hash.as_str(), *count))
            .filter(|(hash, _)| !known.contains_key(*hash))
            .collect();
        match issues::states(tx, project, &looked_at) {
            Ok(states) => known.extend(states),
            // The upload counts for more than its alerts.
            Err(error) => {
                monitoring::capture_error("failed to look for new issues", &error);
            }
        }
    }

    /// Alerts about what was stored. The upload is committed, so a failure here must not make the SDK
    /// send it again.
    pub fn publish(self, app: &App, project: &str) {
        let mut issues = self.issues.into_inner();
        issues.retain(|_, issue| issue.new || issue.archived);
        if issues.is_empty() {
            return;
        }
        if app.late_events.behind() {
            return app.late_events.add(project, issues);
        }
        let rules = app
            .lookup()
            .and_then(|db| Ok(notification_rules::waiting_for(&db, project, &KINDS)?));
        match rules {
            Err(error) if error.is_transient() => app.late_events.add(project, issues),
            rules => report(rules.and_then(|rules| evaluate(app, project, &rules, issues))),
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
    projects: BTreeMap<String, Issues>,
    behind: bool,
}

impl Late {
    fn behind(&self) -> bool {
        self.waiting.guard().behind
    }

    fn add(&self, project: &str, issues: Issues) {
        let mut waiting = self.waiting.guard();
        waiting.behind = true;
        let known = waiting.projects.entry(project.to_owned()).or_default();
        for (hash, issue) in issues {
            let state = known.entry(hash).or_default();
            state.new |= issue.new;
            state.archived |= issue.archived;
        }
        drop(waiting);
        self.arrived.notify();
    }

    fn take(&self) -> BTreeMap<String, Issues> {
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
            for (project, issues) in projects {
                unwind::tick(|| report(evaluate_late(&app, &project, issues)));
            }
        }
    });
}

fn evaluate_late(app: &App, project: &str, issues: Issues) -> Result<()> {
    let rules = notification_rules::waiting_for(&*app.read()?, project, &KINDS)?;
    evaluate(app, project, &rules, issues)
}

fn evaluate(app: &App, project: &str, rules: &[Rule], issues: Issues) -> Result<()> {
    for (hash, issue) in issues {
        let awake = |rule: &&Rule| !app.rules.cooling(rule.id, &hash);
        let rules: Vec<_> = rules.iter().filter(awake).collect();
        if rules.is_empty() {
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
    // Nor do they without a cooldown: both found the issue new, and it cannot be new again so soon.
    let cooldown = match rule.kind {
        Kind::NewError => rule.cooldown_minutes.max(1),
        _ => rule.cooldown_minutes,
    };
    if !app.rules.claim(rule.id, &hash, cooldown) {
        return Ok(());
    }
    let dispatched = || -> Result<_> {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        if rule.reported(&tx, &message, cooldown)? {
            return Ok(None);
        }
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
        let newest = issues::newest(&*app.view(None)?, project, &hash)?;
        let recorded = &newest.recorded_at;
        let at = date(recorded)?;
        let owner = issue_owner::find(app, project, &newest.trace_id, &newest.span_id, recorded)
            .unwrap_or_else(|error| {
                let id = &newest.id;
                monitoring::capture_error(
                    &format!("failed to resolve the entity of exception {id} for a notification"),
                    &error,
                );
                None
            });
        let mut occurrence = Self {
            id: newest.id,
            project: project.into(),
            hash,
            at: at.format("%Y-%m-%d %H:%M:%S UTC").to_string(),
            stack: newest.stack_trace,
            version: newest.app_version,
            server: newest.server_name,
            trace_label: "Endpoint",
            trace_name: String::new(),
            attributes: newest.attributes,
        };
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
