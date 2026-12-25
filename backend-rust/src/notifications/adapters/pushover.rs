use reqwest::blocking::{Client, RequestBuilder};
use serde::Deserialize;

use super::{Answer, Failure, required};
use crate::notifications::message::Message;

/// The priority that repeats until somebody acknowledges it.
const EMERGENCY: i64 = 2;
const MIN_RETRY: i64 = 30;
const MAX_EXPIRE: i64 = 10800;
const DEFAULT_EXPIRE: i64 = 3600;

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Pushover {
    pub user_key: String,
    pub app_token: String,
    pub device: String,
    pub priority: i64,
    pub retry: i64,
    pub expire: i64,
    pub sound: String,
    pub ttl: i64,
    pub html: bool,
    pub callback: String,
}

impl Pushover {
    pub fn validate(&self) -> Result<(), String> {
        required(&self.user_key, "Pushover user key is required")?;
        required(&self.app_token, "Pushover app token is required")?;
        let Self { retry, expire, .. } = self;
        if self.priority != EMERGENCY {
            Ok(())
        } else if *retry < MIN_RETRY {
            Err(format!(
                "Pushover retry must be at least {MIN_RETRY} seconds"
            ))
        } else if !(1..=MAX_EXPIRE).contains(expire) {
            Err(format!(
                "Pushover expire must be between 1 and {MAX_EXPIRE} seconds"
            ))
        } else if retry >= expire {
            Err(format!(
                "Pushover retry ({retry}s) must be less than expire ({expire}s)"
            ))
        } else {
            Ok(())
        }
    }

    pub fn request(&self, client: &Client, message: &Message, now: i64) -> RequestBuilder {
        let priority = if message.recovered { 0 } else { self.priority };
        let emergency = priority == EMERGENCY;
        let mut form = vec![
            ("token", self.app_token.clone()),
            ("user", self.user_key.clone()),
            ("message", shortened(&message.body, 1024)),
            ("priority", priority.to_string()),
            ("timestamp", now.to_string()),
        ];
        let optional = [
            ("url", message.url.clone()),
            ("title", shortened(&message.subject, 250)),
            ("device", self.device.clone()),
            ("sound", self.sound.clone()),
        ];
        form.extend(optional.into_iter().filter(|(_, value)| !value.is_empty()));
        if self.html {
            form.push(("html", "1".into()));
        }
        if self.ttl > 0 {
            form.push(("ttl", self.ttl.to_string()));
        }
        if emergency {
            let expire = match self.expire {
                ..1 => DEFAULT_EXPIRE,
                expire => expire.min(MAX_EXPIRE),
            };
            form.push(("retry", self.retry.max(MIN_RETRY).to_string()));
            form.push(("expire", expire.to_string()));
            if !self.callback.is_empty() {
                form.push(("callback", self.callback.clone()));
            }
        }
        client
            .post("https://api.pushover.net/1/messages.json")
            .header("User-Agent", "Traceway/1.0")
            .form(&form)
    }

    pub(super) fn accept(answer: &Answer) -> Result<(), Failure> {
        let reply: Reply = serde_json::from_slice(&answer.body).unwrap_or_default();
        let reason = match answer.status {
            200 if reply.status == 1 => return Ok(()),
            200 => {
                let body = String::from_utf8_lossy(&answer.body);
                format!("Pushover returned unexpected response: {body}")
            }
            429 => "Pushover rate limit exceeded (monthly quota exhausted)".into(),
            status if reply.errors.is_empty() => format!("Pushover returned status {status}"),
            status => format!("Pushover returned {status}: {}", reply.errors.join("; ")),
        };
        Err(Failure {
            reason,
            permanent: answer.status == 400,
        })
    }
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Reply {
    status: i64,
    errors: Vec<String>,
}

fn shortened(text: &str, max: usize) -> String {
    if text.chars().count() <= max {
        return text.into();
    }
    text.chars().take(max - 1).chain(['…']).collect()
}
