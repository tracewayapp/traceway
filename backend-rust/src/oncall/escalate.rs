//! Opening a page, and taking it from one step of its policy to the next until somebody has it.

use std::collections::BTreeSet;

use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::Value;

use crate::controllers::{
    contact_methods,
    contact_methods::ContactMethod,
    escalation_policies,
    escalation_policies::{Definition, Step, Target},
    pages::Page,
    schedules,
};
use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    ext,
    json::object,
    middleware::{auth, origin},
    monitoring,
    notifications::{
        ESCALATOR, OUTBOX,
        delivery::{self, Purpose},
        message::{self, Email, Message, Severity},
    },
    time::{now, stamp},
};

/// Dedup keys longer than this are hashed, because the column is indexed.
const MAX_KEY: usize = 300;
const MAX_TARGET: usize = 300;

/// What keeps a rule from opening a second page about the same thing.
pub fn page_key(rule: i64, token: &str) -> String {
    let key = format!("{rule}|{token}");
    if key.len() <= MAX_KEY {
        key
    } else {
        format!("{rule}|{}", &auth::hash(token)[..32])
    }
}

#[derive(Debug, PartialEq)]
pub enum PageOutcome {
    Opened,
    /// The page is open already.
    Deduped,
    Recovered,
    MissingPolicy(String),
}

/// The settings of an escalation channel.
#[derive(Clone, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct EscalationChannel {
    pub policy_id: i64,
}

fn urgency(policy: &str, severity: Severity) -> &'static str {
    match (policy, severity) {
        ("high", _) => "high",
        ("low", _) => "low",
        (_, Severity::Critical | Severity::Unset) => "high",
        _ => "low",
    }
}

/// Resolves the page a rule opened about something, if it is still open.
pub fn recover(tx: &Connection, project: &str, rule: i64, token: &str) -> Result<()> {
    let page = tx
        .query_row(
            "SELECT id FROM pages WHERE dedup_key=? AND project_id=? AND status<>'resolved'",
            params![page_key(rule, token), project],
            |row| row.get(0),
        )
        .optional()?;
    if let Some(page) = page {
        super::resolve(tx, page)?;
    }
    Ok(())
}

/// Opens or resolves the page of a rule that sends to an escalation channel with this `config`.
pub fn trigger(
    tx: &Connection,
    project: &str,
    rule: i64,
    config: &str,
    message: &Message,
) -> Result<PageOutcome> {
    if message.recovered {
        recover(tx, project, rule, &message.dedup_token)?;
        return Ok(PageOutcome::Recovered);
    }
    let key = page_key(rule, &message.dedup_token);
    let at = now();
    // Another alert joins the open page even if its policy is gone, and never restarts it.
    let joined = tx.execute(
        "UPDATE pages SET event_count=event_count+1,last_event_at=?,updated_at=?1
        WHERE dedup_key=? AND status<>'resolved'",
        params![at, key],
    )?;
    if joined > 0 {
        return Ok(PageOutcome::Deduped);
    }
    let missing = |reason: String| Ok(PageOutcome::MissingPolicy(reason));
    let channel: EscalationChannel = serde_json::from_str(config).unwrap_or_default();
    let policy = channel.policy_id;
    if policy == 0 {
        return missing("escalation channel config has no policyId".into());
    }
    let Some((org, definition)) = stored_policy(tx, policy)? else {
        return missing(format!("escalation policy {policy} not found"));
    };
    if !escalation_policies::belongs_to(tx, project, policy)? {
        return missing(format!(
            "escalation policy {policy} does not belong to the project's organization"
        ));
    }
    let urgency = urgency(
        definition["urgency"].as_str().unwrap_or(""),
        message.severity,
    );
    // Two servers can come here at once with the same alert.
    let (events, page): (i64, i64) = tx.query_row(
        "INSERT INTO pages(organization_id,project_id,policy_id,policy_snapshot,rule_id,rule_name,rule_type,
            subject,body,url,severity,urgency,dedup_key,last_event_at,next_escalation_at,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?14,?14,?14)
        ON CONFLICT(dedup_key) WHERE status<>'resolved' DO UPDATE SET event_count=pages.event_count+1,
            last_event_at=excluded.last_event_at,updated_at=excluded.updated_at
        RETURNING event_count,id",
        params![
            org,
            project,
            policy,
            definition,
            rule,
            message.rule_name,
            message.rule_type,
            message.subject,
            message.body,
            message.url,
            message.severity.as_str(),
            urgency,
            key,
            at
        ],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )?;
    if events > 1 {
        return Ok(PageOutcome::Deduped);
    }
    ext::alert_fired(tx, project, rule, &format!("page-{page}"), message)?;
    Ok(PageOutcome::Opened)
}

