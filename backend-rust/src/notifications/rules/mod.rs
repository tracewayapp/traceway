//! Alert rules: what each kind watches, and what it says when it fires.
//!
//! Most kinds are looked at every minute. What an upload contains is checked when it arrives: new
//! exceptions in [`super::events`], AI calls in [`ai`]. A monitor reports its own changes.

mod ai;
mod impact;
mod memory;
pub mod metric;
pub mod release;
mod requests;
mod series;
pub mod slo;
mod tasks;
mod volume;

use std::{env, fmt, sync::Arc, thread, time::Duration};

use chrono::{DateTime, SecondsFormat, TimeDelta, Utc};
use rusqlite::params;
use serde::{
    Deserialize, Serialize,
    de::{DeserializeOwned, IntoDeserializer, value::StrDeserializer},
};
use serde_json::Value;

use super::delivery::{self, PageHistory};
use crate::models::message::{Alert, Email, Message, Severity};
use crate::{
    Connection, Row,
    app::App,
    error::{Result, validation},
    json::object_or_default,
    middleware::origin,
    monitoring,
    time::now,
    unwind,
};
use crate::{oncall, oncall::PageOutcome};

pub use ai::report as ai;
pub use memory::Memory;
use memory::WHOLE_RULE;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    AiConversationCost,
    AiFlaggedContent,
    AiTraceCost,
    ApdexDrop,
    CheckDown,
    EndpointErrorRate,
    EndpointP95Threshold,
    EndpointP99Threshold,
    ErrorCountThreshold,
    ErrorRateThreshold,
    ErrorRegression,
    ImpactScoreCritical,
    ImpactScoreHigh,
    ImpactScoreMedium,
    MetricReleaseRegression,
    MetricThreshold,
    NewError,
    NoData,
    SloBudgetConsumed,
    SloBurnRate,
    TaskDurationThreshold,
    TaskFailureRate,
    ThroughputDrop,
}

impl Kind {
    pub fn parse(name: &str) -> Option<Self> {
        let name: StrDeserializer<serde::de::value::Error> = name.into_deserializer();
        Self::deserialize(name).ok()
    }

    fn about_ai(self) -> bool {
        matches!(
            self,
            Self::AiConversationCost | Self::AiFlaggedContent | Self::AiTraceCost
        )
    }

    /// Whether the rule waits for something to be reported instead of looking for it.
    fn is_event(self) -> bool {
        self.about_ai()
            || matches!(
                self,
                Self::CheckDown | Self::NewError | Self::ErrorRegression
            )
    }

    /// Whether the rule stays in its state until it recovers, and tells of each change once.
    pub fn has_state(self) -> bool {
        matches!(self, Self::SloBudgetConsumed | Self::SloBurnRate)
    }
}

impl fmt::Display for Kind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        self.serialize(f)
    }
}

/// Where a rule sends its messages.
#[derive(Clone, Debug, PartialEq)]
pub struct Channel {
    pub kind: String,
    pub config: String,
    pub name: String,
}

/// An enabled rule with everything a message of it needs.
#[derive(Clone, Debug)]
pub struct Rule {
    pub id: i64,
    pub project: String,
    pub project_name: String,
    pub kind: Kind,
    pub name: String,
    /// Replaces the severity the rule would choose.
    pub severity: Severity,
    pub cooldown_minutes: i64,
    pub config: Value,
    pub channel: Channel,
    /// Changes with every edit.
    revision: String,
}

const RULES: &str =
    "SELECT r.id,r.project_id,r.rule_type,r.name,r.severity,r.cooldown_minutes,r.config,
    r.updated_at,c.channel_type,CAST(c.config AS TEXT),c.name,p.name
    FROM notification_rules r
    JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
    JOIN projects p ON p.id=r.project_id";

/// A rule that may notify now.
const AWAKE: &str = "c.enabled=true AND (r.snoozed_until IS NULL OR r.snoozed_until<=?1)";

impl Rule {
    /// The rules of one project that wait for `kinds`.
    pub fn waiting_for(db: &Connection, project: &str, kinds: &[Kind]) -> Result<Vec<Self>> {
        Self::select(db, project, kinds, AWAKE)
    }

    /// The rules to tell that a monitor recovered. A page is resolved even if its rule is snoozed or
    /// its channel switched off meanwhile.
    pub fn told_of_recovery(db: &Connection, project: &str) -> Result<Vec<Self>> {
        let condition = format!("(({AWAKE}) OR c.channel_type='escalation')");
        Self::select(db, project, &[Kind::CheckDown], &condition)
    }

    fn select(
        db: &Connection,
        project: &str,
        kinds: &[Kind],
        condition: &str,
    ) -> Result<Vec<Self>> {
        let kinds: Vec<_> = kinds.iter().map(|kind| format!("'{kind}'")).collect();
        let sql = format!(
            "{RULES} WHERE r.enabled=true AND {condition} AND r.project_id=?2
            AND r.rule_type IN ({}) ORDER BY r.id",
            kinds.join(",")
        );
        let mut statement = db.prepare(&sql)?;
        let rules = statement
            .query_map(params![now(), project], Self::read)?
            .filter_map(rusqlite::Result::transpose)
            .collect::<rusqlite::Result<_>>()?;
        Ok(rules)
    }

