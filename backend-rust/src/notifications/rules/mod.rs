//! Alert rules: what each kind watches, and what it says when it fires.
//!
//! Most kinds are looked at every minute. What an upload contains is checked when it arrives: new
//! exceptions in [`super::events`], AI calls in [`ai`]. A monitor reports its own changes.

mod ai;
pub mod edit;
mod impact;
mod memory;
pub mod metric;
pub mod release;
mod requests;
mod series;
pub mod slo;
mod tasks;
mod volume;

use std::{env, sync::Arc, thread, time::Duration};

use chrono::{DateTime, SecondsFormat, TimeDelta, Utc};
use serde::de::DeserializeOwned;
use serde_json::Value;

use super::delivery::{self, PageHistory};
use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    json::{object_or_default, same},
    models::{
        message::{Alert, Email, Message, Severity},
        notification_rule::{Kind, Rule, State},
    },
    monitoring,
    oncall::{self, PageOutcome},
    repositories::transactional::{
        notification_cooldowns as cooldowns, notification_rule_states as states, notification_rules,
    },
    services::origin,
    time::{date, display_date, now, stamp},
    unwind,
};

pub use ai::report as ai;
pub use memory::Memory;
use memory::WHOLE_RULE;

/// What a rule writes down together with the alert that reports it. An alert that was not sent leaves no
/// trace, so the next look finds the same again.
enum Note<'a> {
    Nothing,
    /// It is firing from now on, or no longer.
    Firing(Option<&'a State>, bool),
    /// What it has reported so far.
    Detail(Option<&'a State>, String),
}

impl Note<'_> {
    /// Returns whether nobody else has written since the state was read.
    fn write(&self, tx: &Connection, rule: i64) -> Result<bool> {
        Ok(match self {
            Self::Nothing => true,
            Self::Firing(known, firing) => states::set_firing(tx, rule, *known, *firing, &now())?,
            Self::Detail(known, detail) => states::set_detail(tx, rule, *known, detail, &now())?,
        })
    }
}

/// What became of an alert.
enum Fate {
    Sent,
    /// It could not be, which is in the history.
    Failed,
    /// The rule may not notify now, or somebody else took care of it.
    HeldBack,
    /// Another server alerted about the same at this time.
    SentElsewhere(DateTime<Utc>),
}

impl Rule {
    pub fn settings<T: DeserializeOwned + Default>(&self) -> Result<T> {
        read_settings(&self.config)
    }

    /// Whether the rule keeps to itself which of the things it watches it has reported.
    fn per_series(&self) -> bool {
        let grouped = || {
            let groups = self.config["groupBy"].as_array();
            groups.is_some_and(|groups| !groups.is_empty())
        };
        self.kind == Kind::MetricReleaseRegression
            || (self.kind == Kind::MetricThreshold && grouped())
    }

    /// Looking is the expensive part, so most rules rest during their cooldown. One that may still have
    /// to recover, or to report another series, does not.
    fn looks_while_cooling(&self) -> bool {
        self.kind.has_state() || self.per_series()
    }

    /// How many minutes the rule rests after an alert.
    fn cooldown(&self) -> i64 {
        match self.kind {
            // Uploads that arrive together all find an error new.
            Kind::NewError => self.cooldown_minutes.max(1),
            _ => self.cooldown_minutes.max(0),
        }
    }

    /// Whether both watch the same thing and send it to the same channel. An edit of that starts the rule
    /// over, so what was found before it no longer counts.
    fn same_condition(&self, other: &Self) -> bool {
        self.kind == other.kind
            && self.channel.id == other.channel.id
            && same(&self.config, &other.config)
    }

    /// What the rule remembers. To be read before measuring: a measurement older than the alert of another
    /// server must not undo that alert.
    fn state(&self, app: &App) -> Result<Option<State>> {
        Ok(states::find(&*app.read()?, self.id)?)
    }

