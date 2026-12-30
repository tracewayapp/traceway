//! Opening a page, and taking it from one step of its policy to the next until somebody has it.

use std::collections::BTreeSet;

use chrono::{DateTime, TimeDelta, Utc};
use serde::Deserialize;
use serde_json::Value;

use super::schedule;
use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    ext,
    json::object,
    models::{
        contact_method::ContactMethod,
        escalation_policy::{Definition, Step, Target},
        message::{self, Email, Message, Severity},
        oncall_page::Page,
        organization::Person,
    },
    monitoring,
    notifications::{
        ESCALATOR, OUTBOX,
        delivery::{self, Purpose},
    },
    repositories::transactional::{
        escalation_policies, notification_channels, organizations,
        page_notifications::{self, NewNotification},
        pages::{self, NewPage, NewTestPage},
        teams, user_contact_methods, user_notification_rules,
    },
    services::{credentials, origin},
    time::{now, stamp},
};

/// Dedup keys longer than this are hashed, because the column is indexed. So are those PostgreSQL refuses.
const MAX_KEY: usize = 300;
const MAX_TARGET: usize = 300;

/// What keeps a rule from opening a second page about the same thing.
pub fn page_key(rule: i64, token: &str) -> String {
    let key = format!("{rule}|{token}");
    if key.len() <= MAX_KEY && !token.contains('\0') {
        key
    } else {
        format!("{rule}|{}", &credentials::hash(token)[..32])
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
    let page = pages::unresolved(tx, project, &page_key(rule, token))?;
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
    if pages::join(tx, &key, &at)? {
        return Ok(PageOutcome::Deduped);
    }
    let missing = |reason: String| Ok(PageOutcome::MissingPolicy(reason));
    let channel: EscalationChannel = serde_json::from_str(config).unwrap_or_default();
    let policy = channel.policy_id;
    if policy == 0 {
        return missing("escalation channel config has no policyId".into());
    }
    let Some((org, definition)) = escalation_policies::definition(tx, policy)? else {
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
    let new = NewPage {
        organization: org,
        project,
        policy,
        policy_snapshot: &definition,
        rule,
        rule_name: &message.rule_name,
        rule_type: &message.rule_type,
        subject: &message.subject,
        body: &message.body,
        url: &message.url,
        severity: message.severity.as_str(),
        urgency,
        dedup_key: &key,
    };
    let (events, page) = pages::insert(tx, &new, &at)?;
    if events > 1 {
        return Ok(PageOutcome::Deduped);
    }
    ext::alert_fired(tx, project, rule, &format!("page-{page}"), message)?;
    Ok(PageOutcome::Opened)
}

/// Opens the page of a channel's test button.
pub fn test_page(
    tx: &Connection,
    project: &str,
    (channel, name): (i64, &str),
    policy: i64,
) -> Result<()> {
    let known = escalation_policies::belongs_to(tx, project, policy)?;
    let Some((org, definition)) = escalation_policies::definition(tx, policy)?.filter(|_| known)
    else {
        return Err(validation("An escalation policy is required."));
    };
    let urgency = urgency(definition["urgency"].as_str().unwrap_or(""), Severity::Info);
    let new = NewTestPage {
        organization: org,
        project,
        policy,
        policy_snapshot: &definition,
        subject: &format!("Test page from channel {name:?}"),
        body: "This is a test page sent from the escalation channel test button. Acknowledge or resolve it from the On-Call page.",
        urgency,
        dedup_key: &format!("test|channel:{channel}"),
    };
    let opened = pages::insert_test(tx, &new, &now())?;
    if !opened {
        return Err(validation(
            "A test page for this channel is still open. Resolve it before testing again.",
        ));
    }
    Ok(())
}

/// Takes every page that is due to its next step. Returns whether there was one.
pub fn tick(app: &App) -> Result<bool> {
    let due = pages::due(&*app.read()?, &now())?;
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
    pages::lock_escalation(&tx)?;
    let at = Utc::now();
    let Some(page) = pages::claim_due(&tx, id, &stamp(at))? else {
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
        pages::stop_escalation(&tx, id, &stamp(at))?;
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
    pages::set_step(
        &tx,
        id,
        (reached, iteration),
        next.map(stamp).as_deref(),
        &stamp(at),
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
            "schedule" => schedule::on_call(self.tx, org, target.id, self.at)?
                .into_iter()
                .collect(),
            "team" => teams::member_ids(self.tx, org, target.id)?,
            _ => vec![],
        })
    }

    fn notify_channel(&self, id: i64) -> Result<()> {
        let channel = notification_channels::page_target(self.tx, self.page.organization_id, id)?;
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
        let account = organizations::person(self.tx, self.page.organization_id, user)?;
        let Some(Person { name, email }) = account else {
            return Ok(());
        };
        let mut methods = user_contact_methods::list(self.tx, user)?;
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
        let chain = user_notification_rules::chain(self.tx, user, &self.page.urgency)?;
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
            let token = credentials::opaque("twk_");
            (format!("{base}/ack/{token}"), credentials::hash(&token))
        } else {
            let project = &page.project_id;
            let url = format!("{base}/on-call?page={id}&projectId={project}");
            (url, String::new())
        };
        let due = self.at + TimeDelta::minutes(to.delay_minutes.clamp(0, 120));
        let label = &to.label[..to.label.floor_char_boundary(MAX_TARGET)];
        let new = NewNotification {
            page: id,
            level: self.level,
            iteration: page.repeat_iteration,
            user,
            target: label,
            method: to.method,
            scheduled_for: &stamp(due),
            ack_token_hash: &token,
        };
        let notification = page_notifications::insert(self.tx, &new, &stamp(self.at))?;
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
        let page = Page {
            subject: "[Orders] New error: E".into(),
            body: "A new error".into(),
            event_count: 2,
            ..Page::default()
        };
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
        // As Go writes it (RulePageDedupKey).
        assert_eq!(page_key(7, "a\0b"), "7|59b271ae1bbcb1d31d41929817f4b16f");
    }
}