    /// Every rule that has to be looked at.
    fn polled(db: &Connection) -> Result<Vec<Self>> {
        let sql = format!("{RULES} WHERE r.enabled=true AND {AWAKE} ORDER BY r.id");
        let mut statement = db.prepare(&sql)?;
        let rules = statement
            .query_map([now()], Self::read)?
            .filter_map(rusqlite::Result::transpose)
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rules
            .into_iter()
            .filter(|rule| !rule.kind.is_event())
            .collect())
    }

    /// `None` for a kind that only a later version knows.
    fn read(row: &Row) -> rusqlite::Result<Option<Self>> {
        let Some(kind) = Kind::parse(&row.get::<_, String>(2)?) else {
            return Ok(None);
        };
        Ok(Some(Self {
            id: row.get(0)?,
            project: row.get(1)?,
            kind,
            name: row.get(3)?,
            severity: Severity::parse(&row.get::<_, String>(4)?),
            cooldown_minutes: row.get(5)?,
            config: row.get(6)?,
            revision: row.get(7)?,
            channel: Channel {
                kind: row.get(8)?,
                config: row.get(9)?,
                name: row.get(10)?,
            },
            project_name: row.get(11)?,
        }))
    }

    pub fn settings<T: DeserializeOwned + Default>(&self) -> Result<T> {
        read_settings(&self.config)
    }

    /// Whether the rule reports each thing it watches on its own.
    fn per_series(&self) -> bool {
        let grouped = || {
            let groups = self.config["groupBy"].as_array();
            groups.is_some_and(|groups| !groups.is_empty())
        };
        self.kind.about_ai()
            || self.kind == Kind::MetricReleaseRegression
            || (self.kind == Kind::MetricThreshold && grouped())
    }

    /// Looking is the expensive part, so most rules rest during their cooldown. One that may still have
    /// to recover, or to report another series, does not.
    fn looks_while_cooling(&self) -> bool {
        self.kind.has_state() || self.per_series()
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

    /// Sends a message unless the rule has just sent it.
    fn fire(&self, app: &App, mut message: Message) -> Result<()> {
        let rules = &app.rules;
        let recovered = message.recovered;
        let token = if self.per_series() {
            message.dedup_token.clone()
        } else {
            WHOLE_RULE.into()
        };
        let cooldown = || rules.hold(self.id, &token, self.cooldown_minutes);
        if !recovered {
            if self.looks_while_cooling() && rules.cooling(self.id, &token) {
                return Ok(());
            }
            // Nobody looks at an AI call twice, so one that cannot be reported waits like any other.
            if self.kind.about_ai() {
                cooldown();
            }
        }
        let mut db = app.db()?;
        let tx = db.transaction()?;
        if self.kind.has_state() && !self.change_state(&tx, !recovered)? {
            return Ok(());
        }
        if recovered {
            message.severity = Severity::Info;
        }
        let history = self.dispatch(&tx, &message)?;
        let failed = history.as_ref().is_some_and(PageHistory::failed);
        if failed {
            drop(tx);
        } else {
            tx.commit()?;
        }
        drop(db);
        super::wake();
        if let Some(history) = history {
            history.record(app)?;
        }
        if !recovered && !failed && !self.kind.about_ai() {
            cooldown();
        }
        Ok(())
    }

    /// Returns whether this is a change.
    fn change_state(&self, tx: &Connection, firing: bool) -> Result<bool> {
        let at = now();
        let changed = if firing {
            tx.execute(
                "INSERT INTO notification_rule_states(rule_id,firing,since,updated_at) VALUES(?1,true,?2,?2)
                ON CONFLICT(rule_id) DO UPDATE SET firing=true,since=excluded.since,updated_at=excluded.updated_at
                WHERE notification_rule_states.firing=false",
                params![self.id, at],
            )?
        } else {
            tx.execute(
                "UPDATE notification_rule_states SET firing=false,since=NULL,updated_at=?
                WHERE rule_id=? AND firing=true",
                params![at, self.id],
            )?
        };
        Ok(changed > 0)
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
        let rules = match app.read().and_then(|db| Rule::polled(&db)) {
            Ok(rules) => rules,
            Err(error) => {
                let failure = "failed to load polled notification rules";
                return monitoring::capture_error(failure, &error);
            }
        };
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
    fn a_kind_is_spelled_as_it_is_stored() {
        let kind = Kind::EndpointP95Threshold;
        assert_eq!(kind.to_string(), "endpoint_p95_threshold");
        assert_eq!(Kind::parse("endpoint_p95_threshold"), Some(kind));
        assert_eq!(Kind::parse("nope"), None);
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