    /// An alert about `token`, or about the only thing the rule watches when that is empty.
    fn alert(
        &self,
        severity: Severity,
        subject: String,
        path: &str,
        token: &str,
        alert: Alert,
    ) -> Message {
        Message {
            subject: format!("[{}] {subject}", self.project_name),
            body: alert.headline.clone(),
            severity: self.severity.or(severity),
            rule_type: self.kind.to_string(),
            rule_name: self.name.clone(),
            url: self.link(path),
            email: Some(Email {
                template: "alert".into(),
                alert: Some(Alert {
                    project_name: self.project_name.clone(),
                    ..alert
                }),
                ..Email::default()
            }),
            recovered: false,
            dedup_token: token.into(),
        }
    }

    fn link(&self, path: &str) -> String {
        let separator = if path.contains('?') { '&' } else { '?' };
        let base = origin::configured();
        format!("{base}{path}{separator}projectId={}", self.project)
    }

    /// Hands a message to the rule's channel in the transaction that found it due: a page is opened
    /// or resolved, anything else is queued. What became of a page has to be recorded after the commit.
    pub fn dispatch(&self, tx: &Connection, message: &Message) -> Result<Option<PageHistory>> {
        let message = &message.storable();
        if self.channel.kind != "escalation" {
            delivery::queue(tx, self, message)?;
            return Ok(None);
        }
        let config = &self.channel.config;
        let (status, error) = match oncall::trigger(tx, &self.project, self.id, config, message)? {
            PageOutcome::Opened => ("sent", String::new()),
            PageOutcome::Deduped => ("deduped", String::new()),
            PageOutcome::MissingPolicy(reason) => ("failed", reason),
            PageOutcome::Recovered => return Ok(None),
        };
        Ok(Some(PageHistory::new(self, message, status, error)))
    }

    /// Commits an alert: all of its messages or none, with the cooldown and the note that belong to it.
    /// Every server evaluates every rule. The first to lock it here alerts, and the others find its
    /// cooldown, named by `about`, or its note.
    fn commit(
        &self,
        app: &App,
        mut messages: Vec<Message>,
        about: Option<&str>,
        note: Note,
    ) -> Result<Fate> {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let Some(rule) = notification_rules::relock(&tx, self.id)? else {
            return Ok(Fate::HeldBack);
        };
        // The next look sees the new condition, while an upload is evaluated once.
        if !self.kind.is_event() && !self.same_condition(&rule) {
            return Ok(Fate::HeldBack);
        }
        if let Some(about) = about {
            let (key, at) = (oncall::page_key(rule.id, about), Utc::now());
            let over = stamp(before(at, rule.cooldown()));
            if !cooldowns::claim(&tx, rule.id, &key, &over, &stamp(at))? {
                return Ok(match cooldowns::started(&tx, rule.id, &key)? {
                    Some(at) => Fate::SentElsewhere(date(&display_date(at))?),
                    None => Fate::HeldBack,
                });
            }
        }
        if !note.write(&tx, rule.id)? {
            return Ok(Fate::HeldBack);
        }
        let mut history = vec![];
        for message in &mut messages {
            message.rule_name.clone_from(&rule.name);
            message.severity = if message.recovered {
                Severity::Info
            } else {
                rule.severity.or(message.severity)
            };
            history.extend(rule.dispatch(&tx, message)?);
        }
        if let Some(error) = history.iter().find_map(PageHistory::failure) {
            drop(tx);
            drop(db);
            // None of the others is sent either.
            for message in &messages {
                PageHistory::new(&rule, message, "failed", error.into()).record(app)?;
            }
            return Ok(Fate::Failed);
        }
        tx.commit()?;
        drop(db);
        super::wake();
        for page in history {
            if let Err(error) = page.record(app) {
                monitoring::capture_error("failed to record fired notification", &error);
            }
        }
        Ok(Fate::Sent)
    }

