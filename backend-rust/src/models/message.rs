//! A notification on its way to somebody: what every channel says, each in its own form.
//!
//! The outbox keeps messages as JSON, and a server of an earlier version may send one that this one
//! queued. So the names of the fields are a stored format: add to them, never change them.

use std::borrow::Cow;

use serde::{Deserialize, Serialize};

use crate::json;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Severity {
    Critical,
    Warning,
    Info,
    /// None was given.
    #[default]
    #[serde(other, rename = "")]
    Unset,
}

impl Severity {
    pub fn parse(text: &str) -> Self {
        match text {
            "critical" => Self::Critical,
            "warning" => Self::Warning,
            "info" => Self::Info,
            _ => Self::Unset,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Critical => "critical",
            Self::Warning => "warning",
            Self::Info => "info",
            Self::Unset => "",
        }
    }

    pub fn or(self, other: Self) -> Self {
        if self == Self::Unset { other } else { self }
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Message {
    pub subject: String,
    /// The whole message in plain text. Only an email has anything beyond it.
    pub body: String,
    pub severity: Severity,
    pub rule_type: String,
    pub rule_name: String,
    #[serde(rename = "URL")]
    pub url: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub email: Option<Email>,
    /// This is the notice that closes an alert.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub recovered: bool,
    /// What fired within the rule, such as an exception hash or an endpoint. Pages of one rule are
    /// told apart by it. Empty when the rule watches a single thing.
    #[serde(skip)]
    pub dedup_token: String,
}

/// The template an email is written with, and what it fills in.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Email {
    pub template: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub exception: Option<Exception>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub check: Option<Check>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub alert: Option<Alert>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub flagged: Option<Flagged>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub page: Option<Page>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub test: Option<Test>,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub org_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub inviter_name: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Exception {
    pub project_name: String,
    pub error_type: String,
    pub exception_id: String,
    pub hash: String,
    pub occurred_at: String,
    pub app_version: String,
    pub server_name: String,
    pub trace_label: String,
    pub trace_name: String,
    #[serde(
        skip_serializing_if = "Vec::is_empty",
        deserialize_with = "json::or_default"
    )]
    pub attributes: Vec<Attribute>,
    pub stack_trace: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Attribute {
    pub label: String,
    pub value: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Check {
    pub project_name: String,
    pub check_name: String,
    pub consecutive_failures: i64,
    pub last_error: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Alert {
    pub project_name: String,
    pub headline: String,
    pub scope_label: String,
    pub scope: String,
    pub observed: String,
    pub threshold: String,
    pub window_mins: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Flagged {
    pub project_name: String,
    pub conversation_id: String,
    pub user_id: String,
    #[serde(deserialize_with = "json::or_default")]
    pub terms: Vec<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Page {
    pub body_text: String,
    pub rule_name: String,
    pub event_count: i64,
    pub escalation_level: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "PascalCase")]
pub struct Test {
    pub target: String,
}

impl Message {
    /// Without what PostgreSQL refuses. The names of endpoints and traces come from clients.
    pub fn storable(&self) -> Cow<'_, Self> {
        let texts = [&self.subject, &self.body, &self.url];
        if !texts.iter().any(|text| text.contains('\0')) {
            return Cow::Borrowed(self);
        }
        let clean = |text: &str| text.replace('\0', "");
        Cow::Owned(Self {
            subject: clean(&self.subject),
            body: clean(&self.body),
            url: clean(&self.url),
            ..self.clone()
        })
    }

    /// What the test buttons send. `target` is what is being tested.
    pub fn test(target: &str, body: &str) -> Self {
        Self {
            subject: "Traceway Test Notification".into(),
            body: body.into(),
            severity: Severity::Info,
            rule_type: "test".into(),
            rule_name: "Test".into(),
            email: Some(Email {
                template: "test".into(),
                test: Some(Test {
                    target: target.into(),
                }),
                ..Email::default()
            }),
            ..Self::default()
        }
    }

    /// The link, unless it lacks a host because the server does not know its own address.
    pub fn absolute_url(&self) -> Option<&str> {
        let absolute = self.url.starts_with("https://") || self.url.starts_with("http://");
        absolute.then_some(self.url.as_str())
    }
}

/// A rule's window in a sentence: "5 minutes", "24 hours", "30 days".
pub fn window(minutes: i64) -> String {
    let (count, unit) = match minutes {
        2880.. if minutes % 1440 == 0 => (minutes / 1440, "day"),
        60.. if minutes % 60 == 0 => (minutes / 60, "hour"),
        _ => (minutes, "minute"),
    };
    if count == 1 {
        unit.into()
    } else {
        format!("{count} {unit}s")
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[test]
    fn a_window_reads_like_a_sentence() {
        let cases = [
            (1, "minute"),
            (5, "5 minutes"),
            (60, "hour"),
            (90, "90 minutes"),
            (1440, "24 hours"),
            (43200, "30 days"),
        ];
        for (minutes, phrase) in cases {
            assert_eq!(window(minutes), phrase);
        }
    }

    #[test]
    fn a_stored_message_keeps_its_names() {
        let stored = json!({
            "Subject": "s", "Body": "b", "Severity": "critical", "RuleType": "new_error",
            "RuleName": "r", "URL": "/issues/1",
            "Email": {"Template": "ai_flagged", "Flagged": {
                "ProjectName": "p", "ConversationId": "c", "UserId": "u", "Terms": ["x"]}}
        });
        let message: Message = serde_json::from_value(stored.clone()).unwrap();
        assert_eq!(message.severity, Severity::Critical);
        assert_eq!(serde_json::to_value(message).unwrap(), stored);
        let sparse =
            json!({"Severity": "", "Endpoint": "GET /", "Email": {"Flagged": {"Terms": null}}});
        let message: Message = serde_json::from_value(sparse).unwrap();
        assert_eq!(message.severity, Severity::Unset);
    }
}
