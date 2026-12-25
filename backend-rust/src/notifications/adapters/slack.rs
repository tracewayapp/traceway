use reqwest::blocking::{Client, RequestBuilder};
use serde::Deserialize;
use serde_json::json;

use super::{Answer, Failure, required};
use crate::notifications::message::{Message, Severity};

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Slack {
    pub webhook_url: String,
    pub channel: String,
    pub username: String,
}

impl Slack {
    pub fn validate(&self) -> Result<(), String> {
        required(&self.webhook_url, "Slack webhook URL is required")
    }

    pub fn request(&self, client: &Client, message: &Message, now: i64) -> RequestBuilder {
        let color = match message.severity {
            _ if message.recovered => "#4CAF50",
            Severity::Warning => "#FF9800",
            Severity::Critical => "#F44336",
            Severity::Info | Severity::Unset => "#2196F3",
        };
        let mut attachment = json!({
            "color": color,
            "title": message.subject,
            "text": message.body,
            "footer": "Traceway Alerts",
            "ts": now,
        });
        if let Some(url) = message.absolute_url() {
            attachment["title_link"] = json!(url);
        }
        let username = Some(self.username.as_str()).filter(|name| !name.is_empty());
        let mut post = json!({
            "username": username.unwrap_or("Traceway"),
            "attachments": [attachment],
        });
        if !self.channel.is_empty() {
            post["channel"] = json!(self.channel);
        }
        client.post(&self.webhook_url).json(&post)
    }

    pub(super) fn accept(answer: &Answer) -> Result<(), Failure> {
        if answer.status == 200 {
            return Ok(());
        }
        let mut failure = answer.refused("Slack", &[400, 403, 404, 410]);
        // Slack answers with a word such as `no_team`. Anything else is a page of somebody in between.
        let code = str::from_utf8(&answer.body).unwrap_or_default().trim();
        if (1..=100).contains(&code.len())
            && code.bytes().all(|c| c.is_ascii_lowercase() || c == b'_')
        {
            failure.reason += &format!(": {code}");
        }
        Err(failure)
    }
}