    /// Sends what a look at the rule found.
    fn fire(&self, app: &App, message: Message) -> Result<()> {
        self.report(app, vec![message], Note::Nothing)
    }

    fn report(&self, app: &App, messages: Vec<Message>, note: Note) -> Result<()> {
        let recovered = messages.iter().any(|message| message.recovered);
        let rests = !recovered && !self.per_series();
        match self.commit(app, messages, rests.then_some(""), note)? {
            Fate::Sent if rests => app.rules.hold(self.id, WHOLE_RULE, self.cooldown()),
            Fate::SentElsewhere(at) => {
                app.rules
                    .hold_since(self.id, WHOLE_RULE, at, self.cooldown())
            }
            Fate::Sent | Fate::Failed | Fate::HeldBack => {}
        }
        Ok(())
    }

    /// Sends the alert of a rule that waits for uploads, once per cooldown for everything it is `about`: an
    /// error, or the name of a trace or conversation.
    pub fn alert_about(&self, app: &App, about: &str, message: Message) -> Result<()> {
        // Claimed here first, so that of the uploads that arrive together one asks the database.
        if !app.rules.claim(self.id, about, self.cooldown()) {
            return Ok(());
        }
        // Go names it like this (notifications/cooldown.go).
        let shared = format!("{}:{about}", self.id);
        let fate = self.commit(app, vec![message], Some(&shared), Note::Nothing);
        match fate.inspect_err(|_| app.rules.release(self.id, about))? {
            // One that cannot be sent is tried once per cooldown, not with every upload.
            Fate::Sent | Fate::Failed => {}
            // What a snooze held back must not silence what comes after the snooze.
            Fate::HeldBack => app.rules.release(self.id, about),
            Fate::SentElsewhere(at) => app.rules.hold_since(self.id, about, at, self.cooldown()),
        }
        Ok(())
    }

    /// Writes down what a look without an alert found, unless the rule was edited meanwhile.
    fn note(&self, app: &App, note: Note) -> Result<()> {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let rule = notification_rules::relock(&tx, self.id)?;
        if rule.is_some_and(|rule| self.same_condition(&rule)) && note.write(&tx, self.id)? {
            tx.commit()?;
        }
        Ok(())
    }

    fn evaluate(&self, app: &App) -> Result<()> {
        match self.kind {
            Kind::ErrorCountThreshold => volume::error_count(app, self),
            Kind::NoData => volume::silence(app, self),
            Kind::ThroughputDrop => volume::throughput(app, self),
            Kind::TaskDurationThreshold => tasks::duration(app, self),
            Kind::TaskFailureRate => tasks::failure_rate(app, self),
            Kind::ErrorRateThreshold => requests::error_rate(app, self),
            Kind::EndpointErrorRate => requests::endpoint_error_rate(app, self),
            Kind::ApdexDrop => requests::apdex(app, self),
            Kind::EndpointP95Threshold => requests::latency(app, self, "P95", 0.95),
            Kind::EndpointP99Threshold => requests::latency(app, self, "P99", 0.99),
            Kind::ImpactScoreCritical => impact::evaluate(app, self, impact::Level::Critical),
            Kind::ImpactScoreHigh => impact::evaluate(app, self, impact::Level::High),
            Kind::ImpactScoreMedium => impact::evaluate(app, self, impact::Level::Medium),
            Kind::MetricThreshold => metric::evaluate(app, self),
            Kind::MetricReleaseRegression => release::evaluate(app, self),
            Kind::SloBurnRate => slo::burn_rate(app, self),
            Kind::SloBudgetConsumed => slo::budget(app, self),
            Kind::AiConversationCost
            | Kind::AiFlaggedContent
            | Kind::AiTraceCost
            | Kind::CheckDown
            | Kind::ErrorRegression
            | Kind::NewError => Ok(()),
        }
    }
}

pub fn read_settings<T: DeserializeOwned + Default>(config: &Value) -> Result<T> {
    object_or_default(config).map_err(|_| validation("The rule configuration is not valid JSON."))
}

