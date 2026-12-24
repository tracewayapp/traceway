use std::env;

use anyhow::{Context, ensure};
use reqwest::blocking::{Client, RequestBuilder};
use serde::{Deserialize, Serialize};
use url::Url;

use super::{Answer, Failure};
use crate::monitor::message::{Message, Severity};

pub const UNAVAILABLE: &str =
    "SMS is not available on this Traceway instance because no Twilio credentials are configured.";

/// A longer subject would cost a second message.
const MAX_SUBJECT: usize = 110;

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Sms {
    pub phone_number: String,
}

/// Whether the operator configured Twilio.
pub fn enabled() -> bool {
    setting("TWILIO_ACCOUNT_SID").is_some()
        && setting("TWILIO_AUTH_TOKEN").is_some()
        && (setting("TWILIO_FROM_NUMBER").is_some()
            || setting("TWILIO_MESSAGING_SERVICE_SID").is_some())
}

fn setting(name: &str) -> Option<String> {
    env::var(name).ok().filter(|value| !value.is_empty())
}

impl Sms {
    pub fn validate(&self) -> Result<(), String> {
        let digits = self.phone_number.strip_prefix('+').unwrap_or_default();
        let international = (2..=15).contains(&digits.len())
            && !digits.starts_with('0')
            && digits.bytes().all(|b| b.is_ascii_digit());
        if international {
            Ok(())
        } else {
            Err(
                "The phone number must be in international E.164 format (e.g. +12025550123)."
                    .into(),
            )
        }
    }

    pub fn request(&self, client: &Client, message: &Message) -> anyhow::Result<RequestBuilder> {
        ensure!(enabled(), UNAVAILABLE);
        self.validate().map_err(anyhow::Error::msg)?;
        let account = setting("TWILIO_ACCOUNT_SID").context("no account")?;
        let sender = match setting("TWILIO_MESSAGING_SERVICE_SID") {
            Some(service) => ("MessagingServiceSid", service),
            None => ("From", setting("TWILIO_FROM_NUMBER").context("no sender")?),
        };
        let mut url = Url::parse("https://api.twilio.com")?;
        if let Ok(mut path) = url.path_segments_mut() {
            path.extend(["2010-04-01", "Accounts", &account, "Messages.json"]);
        }
        let form = [
            ("To", self.phone_number.clone()),
            ("Body", text(message)),
            sender,
        ];
        Ok(client
            .post(url)
            .basic_auth(account, setting("TWILIO_AUTH_TOKEN"))
            .form(&form))
    }

    pub(super) fn accept(answer: &Answer) -> Result<(), Failure> {
        match answer.status {
            200..300 => Ok(()),
            _ => Err(answer.refused("Twilio", &[])),
        }
    }
}

fn text(message: &Message) -> String {
    let tag = match message.severity {
        Severity::Critical => "[Traceway CRITICAL]",
        Severity::Warning => "[Traceway WARNING]",
        Severity::Info | Severity::Unset => "[Traceway]",
    };
    let subject = &message.subject;
    let mut text = if subject.len() > MAX_SUBJECT {
        let end = subject.floor_char_boundary(MAX_SUBJECT - 1);
        format!("{tag} {}…", &subject[..end])
    } else {
        format!("{tag} {subject}")
    };
    if !message.url.is_empty() {
        text += &format!(" Ack: {}", message.url);
    }
    text
}
