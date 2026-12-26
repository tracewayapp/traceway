//! The services a notification can be sent to: what each needs to be configured, how a message looks
//! there, and which of its answers mean that it arrived.

mod github;
mod pushover;
mod slack;
pub mod sms;
mod telegram;
mod webhook;

use std::{io::Read, sync::Arc, time::Duration};

use chrono::Utc;
use reqwest::{
    blocking::{Client, Request},
    redirect::Policy,
};
use serde::de::DeserializeOwned;
use serde_json::Value;

use crate::{
    egress,
    error::{Error, validation},
    json,
    models::message::Message,
    services::mail,
    synthetics::{failure, network},
};
use github::GitHub;
use pushover::Pushover;
use slack::Slack;
use sms::Sms;
use telegram::Telegram;
use webhook::Webhook;

const TIMEOUT: Duration = Duration::from_secs(10);
const MAX_ANSWER: u64 = 1 << 20;

/// Why a notification did not arrive.
#[derive(Debug)]
pub struct Failure {
    pub reason: String,
    /// Sending it again would fail the same way.
    pub permanent: bool,
}

impl From<String> for Failure {
    fn from(reason: String) -> Self {
        Self {
            reason,
            permanent: false,
        }
    }
}

/// A configured service.
#[derive(Clone, Debug)]
pub enum Adapter {
    Email(mail::Config),
    GitHub(GitHub),
    Pushover(Pushover),
    Slack(Slack),
    Sms(Sms),
    Telegram(Telegram),
    Webhook(Webhook),
}

impl Adapter {
    /// Reads the settings of a service. `None` when no service is called `kind`.
    pub fn read(kind: &str, config: &Value) -> Option<Result<Self, Error>> {
        fn settings<T: DeserializeOwned>(kind: &str, config: &Value) -> Result<T, Error> {
            json::object(config)
                .map_err(|error| validation(&format!("invalid {kind} config: {error}")))
        }
        Some(match kind {
            "email" => settings(kind, config).map(Self::Email),
            "github" => settings(kind, config).map(Self::GitHub),
            "pushover" => settings(kind, config).map(Self::Pushover),
            "slack" => settings(kind, config).map(Self::Slack),
            "sms" => settings(kind, config).map(Self::Sms),
            "telegram" => settings(kind, config).map(Self::Telegram),
            "webhook" => settings(kind, config).map(Self::Webhook),
            _ => return None,
        })
    }

    pub fn validate(&self) -> Result<(), Error> {
        match self {
            Self::Email(email) => email.validate(),
            Self::GitHub(github) => github.validate(),
            Self::Pushover(pushover) => pushover.validate(),
            Self::Slack(slack) => slack.validate(),
            Self::Sms(sms) => sms.validate(),
            Self::Telegram(telegram) => telegram.validate(),
            Self::Webhook(webhook) => webhook.validate(),
        }
        .map_err(|reason| validation(&reason))
    }

    pub fn send(&self, message: &Message) -> Result<(), Failure> {
        self.send_with(message, false)
    }

    pub fn send_public(&self, message: &Message) -> Result<(), Failure> {
        self.send_with(message, true)
    }

    fn send_with(&self, message: &Message, public_only: bool) -> Result<(), Failure> {
        match self {
            Self::Email(email) => {
                return email
                    .send(message)
                    .map_err(|error| error.to_string().into());
            }
            Self::Webhook(webhook) => return webhook.send(message),
            // The issue stays open for whoever works on it.
            Self::GitHub(_) if message.recovered => return Ok(()),
            _ => (),
        }
        let restricted = public_only && !network::private_notifications_allowed();
        let builder = if restricted {
            Client::builder()
                .no_proxy()
                .redirect(Policy::none())
                .dns_resolver(Arc::new(network::PublicDns))
        } else {
            egress::builder()
        };
        let client = builder
            .timeout(TIMEOUT)
            .build()
            .map_err(|error| error.to_string())?;
        let request = self.request(&client, message).map_err(|_| Failure {
            reason: format!("invalid {} request", self.name().to_lowercase()),
            permanent: true,
        })?;
        if restricted && let Err(error) = network::outbound(request.url().as_str()) {
            return Err(Failure {
                reason: error.reason().into(),
                permanent: true,
            });
        }
        let answer = self.exchange(&client, request)?;
        match self {
            Self::Slack(_) => Slack::accept(&answer),
            Self::Telegram(_) => Telegram::accept(&answer),
            Self::Pushover(_) => Pushover::accept(&answer),
            Self::Sms(sms) => sms.accept(&answer),
            _ => GitHub::accept(&answer),
        }
    }