/// The time a rule looks at.
pub struct Window {
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    minutes: i64,
}

impl Window {
    /// The last `minutes`, or `default` of them when the rule does not say.
    fn last(minutes: i64, default: i64) -> Self {
        let minutes = if minutes > 0 { minutes } else { default };
        let to = Utc::now();
        Self {
            from: before(to, minutes),
            to,
            minutes,
        }
    }
}

/// `at` some minutes earlier, or the first moment there is when that is out of reach.
fn before(at: DateTime<Utc>, minutes: i64) -> DateTime<Utc> {
    TimeDelta::try_minutes(minutes)
        .and_then(|span| at.checked_sub_signed(span))
        .unwrap_or(DateTime::UNIX_EPOCH)
        .max(DateTime::UNIX_EPOCH)
}

/// The endpoints page over the last `minutes`, plus one for the rows still being written.
fn endpoints_page(now: DateTime<Utc>, minutes: i64) -> String {
    let at = |at: DateTime<Utc>| at.to_rfc3339_opts(SecondsFormat::Secs, true);
    let (from, to) = (before(now, minutes), now + TimeDelta::minutes(1));
    format!("/endpoints?from={}&to={}", at(from), at(to))
}

fn critical_if(critical: bool) -> Severity {
    if critical {
        Severity::Critical
    } else {
        Severity::Warning
    }
}

/// An interval of a background worker, which has a floor so that a typo does not make it spin.
pub fn poll_seconds(variable: &str, default: u64) -> Duration {
    Duration::from_secs(interval(env::var(variable).ok().as_deref(), default))
}

fn interval(setting: Option<&str>, default: u64) -> u64 {
    let seconds = setting.and_then(|text| text.parse().ok());
    seconds.filter(|seconds| *seconds >= 5).unwrap_or(default)
}

pub fn start(app: &Arc<App>) {
    if let Err(error) = app.rules.restore(app) {
        monitoring::capture_error("failed to seed notification cooldowns", &error);
    }
    monitoring::log("Starting notification evaluator");
    let app = Arc::downgrade(app);
    let every = poll_seconds("NOTIFICATION_POLL_SECONDS", 60);
    thread::spawn(move || {
        loop {
            thread::sleep(every);
            let Some(app) = app.upgrade() else { break };
            unwind::tick(|| evaluate_all(&app));
        }
    });
}

fn evaluate_all(app: &App) {
    monitoring::task("notifications.evaluate", |task| {
        let mut rules = match app
            .read()
            .and_then(|db| Ok(notification_rules::awake(&db)?))
        {
            Ok(rules) => rules,
            Err(error) => {
                let failure = "failed to load polled notification rules";
                return monitoring::capture_error(failure, &error);
            }
        };
        rules.retain(|rule| !rule.kind.is_event());
        if rules.is_empty() {
            task.skip();
        }
        for rule in rules {
            if !rule.looks_while_cooling() && app.rules.cooling(rule.id, WHOLE_RULE) {
                continue;
            }
            if let Err(error) = rule.evaluate(app) {
                let failure = format!("notification evaluator error (rule={})", rule.id);
                monitoring::capture_error(&failure, &error);
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_poll_interval_has_a_floor() {
        assert_eq!(interval(Some("7"), 15), 7);
        assert_eq!(interval(Some("4"), 15), 15);
        assert_eq!(interval(Some("x"), 30), 30);
        assert_eq!(interval(None, 30), 30);
    }

    #[test]
    fn a_link_covers_the_window_and_a_little_more() {
        let at = "2026-01-02T03:04:05Z".parse().unwrap();
        assert_eq!(
            endpoints_page(at, 15),
            "/endpoints?from=2026-01-02T02:49:05Z&to=2026-01-02T03:05:05Z"
        );
        assert_eq!(before(at, i64::MAX), DateTime::UNIX_EPOCH);
    }
}
