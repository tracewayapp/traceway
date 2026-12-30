//! Rules about the AI calls of an upload: what they cost, and what they say.

use std::collections::BTreeSet;

use chrono::{TimeDelta, Utc};
use serde::Deserialize;
use serde_json::Value;

use super::critical_if;
use crate::{
    app::App,
    error::{Result, internal},
    json,
    models::{
        message::{Alert, Email, Flagged, Message, Severity},
        notification_rule::{Kind, Rule},
    },
    repositories::{telemetry::ai_traces, transactional::notification_rules},
};

#[derive(Deserialize)]
struct Call {
    name: String,
    conversation: String,
    user: String,
    cost: f64,
    /// The flagged terms it contains, separated by commas.
    terms: String,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Settings {
    threshold_cost: f64,
    trace_name: String,
    #[serde(deserialize_with = "json::or_default")]
    terms: Vec<String>,
}

pub fn report(app: &App, project: &str, calls: Vec<Value>) -> Result<()> {
    if calls.is_empty() {
        return Ok(());
    }
    let calls: Vec<Call> = calls
        .into_iter()
        .map(serde_json::from_value)
        .collect::<serde_json::Result<_>>()
        .map_err(internal)?;
    let kinds = [
        Kind::AiConversationCost,
        Kind::AiFlaggedContent,
        Kind::AiTraceCost,
    ];
    let rules = notification_rules::waiting_for(&*app.read()?, project, &kinds)?;
    for rule in rules {
        let settings: Settings = rule.settings()?;
        let mut conversations = BTreeSet::new();
        for call in &calls {
            let message = match rule.kind {
                Kind::AiTraceCost => trace_cost(&rule, &settings, call),
                Kind::AiFlaggedContent => flagged(&rule, &settings, call),
                _ if conversations.insert(&call.conversation) => {
                    conversation_cost(app, &rule, &settings, call)?
                }
                _ => None,
            };
            if let Some(message) = message {
                let subject = &message.dedup_token;
                // Go names them like this (notifications/cooldown.go).
                let about = match rule.kind {
                    Kind::AiTraceCost => format!("ai_cost:{subject}"),
                    Kind::AiFlaggedContent => format!("ai_flagged:{subject}"),
                    _ => format!("ai_conv_cost:{subject}"),
                };
                rule.alert_about(app, &about, message)?;
            }
        }
    }
    Ok(())
}

fn trace_cost(rule: &Rule, settings: &Settings, call: &Call) -> Option<Message> {
    let (name, limit) = (call.name.as_str(), settings.threshold_cost);
    let watched = matches!(settings.trace_name.as_str(), "" | "*") || settings.trace_name == name;
    if limit <= 0. || call.cost < limit || !watched {
        return None;
    }
    let severity = critical_if(call.cost >= limit * 3.);
    let (cost, limit) = (price(call.cost), price(limit));
    let alert = Alert {
        headline: format!("The AI trace {name:?} cost {cost}, exceeding the threshold of {limit}."),
        scope_label: "AI trace".into(),
        scope: name.into(),
        observed: cost.clone(),
        threshold: limit.clone(),
        ..Alert::default()
    };
    let subject = format!("AI trace {name} cost {cost} exceeds {limit}");
    Some(rule.alert(severity, subject, "/ai-traces?preset=60m", name, alert))
}

fn conversation_cost(
    app: &App,
    rule: &Rule,
    settings: &Settings,
    call: &Call,
) -> Result<Option<Message>> {
    let (id, limit) = (call.conversation.as_str(), settings.threshold_cost);
    if limit <= 0. || id.is_empty() {
        return Ok(None);
    }
    let now = Utc::now();
    let day_ago = now - TimeDelta::days(1);
    let cost = ai_traces::conversation_cost(&*app.view(None)?, &rule.project, id, day_ago, now)?;
    if cost < limit {
        return Ok(None);
    }
    let severity = critical_if(cost >= limit * 3.);
    let (cost, limit) = (price(cost), price(limit));
    let alert = Alert {
        headline: format!(
            "The AI conversation {id:?} has cost {cost} over the last 24 hours, exceeding the threshold of {limit}."
        ),
        scope_label: "Conversation".into(),
        scope: id.into(),
        observed: format!("{cost} in 24 hours"),
        threshold: limit.clone(),
        ..Alert::default()
    };
    let subject = format!("AI conversation cost {cost} exceeds {limit}");
    let page = "/ai-traces/conversations?preset=24h";
    Ok(Some(rule.alert(severity, subject, page, id, alert)))
}

fn flagged(rule: &Rule, settings: &Settings, call: &Call) -> Option<Message> {
    let wanted: BTreeSet<String> = settings
        .terms
        .iter()
        .map(|term| term.trim().to_lowercase())
        .filter(|term| !term.is_empty())
        .collect();
    let terms: Vec<&str> = call
        .terms
        .split(',')
        .filter(|term| !term.is_empty() && (wanted.is_empty() || wanted.contains(*term)))
        .collect();
    if terms.is_empty() {
        return None;
    }
    let list = terms.join(", ");
    let (id, user) = (&call.conversation, &call.user);
    let mut headline = if id.is_empty() {
        format!("An AI conversation matched flagged terms: {list}.")
    } else {
        format!("AI conversation {id:?} matched flagged terms: {list}.")
    };
    if !user.is_empty() {
        headline += &format!(" User: {user}.");
    }
    let alert = Alert {
        headline,
        ..Alert::default()
    };
    let subject = format!("AI conversation flagged: {list}");
    let page = "/ai-traces/conversations?preset=24h&flagged=1";
    let message = rule.alert(Severity::Warning, subject, page, subject_of(call), alert);
    let email = Email {
        template: "ai_flagged".into(),
        flagged: Some(Flagged {
            project_name: rule.project_name.clone(),
            conversation_id: id.clone(),
            user_id: user.clone(),
            terms: terms.into_iter().map(Into::into).collect(),
        }),
        ..Email::default()
    };
    Some(Message {
        email: Some(email),
        ..message
    })
}

/// What an alert is about: the conversation, or the trace of a call that belongs to none. Such calls
/// would otherwise all pass for one conversation.
fn subject_of(call: &Call) -> &str {
    if call.conversation.is_empty() {
        &call.name
    } else {
        &call.conversation
    }
}

fn price(dollars: f64) -> String {
    if dollars < 0.01 {
        format!("${dollars:.4}")
    } else {
        format!("${dollars:.2}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_call_without_a_conversation_is_known_by_its_trace() {
        let mut call = Call {
            name: "assistant".into(),
            conversation: String::new(),
            user: String::new(),
            cost: 0.,
            terms: String::new(),
        };
        assert_eq!(subject_of(&call), "assistant");
        call.conversation = "room".into();
        assert_eq!(subject_of(&call), "room");
    }

    #[test]
    fn a_small_price_keeps_its_digits() {
        assert_eq!(price(0.0042), "$0.0042");
        assert_eq!(price(1.239), "$1.24");
    }
}
