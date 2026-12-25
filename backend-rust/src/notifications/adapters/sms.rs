use std::env;

use anyhow::{Context, ensure};
use reqwest::blocking::{Client, RequestBuilder};
use serde::{Deserialize, Serialize};
use url::Url;

use super::{Answer, Failure};
use crate::notifications::message::{Message, Severity};

pub const UNAVAILABLE: &str =
    "SMS is not available on this Traceway instance because no Twilio credentials are configured.";

/// What Twilio answers about a number that can never be reached: an invalid one, one whose owner
/// replied STOP, and a landline. A delivery keeps the number it was queued with. Its other codes are
/// about the account or the load, which can change before the next try.
const UNREACHABLE: [i64; 3] = [21211, 21610, 21614];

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

    pub(super) fn accept(&self, answer: &Answer) -> Result<(), Failure> {
        let status = answer.status;
        if (200..300).contains(&status) {
            return Ok(());
        }
        let refusal: Refusal = serde_json::from_slice(&answer.body).unwrap_or_default();
        let mut reason = format!("Twilio returned status {status}");
        if !refusal.message.is_empty() {
            let message = refusal.message.replace(&self.phone_number, &self.masked());
            reason += &format!(" (code {}): {message}", refusal.code);
        }
        Err(Failure {
            reason,
            permanent: status == 400 && UNREACHABLE.contains(&refusal.code),
        })
    }

    /// The end of the number, for texts that others than its owner read.
    pub fn masked(&self) -> String {
        let number = &self.phone_number;
        match number.ceil_char_boundary(number.len().saturating_sub(4)) {
            0 => "***".into(),
            end => format!("***{}", &number[end..]),
        }
    }
}

/// Why Twilio did not take a message.
#[derive(Default, Deserialize)]
#[serde(default)]
struct Refusal {
    code: i64,
    message: String,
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_number_that_cannot_be_reached_is_given_up() {
        let sms = Sms {
            phone_number: "+12025550123".into(),
        };
        let refused = |status, body: &str| {
            let body = body.as_bytes().to_vec();
            sms.accept(&Answer { status, body }).unwrap_err()
        };
        let invalid = refused(
            400,
            r#"{"code":21211,"message":"Invalid 'To' Phone Number: +12025550123"}"#,
        );
        assert!(invalid.permanent);
        assert_eq!(
            invalid.reason,
            "Twilio returned status 400 (code 21211): Invalid 'To' Phone Number: ***0123"
        );
        for code in [21610, 21614] {
            assert!(refused(400, &format!(r#"{{"code":{code}}}"#)).permanent);
        }
        for (status, body) in [
            (400, r#"{"code":21611,"message":"queue is full"}"#),
            (400, r#"{"code":21608,"message":"unverified"}"#),
            (400, "<html>bad request</html>"),
            (401, r#"{"code":20003}"#),
            (429, r#"{"code":21211}"#),
            (502, "upstream"),
        ] {
            assert!(!refused(status, body).permanent, "{status} {body}");
        }
    }
}