fn stored_policy(tx: &Connection, id: i64) -> Result<Option<(i64, Value)>> {
    Ok(tx
        .query_row(
            "SELECT organization_id,definition FROM escalation_policies WHERE id=?",
            [id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?)
}

/// Opens the page of a channel's test button.
pub fn test_page(
    tx: &Connection,
    project: &str,
    (channel, name): (i64, &str),
    policy: i64,
) -> Result<()> {
    let known = escalation_policies::belongs_to(tx, project, policy)?;
    let Some((org, definition)) = stored_policy(tx, policy)?.filter(|_| known) else {
        return Err(validation("An escalation policy is required."));
    };
    let urgency = urgency(definition["urgency"].as_str().unwrap_or(""), Severity::Info);
    let opened = tx.execute(
        "INSERT INTO pages(organization_id,project_id,policy_id,policy_snapshot,rule_name,rule_type,subject,
            body,url,severity,urgency,dedup_key,last_event_at,next_escalation_at,created_at,updated_at)
        VALUES(?,?,?,?,'Channel test','test',?,?,'','info',?,?,?9,?9,?9,?9)
        ON CONFLICT(dedup_key) WHERE status<>'resolved' DO NOTHING",
        params![
            org,
            project,
            policy,
            definition,
            format!("Test page from channel {name:?}"),
            "This is a test page sent from the escalation channel test button. Acknowledge or resolve it from the On-Call page.",
            urgency,
            format!("test|channel:{channel}"),
            now()
        ],
    )?;
    if opened == 0 {
        return Err(validation(
            "A test page for this channel is still open. Resolve it before testing again.",
        ));
    }
    Ok(())
}

/// Takes every page that is due to its next step. Returns whether there was one.
pub fn tick(app: &App) -> Result<bool> {
    let due = app
        .read()?
        .prepare(
            "SELECT id FROM pages WHERE status='open' AND next_escalation_at<=?
            ORDER BY next_escalation_at,id",
        )?
        .query_map([now()], |row| row.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    let mut any = false;
    // Each in its own transaction, so one that fails does not hold up the rest.
    for page in due {
        match escalate(app, page) {
            Ok(done) => any |= done,
            Err(error) => {
                let failure = format!("failed to escalate page {page}");
                monitoring::capture_error(&failure, &error);
            }
        }
    }
    if any {
        OUTBOX.notify();
    }
    Ok(any)
}

/// Wakes the escalator for a page that was just opened.
pub fn wake() {
    ESCALATOR.notify();
}

fn escalate(app: &App, id: i64) -> Result<bool> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    #[cfg(feature = "pgch")]
    tx.query_row("SELECT pg_advisory_xact_lock(824737002)", [], |_| Ok(()))?;
    let at = Utc::now();
    let lock = if cfg!(feature = "pgch") {
        " FOR UPDATE SKIP LOCKED"
    } else {
        ""
    };
    let page = tx
        .query_row(
            &format!(
                "SELECT * FROM pages WHERE id=? AND status='open' AND next_escalation_at<=?{lock}"
            ),
            params![id, stamp(at)],
            Page::read,
        )
        .optional()?;
    let Some(page) = page else {
        return Ok(false);
    };
    let policy: Definition = object(&page.policy_snapshot).unwrap_or_default();
    if policy.steps.is_empty() {
        monitoring::capture(format!(
            "page {id} has an unusable policy snapshot, stopping its escalation"
        ));
    }
    let level = page.escalation_level + 1;
    let position = usize::try_from(level).unwrap_or(usize::MAX);
    let Some(step) = policy.steps.get(position) else {
        tx.execute(
            "UPDATE pages SET next_escalation_at=NULL,updated_at=? WHERE id=?",
            params![stamp(at), id],
        )?;
        tx.commit()?;
        return Ok(true);
    };
    let dispatch = Dispatch {
        tx: &tx,
        page: &page,
        base: origin::public(),
        at,
        level,
    };
    dispatch.step(step)?;
    let next = at + TimeDelta::minutes(step.delay_minutes.clamp(1, 1440));
    let (reached, iteration, next) = if position + 1 < policy.steps.len() {
        (level, page.repeat_iteration, Some(next))
    } else if page.repeat_iteration < policy.repeat_count {
        (-1, page.repeat_iteration + 1, Some(next))
    } else {
        (level, page.repeat_iteration, None)
    };
    tx.execute(
        "UPDATE pages SET escalation_level=?,repeat_iteration=?,next_escalation_at=?,last_escalated_at=?,
        updated_at=?4 WHERE id=?5",
        params![reached, iteration, next.map(stamp), stamp(at), id],
    )?;
    tx.commit()?;
    Ok(true)
}

/// One step of a page.
struct Dispatch<'a> {
    tx: &'a Connection,
    page: &'a Page,
    base: String,
    at: DateTime<Utc>,
    level: i64,
}

