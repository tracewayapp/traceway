use reqwest::blocking::{Client, RequestBuilder};
use serde::Deserialize;

use super::{Answer, Failure, required};
use crate::notifications::message::Message;

const MAX_TEXT: usize = 4096;
const TRUNCATED: &str = "\n\n[truncated]";

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Telegram {
    pub bot_token: String,
    pub chat_id: String,
}

impl Telegram {
    pub fn validate(&self) -> Result<(), String> {
        let token = self.bot_token.trim();
        required(token, "Telegram bot token is required")?;
        let well_formed = token.split_once(':').is_some_and(|(id, secret)| {
            let word = |c: u8| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_');
            !id.is_empty()
                && id.bytes().all(|c| c.is_ascii_digit())
                && !secret.is_empty()
                && secret.bytes().all(word)
        });
        if !well_formed {
            let reason = "Telegram bot token format looks invalid (expected '<id>:<secret>')";
            return Err(reason.into());
        }
        required(self.chat_id.trim(), "Telegram chat ID is required")
    }

    pub fn request(&self, client: &Client, message: &Message) -> RequestBuilder {
        client
            .post(format!(
                "https://api.telegram.org/bot{}/sendMessage",
                self.bot_token.trim()
            ))
            .form(&[
                ("chat_id", self.chat_id.as_str()),
                ("text", &text(message)),
                ("disable_web_page_preview", "true"),
            ])
    }

    pub(super) fn accept(answer: &Answer) -> Result<(), Failure> {
        if answer.status == 200 && answer.json()["ok"] == true {
            return Ok(());
        }
        Err(answer.refused("Telegram", &[400, 401, 403, 404]))
    }
}

/// The message with its link at the end, which stays when the rest has to be cut.
fn text(message: &Message) -> String {
    let Message { subject, body, .. } = message;
    let link = match message.url.as_str() {
        "" => String::new(),
        url => format!("\n\n{url}"),
    };
    let text = if subject.is_empty() {
        body.clone()
    } else {
        format!("{subject}\n\n{body}")
    };
    let room = MAX_TEXT.saturating_sub(link.chars().count());
    if text.chars().count() <= room {
        return text + &link;
    }
    let kept: String = text
        .chars()
        .take(room.saturating_sub(TRUNCATED.len()))
        .collect();
    kept + TRUNCATED + &link
}
