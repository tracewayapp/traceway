use std::{
    collections::BTreeMap,
    time::{Duration, Instant},
};

use chrono::{SecondsFormat, Utc};
use hmac::{Hmac, Mac};
use reqwest::{Method, blocking::RequestBuilder, header::LOCATION, redirect::Policy};
use serde::Deserialize;
use serde_json::json;
use sha2::Sha256;
use url::Url;

use super::required;
use crate::{
    egress,
    json::or_default,
    monitor::{failure, message::Message},
};

const MAX_REDIRECTS: usize = 3;
/// For the request and everything it is redirected to.
const TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default)]
pub struct Webhook {
    pub url: String,
    pub method: String,
    #[serde(deserialize_with = "or_default")]
    pub headers: BTreeMap<String, String>,
    pub secret: String,
}

impl Webhook {
    pub fn validate(&self) -> Result<(), String> {
        required(&self.url, "webhook URL is required")
    }

    pub fn send(&self, message: &Message) -> Result<(), String> {
        let payload = json!({
            "subject": message.subject,
            "body": message.body,
            "severity": message.severity,
            "ruleName": message.rule_name,
            "ruleType": message.rule_type,
            "url": message.url,
            "timestamp": Utc::now().to_rfc3339_opts(SecondsFormat::Secs, true),
        })
        .to_string();
        let deadline = Instant::now() + TIMEOUT;
        let client = egress::builder()
            .redirect(Policy::none())
            .build()
            .map_err(|error| error.to_string())?;
        let method = match self.method.as_str() {
            "" => Method::POST,
            method => method.parse().map_err(|_| "invalid method")?,
        };
        let origin =
            Url::parse(&self.url).map_err(|error| format!("webhook request failed: {error}"))?;
        let mut target = origin.clone();
        for _ in 0..=MAX_REDIRECTS {
            let mut request = client
                .request(method.clone(), target.clone())
                .timeout(deadline.saturating_duration_since(Instant::now()))
                .header("Content-Type", "application/json");
            if same_site(&target, &origin) {
                request = self.authorized(request, &payload)?;
            }
            let response = request.body(payload.clone()).send().map_err(|error| {
                let cause = failure::cause(&error, &target)
                    .unwrap_or_else(|| error.without_url().to_string());
                format!("webhook request failed: {cause}")
            })?;
            let status = response.status().as_u16();
            if status >= 400 {
                return Err(format!("webhook returned status {status}"));
            }
            let location = response.headers().get(LOCATION);
            let location = location.and_then(|value| value.to_str().ok());
            match resend_target(status, &target, location) {
                Some(next) => target = next,
                None => return Ok(()),
            }
        }
        Err(format!(
            "webhook redirected more than {MAX_REDIRECTS} times"
        ))
    }

    /// Adds what only the receiver may see: its own headers and the signature.
    fn authorized(&self, request: RequestBuilder, payload: &str) -> Result<RequestBuilder, String> {
        let mut request = self.headers.iter().fold(request, |request, (name, value)| {
            request.header(name, value)
        });
        if !self.secret.is_empty() {
            let mut mac = Hmac::<Sha256>::new_from_slice(self.secret.as_bytes())
                .map_err(|error| error.to_string())?;
            mac.update(payload.as_bytes());
            let signature = hex::encode(mac.finalize().into_bytes());
            request = request.header("X-Traceway-Signature", format!("sha256={signature}"));
        }
        Ok(request)
    }
}

/// Where the payload has to be sent again. A 301, 307 or 308 asks for that. A 302 or 303 is the
/// receiver pointing at its answer, as Apps Script does, so the payload has arrived, unless it only
/// moves the same site to https.
fn resend_target(status: u16, from: &Url, location: Option<&str>) -> Option<Url> {
    let next = from.join(location?).ok()?;
    match status {
        301 | 307 | 308 => Some(next),
        302 | 303 => {
            let upgrade = from.scheme() == "http" && next.scheme() == "https";
            (upgrade && same_site(&next, from)).then_some(next)
        }
        _ => None,
    }
}

/// Whether `url` is on the host of `origin` or below it.
fn same_site(url: &Url, origin: &Url) -> bool {
    match (url.host_str(), origin.host_str()) {
        (Some(host), Some(origin)) => host == origin || host.ends_with(&format!(".{origin}")),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_some_redirects_ask_for_the_payload_again() {
        let from = Url::parse("http://hooks.example.com/a").unwrap();
        let next = |status, location| resend_target(status, &from, Some(location));
        let to = |url: &str| Some(Url::parse(url).unwrap());
        assert_eq!(next(307, "/b"), to("http://hooks.example.com/b"));
        assert_eq!(next(301, "https://other.test/"), to("https://other.test/"));
        assert_eq!(next(302, "/result"), None);
        assert_eq!(next(303, "https://elsewhere.test/"), None);
        let upgraded = "https://api.hooks.example.com/a";
        assert_eq!(next(302, upgraded), to(upgraded));
        assert_eq!(next(200, "/b"), None);
        assert_eq!(resend_target(308, &from, None), None);
    }

    #[test]
    fn a_site_includes_what_is_below_it() {
        let same = |a, b| same_site(&Url::parse(a).unwrap(), &Url::parse(b).unwrap());
        assert!(same("http://A.Example.com/", "http://example.com/x"));
        assert!(!same("http://badexample.com/", "http://example.com/"));
    }
}
