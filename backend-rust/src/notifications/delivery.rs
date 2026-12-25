//! The outbox: notifications wait there from the transaction that decided on them until a service took
//! them, and are tried again when it did not.

use std::sync::atomic::Ordering;

use axum::Json;
use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde_json::{Value, json};

use super::{
    OUTBOX,
    adapters::{Adapter, Failure},
    message::Message,
    rules::Rule,
};
use crate::{
    Connection,
    app::App,
    db::telemetry,
    error::{Result, internal, validation},
    ext,
    time::{now, stamp},
};

const MAX_ATTEMPTS: usize = 5;
/// A sender that has not reported back after this long is gone.
const LOST: TimeDelta = TimeDelta::minutes(5);

/// What a notification is for.
#[derive(Clone, Copy)]
pub enum Purpose<'a> {
    Rule(&'a Rule),
    /// `notification` is the entry in the page's delivery log.
    Page {
        page: i64,
        notification: i64,
    },
    Verification {
        method: i64,
    },
}

impl Purpose<'_> {
    fn name(self) -> &'static str {
        match self {
            Self::Rule(_) => "rule",
            Self::Page { .. } => "page",
            Self::Verification { .. } => "verification",
        }
    }

    fn cancel_key(self) -> String {
        match self {
            Self::Rule(_) => String::new(),
            Self::Page { page, .. } => page_cancel_key(page),
            Self::Verification { method } => format!("verify:{method}"),
        }
    }
}

fn page_cancel_key(page: i64) -> String {
    format!("page:{page}")
}

/// Puts a notification into the outbox. `adapter` is the kind of the service and its settings.
pub fn enqueue(
    tx: &Connection,
    purpose: Purpose,
    (adapter, config): (&str, &str),
    message: &Message,
    due: DateTime<Utc>,
) -> Result<i64> {
    let rule = match purpose {
        Purpose::Rule(rule) => Some(rule),
        _ => None,
    };
    let notification = match purpose {
        Purpose::Page { notification, .. } => Some(notification),
        _ => None,
    };
    Ok(tx.query_row(
        "INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,
            rule_id,project_id,channel_name,cancel_key,page_notification_id,created_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?) RETURNING id",
        params![
            purpose.name(),
            adapter,
            config,
            serde_json::to_string(message).map_err(internal)?,
            stamp(due),
            rule.map(|rule| rule.id),
            rule.map(|rule| rule.project.as_str()),
            rule.map_or("", |rule| rule.channel.name.as_str()),
            purpose.cancel_key(),
            notification,
            now()
        ],
        |row| row.get(0),
    )?)
}

/// Withdraws what has not been sent.
pub fn cancel(tx: &Connection, purpose: Purpose) -> Result<()> {
    withdraw(tx, &purpose.cancel_key(), &now())
}

fn withdraw(tx: &Connection, cancel_key: &str, at: &str) -> Result<()> {
    tx.execute(
        "UPDATE notification_outbox SET status='cancelled',sent_at=?
        WHERE cancel_key=? AND status IN ('pending','sending')",
        params![at, cancel_key],
    )?;
    Ok(())
}

/// Withdraws what is left of a page. The outbox comes first, as in [`drain`], so that the two never
/// wait for each other.
pub fn cancel_page(tx: &Connection, page: i64) -> Result<()> {
    let (key, at) = (page_cancel_key(page), now());
    withdraw(tx, &key, &at)?;
    tx.execute(
        "UPDATE page_notifications SET status='cancelled',sent_at=? WHERE page_id=?
        AND status='pending' AND id IN (SELECT page_notification_id FROM notification_outbox
        WHERE cancel_key=? AND status='cancelled')",
        params![at, page, key],
    )?;
    Ok(())
}

/// Queues what a rule has to say, in the transaction that found it due.
pub fn queue(tx: &Connection, rule: &Rule, message: &Message) -> Result<()> {
    let adapter = (rule.channel.kind.as_str(), rule.channel.config.as_str());
    let id = enqueue(tx, Purpose::Rule(rule), adapter, message, Utc::now())?;
    let delivery = format!("delivery-{id}");
    ext::alert_fired(tx, &rule.project, rule.id, &delivery, message)
}

/// Sends what the test buttons send, at once.
pub fn test(kind: &str, config: &Value) -> Result<Json<Value>> {
    let message = Message::test(
        "notification channel",
        "This is a test notification from Traceway. If you received this, your notification channel is configured correctly.",
    );
    send(kind, config, &message)
        .map_err(|failure| validation(&format!("Test notification failed: {}", failure.reason)))?;
    Ok(Json(json!({"success": true})))
}

fn unusable(reason: String) -> Failure {
    Failure {
        reason,
        permanent: true,
    }
}

fn send(kind: &str, config: &Value, message: &Message) -> Result<(), Failure> {
    let adapter = Adapter::read(kind, config)
        .ok_or_else(|| unusable(format!("unknown channel type {kind:?}")))?;
    adapter
        .map_err(|error| unusable(error.reason().into()))?
        .send(message)
}

/// A line of the notification history.
struct Fired<'a> {
    project: &'a str,
    rule: i64,
    channel_type: &'a str,
    channel_name: &'a str,
    message: &'a Message,
    status: &'a str,
    error: &'a str,
}

impl Fired<'_> {
    fn record(&self, app: &App) -> Result<()> {
        let message = self.message;
        app.store()?.execute(
            "INSERT INTO fired_notifications(project_id,rule_id,rule_type,rule_name,channel_type,channel_name,
            severity,subject,body,status,error_message,url,fired_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            telemetry::params![
                self.project,
                self.rule,
                message.rule_type,
                message.rule_name,
                self.channel_type,
                self.channel_name,
                message.severity.as_str(),
                message.subject,
                message.body,
                self.status,
                self.error,
                message.url,
                now()
            ],
        )?;
        Ok(())
    }
}