/// A way to reach somebody, as the delivery log names it and as the outbox needs it.
struct Destination<'a> {
    label: String,
    method: &'a str,
    adapter: &'a str,
    config: Value,
    delay_minutes: i64,
}

impl Dispatch<'_> {
    fn step(&self, step: &Step) -> Result<()> {
        let mut people = BTreeSet::new();
        for target in &step.targets {
            if target.kind == "channel" {
                self.notify_channel(target.id)?;
            } else {
                people.extend(self.people(target)?);
            }
        }
        // Somebody whom several targets name is paged once.
        for user in people {
            self.notify_person(user)?;
        }
        Ok(())
    }

    fn people(&self, target: &Target) -> Result<Vec<i64>> {
        let org = self.page.organization_id;
        Ok(match target.kind.as_str() {
            "user" => vec![target.id],
            "schedule" => schedules::on_call(self.tx, org, target.id, self.at)?
                .into_iter()
                .collect(),
            "team" => self
                .tx
                .prepare(
                    "SELECT m.user_id FROM team_members m JOIN teams t ON t.id=m.team_id
                    WHERE t.organization_id=? AND t.id=?",
                )?
                .query_map([org, target.id], |row| row.get(0))?
                .collect::<rusqlite::Result<_>>()?,
            _ => vec![],
        })
    }

    fn notify_channel(&self, id: i64) -> Result<()> {
        let channel: Option<(String, Value, String)> = self
            .tx
            .query_row(
                "SELECT c.channel_type,c.config,c.name FROM notification_channels c
                JOIN projects p ON p.id=c.project_id
                WHERE p.organization_id=? AND c.id=? AND c.channel_type<>'escalation'",
                [self.page.organization_id, id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            )
            .optional()?;
        let Some((kind, config, name)) = channel else {
            return Ok(());
        };
        let destination = Destination {
            label: format!("Channel: {name}"),
            method: "channel",
            adapter: &kind,
            config,
            delay_minutes: 0,
        };
        self.send(None, destination)
    }

    /// Pages somebody by their own chain, else by every method they have, else at the address of
    /// their account.
    fn notify_person(&self, user: i64) -> Result<()> {
        let account: Option<(String, String)> = self
            .tx
            .query_row(
                "SELECT u.email,u.name FROM users u JOIN organization_users m ON m.user_id=u.id
                WHERE m.organization_id=? AND u.id=?",
                [self.page.organization_id, user],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        let Some((email, name)) = account else {
            return Ok(());
        };
        let mut methods = ContactMethod::of(self.tx, user)?;
        methods.retain(ContactMethod::usable);
        let reach = |method: &ContactMethod, delay_minutes: i64| {
            let mut label = method.target(&email, &name);
            if delay_minutes > 0 {
                label += &format!(", +{delay_minutes}m");
            }
            let destination = Destination {
                label,
                method: &method.method_type,
                adapter: &method.method_type,
                config: method.delivery_config(&email),
                delay_minutes,
            };
            self.send(Some(user), destination)
        };
        let chain = contact_methods::chain(self.tx, user, &self.page.urgency)?;
        // Without its first steps a chain starts at once with what is left of it.
        let mut skipped = None;
        for (position, step) in chain.iter().enumerate() {
            let mut usable = methods.iter();
            if let Some(method) = usable.find(|method| method.id == step.contact_method_id) {
                let waived = if position == 0 { 0 } else { step.delay_minutes };
                let waived = *skipped.get_or_insert(waived);
                reach(method, step.delay_minutes - waived)?;
            }
        }
        if skipped.is_some() {
            return Ok(());
        }
        if methods.is_empty() {
            let account = Destination {
                label: format!("{email} (email)"),
                method: "email",
                adapter: "email",
                config: serde_json::json!({"recipients": [email]}),
                delay_minutes: 0,
            };
            return self.send(Some(user), account);
        }
        methods.iter().try_for_each(|method| reach(method, 0))
    }

    /// Queues the page for somebody. A person gets a link of their own to acknowledge it with. A shared
    /// channel gets one to the dashboard, which knows who acknowledges.
    fn send(&self, user: Option<i64>, to: Destination) -> Result<()> {
        let page = self.page;
        let (base, id) = (&self.base, page.id);
        let (url, token) = if user.is_some() {
            let token = auth::opaque("twk_");
            (format!("{base}/ack/{token}"), auth::hash(&token))
        } else {
            let project = &page.project_id;
            let url = format!("{base}/on-call?page={id}&projectId={project}");
            (url, String::new())
        };
        let due = self.at + TimeDelta::minutes(to.delay_minutes.clamp(0, 120));
        let label = &to.label[..to.label.floor_char_boundary(MAX_TARGET)];
        let notification = self.tx.query_row(
            "INSERT INTO page_notifications(page_id,level,iteration,user_id,target_desc,method_type,
                scheduled_for,created_at,ack_token_hash)
            VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",
            params![
                id,
                self.level,
                page.repeat_iteration,
                user,
                label,
                to.method,
                stamp(due),
                stamp(self.at),
                token
            ],
            |row| row.get(0),
        )?;
        let purpose = Purpose::Page {
            page: id,
            notification,
        };
        let adapter = (to.adapter, to.config.to_string());
        let message = page_message(page, self.level, url);
        delivery::enqueue(self.tx, purpose, (adapter.0, &adapter.1), &message, due)?;
        Ok(())
    }
}