    fn request(&self, client: &Client, message: &Message) -> anyhow::Result<Request> {
        let now = Utc::now().timestamp();
        let request = match self {
            Self::GitHub(github) => github.request(client, message)?,
            Self::Pushover(pushover) => pushover.request(client, message, now),
            Self::Slack(slack) => slack.request(client, message, now),
            Self::Sms(sms) => sms.request(client, message)?,
            Self::Telegram(telegram) => telegram.request(client, message),
            Self::Email(_) | Self::Webhook(_) => anyhow::bail!("sent another way"),
        };
        Ok(request.build().map_err(reqwest::Error::without_url)?)
    }

    fn exchange(&self, client: &Client, request: Request) -> Result<Answer, String> {
        let (method, url) = (request.method().clone(), request.url().clone());
        let response = client.execute(request).map_err(|error| {
            // The address of a Slack or Telegram request holds the credential.
            let secret = matches!(self, Self::Slack(_) | Self::Telegram(_));
            let cause = secret.then(|| failure::cause(&error, &url)).flatten();
            let text = cause.unwrap_or_else(|| failure::describe(error, &method, &url));
            format!("{} request failed: {text}", self.name())
        })?;
        let status = response.status().as_u16();
        let mut body = vec![];
        // The status says whether it arrived. An answer that breaks off is no reason to send it again.
        let _ = response.take(MAX_ANSWER).read_to_end(&mut body);
        Ok(Answer { status, body })
    }

    fn name(&self) -> &'static str {
        match self {
            Self::Email(_) => "email",
            Self::GitHub(_) => "GitHub",
            Self::Pushover(_) => "Pushover",
            Self::Slack(_) => "Slack",
            Self::Sms(_) => "twilio",
            Self::Telegram(_) => "Telegram",
            Self::Webhook(_) => "webhook",
        }
    }
}

struct Answer {
    status: u16,
    body: Vec<u8>,
}

impl Answer {
    fn json(&self) -> Value {
        serde_json::from_slice(&self.body).unwrap_or_default()
    }

    /// `permanent` are the statuses that will not change by asking again.
    fn refused(&self, name: &str, permanent: &[u16]) -> Failure {
        Failure {
            reason: format!("{name} returned status {}", self.status),
            permanent: permanent.contains(&self.status),
        }
    }
}

fn required(value: &str, reason: &str) -> Result<(), String> {
    if value.is_empty() {
        Err(reason.into())
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use serde_json::json;

    use super::*;

    fn request(kind: &str, config: Value) -> Request {
        let message = Message {
            subject: "x".repeat(300),
            body: "👋".repeat(5000),
            url: "https://example.test/a".into(),
            recovered: true,
            ..Message::default()
        };
        let adapter = Adapter::read(kind, &config).unwrap().unwrap();
        adapter.request(&Client::new(), &message).unwrap()
    }

    fn body(request: &Request) -> &[u8] {
        request.body().unwrap().as_bytes().unwrap()
    }

    fn form(kind: &str, config: Value) -> HashMap<String, String> {
        let request = request(kind, config);
        url::form_urlencoded::parse(body(&request))
            .into_owned()
            .collect()
    }

    #[test]
    fn a_long_message_is_cut_to_what_the_service_takes() {
        let telegram = form("telegram", json!({"botToken": "1:fake"}));
        assert_eq!(telegram["text"].chars().count(), 4096);
        assert!(telegram["text"].ends_with("[truncated]\n\nhttps://example.test/a"));

        let request = request(
            "github",
            json!({"owner": "o", "repo": "r", "labels": ["urgent"]}),
        );
        assert_eq!(request.url().path(), "/repos/o/r/issues");
        let issue: Value = serde_json::from_slice(body(&request)).unwrap();
        assert_eq!(issue["title"].as_str().unwrap().len(), 256);
        let text = issue["body"].as_str().unwrap();
        assert!(text.ends_with("[View in Traceway](https://example.test/a)"));
        assert_eq!(issue["labels"], json!(["urgent"]));
    }

    #[test]
    fn a_recovery_is_no_emergency() {
        let config = json!({"priority": 2, "retry": 30, "expire": 90});
        let push = form("pushover", config);
        assert_eq!(push["priority"], "0");
        assert!(!push.contains_key("retry"));
        assert_eq!(push["message"].chars().count(), 1024);
    }

    #[test]
    fn settings_have_to_fit() {
        let read = |config| Adapter::read("slack", &config).unwrap();
        assert!(read(json!({"webhookUrl": "https://x", "channel": null})).is_ok());
        assert!(read(json!({"webhookUrl": 1})).is_err());
        assert!(read(Value::Null).is_err());
        assert!(Adapter::read("pager", &json!({})).is_none());
    }
}