/// What became of an alert that opens a page. It goes into the history after the commit.
pub struct PageHistory {
    rule: i64,
    project: String,
    channel: String,
    message: Message,
    status: &'static str,
    error: String,
}

impl PageHistory {
    pub fn new(rule: &Rule, message: &Message, status: &'static str, error: String) -> Self {
        Self {
            rule: rule.id,
            project: rule.project.clone(),
            channel: rule.channel.name.clone(),
            message: message.clone(),
            status,
            error,
        }
    }

    /// Whether the page could not be opened.
    pub fn failed(&self) -> bool {
        self.status == "failed"
    }

    pub fn record(&self, app: &App) -> Result<()> {
        Fired {
            project: &self.project,
            rule: self.rule,
            channel_type: "escalation",
            channel_name: &self.channel,
            message: &self.message,
            status: self.status,
            error: &self.error,
        }
        .record(app)
    }
}

/// An entry of the outbox that this sender claimed.
struct Entry {
    id: i64,
    claimed_at: String,
    adapter: String,
    config: Value,
    message: Value,
    attempt: usize,
    project: Option<String>,
    rule: Option<i64>,
    channel: String,
    page_notification: Option<i64>,
}

impl Entry {
    fn claim(app: &App) -> Result<Option<Self>> {
        let claimed_at = now();
        let lock = if cfg!(feature = "pgch") {
            " FOR UPDATE SKIP LOCKED"
        } else {
            ""
        };
        let due =
            "((status='pending' AND next_attempt_at<=?1) OR (status='sending' AND claimed_at<?2))";
        let sql = format!(
            "UPDATE notification_outbox SET status='sending',claimed_at=?1,attempts=attempts+1
            WHERE id=(SELECT id FROM notification_outbox WHERE {due}
                ORDER BY CASE WHEN kind='page' THEN 0 ELSE 1 END,next_attempt_at,id LIMIT 1{lock})
            AND {due}
            RETURNING id,adapter_type,adapter_config,message,attempts,project_id,rule_id,channel_name,
                page_notification_id"
        );
        let lost = stamp(Utc::now() - LOST);
        Ok(app
            .db()?
            .query_row(&sql, params![claimed_at, lost], |row| {
                Ok(Self {
                    id: row.get(0)?,
                    claimed_at: claimed_at.clone(),
                    adapter: row.get(1)?,
                    config: row.get(2)?,
                    message: row.get(3)?,
                    attempt: row.get(4)?,
                    project: row.get(5)?,
                    rule: row.get(6)?,
                    channel: row.get(7)?,
                    page_notification: row.get(8)?,
                })
            })
            .optional()?)
    }

    /// Records how sending went. Returns whether this sender still held the entry.
    fn settle(&self, app: &App, status: &str, next: DateTime<Utc>, error: &str) -> Result<bool> {
        let at = now();
        let done = status != "pending";
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let held = tx.execute(
            "UPDATE notification_outbox SET status=?,next_attempt_at=?,last_error=?,sent_at=?,claimed_at=NULL
            WHERE id=? AND claimed_at=? AND status='sending'",
            params![
                status,
                stamp(next),
                error,
                done.then_some(&at),
                self.id,
                self.claimed_at
            ],
        )? == 1;
        if held
            && done
            && let Some(notification) = self.page_notification
        {
            tx.execute(
                "UPDATE page_notifications SET status=?,error_msg=?,sent_at=? WHERE id=?",
                params![status, error, at, notification],
            )?;
        }
        tx.commit()?;
        Ok(held)
    }
}

/// How long to wait after a failed attempt.
fn backoff(attempt: usize) -> TimeDelta {
    TimeDelta::minutes(match attempt {
        0 | 1 => 1,
        2 => 5,
        3 => 15,
        _ => 60,
    })
}

/// Sends the next notification that is due. Returns whether there was one.
pub fn drain(app: &App) -> Result<bool> {
    let Some(entry) = Entry::claim(app)? else {
        return Ok(false);
    };
    // More may be due. Another sender looks while this one waits for its service.
    OUTBOX.notify();
    let (message, failure) = match serde_json::from_value(entry.message.clone()) {
        Ok(message) => {
            let failure = send(&entry.adapter, &entry.config, &message).err();
            (message, failure)
        }
        Err(error) => (Message::default(), Some(unusable(error.to_string()))),
    };
    let now = Utc::now();
    let (status, next) = match &failure {
        None => ("sent", now),
        Some(failure) if failure.permanent || entry.attempt >= MAX_ATTEMPTS => ("failed", now),
        Some(_) => ("pending", now + backoff(entry.attempt)),
    };
    let error = failure.map(|failure| failure.reason).unwrap_or_default();
    if !entry.settle(app, status, next, &error)? {
        return Ok(true);
    }
    match status {
        "sent" => app.health.sent.fetch_add(1, Ordering::Relaxed),
        "failed" => app.health.terminal.fetch_add(1, Ordering::Relaxed),
        _ => return Ok(true),
    };
    if let (Some(rule), Some(project)) = (entry.rule, &entry.project) {
        Fired {
            project,
            rule,
            channel_type: &entry.adapter,
            channel_name: &entry.channel,
            message: &message,
            status,
            error: &error,
        }
        .record(app)?;
    }
    Ok(true)
}