fn page_message(page: &Page, level: i64, url: String) -> Message {
    // People count from one, and nobody calls the first step an escalation.
    let escalation = if level > 0 { level + 1 } else { 0 };
    let prefix = match escalation {
        0 => "[Page]".to_owned(),
        level => format!("[Page - escalation L{level}]"),
    };
    let separator = if page.body.is_empty() { "" } else { "\n\n" };
    let email = message::Page {
        body_text: page.body.clone(),
        rule_name: page.rule_name.clone(),
        event_count: page.event_count,
        escalation_level: escalation,
    };
    Message {
        subject: format!("{prefix} {}", page.subject),
        body: format!("{}{separator}Acknowledge this page: {url}", page.body),
        severity: Severity::parse(&page.severity).or(Severity::Critical),
        rule_name: page.rule_name.clone(),
        rule_type: page.rule_type.clone(),
        url,
        email: Some(Email {
            template: "page".into(),
            page: Some(email),
            ..Email::default()
        }),
        ..Message::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn page_messages_follow_the_escalation_level() {
        let mut page = Page::default();
        page.subject = "[Orders] New error: E".into();
        page.body = "A new error".into();
        page.event_count = 2;
        let first = page_message(&page, 0, "https://x/ack/twk_a".into());
        assert_eq!(first.subject, "[Page] [Orders] New error: E");
        assert_eq!(
            first.body,
            "A new error\n\nAcknowledge this page: https://x/ack/twk_a"
        );
        assert_eq!(first.severity, Severity::Critical);
        let level = |message: Message| message.email.unwrap().page.unwrap().escalation_level;
        assert_eq!(level(first), 0);
        let second = page_message(&page, 1, "u".into());
        assert_eq!(
            second.subject,
            "[Page - escalation L2] [Orders] New error: E"
        );
        assert_eq!(level(second), 2);
    }

    #[test]
    fn a_page_is_urgent_unless_it_says_otherwise() {
        assert_eq!(urgency("", Severity::Unset), "high");
        assert_eq!(urgency("auto", Severity::Critical), "high");
        assert_eq!(urgency("", Severity::Warning), "low");
        assert_eq!(urgency("low", Severity::Critical), "low");
        assert_eq!(urgency("high", Severity::Info), "high");
    }

    #[test]
    fn a_long_token_is_hashed() {
        assert_eq!(page_key(7, "check:1"), "7|check:1");
        assert_eq!(page_key(7, &"x".repeat(400)).len(), 34);
    }
}
