use std::{
    collections::BTreeMap,
    time::{Duration, Instant},
};

use chrono::{SecondsFormat, Utc};
use hmac::{Hmac, Mac};
use reqwest::{
    Method,
    header::{CONTENT_TYPE, HOST, HeaderMap, HeaderName, HeaderValue, LOCATION},
    redirect::Policy,
};
use serde::Deserialize;
use serde_json::json;
use sha2::Sha256;
use url::{Host, Url};

use super::{Failure, required};
use crate::{egress, json::or_default, models::message::Message, synthetics::failure};

const MAX_REDIRECTS: usize = 3;
/// What a receiver answers to a payload it will never take. The delivery keeps the settings it was
/// queued with, so sending it again would fail the same way.
const REFUSED: [u16; 7] = [400, 401, 403, 404, 405, 410, 422];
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
        required(&self.url, "webhook URL is required")?;
        self.host().map(|_| ())
    }

    pub fn send(&self, message: &Message) -> Result<(), Failure> {
        let host = self.host().map_err(|reason| Failure {
            reason,
            permanent: true,
        })?;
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
            method => method.parse().map_err(|_| "invalid method".to_owned())?,
        };
        let origin =
            Url::parse(&self.url).map_err(|error| format!("webhook request failed: {error}"))?;
        let mut target = origin.clone();
        for _ in 0..=MAX_REDIRECTS {
            let mut headers = HeaderMap::new();
            headers.insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
            if trusted(&target, &origin) {
                self.authorize(&mut headers, host.as_deref(), &payload)?;
            }
            let request = client
                .request(method.clone(), target.clone())
                .timeout(deadline.saturating_duration_since(Instant::now()))
                .headers(headers)
                .body(payload.clone());
            let response = request.send().map_err(|error| {
                let cause = failure::cause(&error, &target)
                    .unwrap_or_else(|| error.without_url().to_string());
                format!("webhook request failed: {cause}")
            })?;
            let status = response.status().as_u16();
            if status >= 400 {
                return Err(Failure {
                    reason: format!("webhook returned status {status}"),
                    permanent: REFUSED.contains(&status),
                });
            }
            let location = response.headers().get(LOCATION);
            let location = location.and_then(|value| value.to_str().ok());
            match resend_target(status, &target, location) {
                Some(next) => target = next,
                None => return Ok(()),
            }
        }
        Err(format!("webhook redirected more than {MAX_REDIRECTS} times").into())
    }

    /// The host its headers name in place of the one in the URL.
    fn host(&self) -> Result<Option<String>, String> {
        let mut hosts = self
            .headers
            .iter()
            .filter(|(name, _)| name.eq_ignore_ascii_case("host"));
        let host = hosts.next().map(|(_, host)| host.trim_matches([' ', '\t']));
        if hosts.next().is_some() {
            return Err("specify Host only once in webhook headers".into());
        }
        let Some(host) = host.filter(|host| !host.is_empty()) else {
            return Ok(None);
        };
        let host = authority(host).ok_or("invalid webhook Host header")?;
        Ok(Some(host))
    }

    /// Adds what only the receiver may see: its own headers and the signature.
    fn authorize(
        &self,
        headers: &mut HeaderMap,
        host: Option<&str>,
        payload: &str,
    ) -> Result<(), String> {
        for (name, value) in &self.headers {
            let name: HeaderName = name
                .parse()
                .map_err(|_| format!("invalid webhook header name {name:?}"))?;
            if name != HOST {
                headers.insert(&name, header_value(value, name.as_str())?);
            }
        }
        if let Some(host) = host {
            headers.insert(HOST, header_value(host, "host")?);
        }
        if !self.secret.is_empty() {
            let mut mac = Hmac::<Sha256>::new_from_slice(self.secret.as_bytes())
                .map_err(|error| error.to_string())?;
            mac.update(payload.as_bytes());
            let signature = hex::encode(mac.finalize().into_bytes());
            let signature = header_value(&format!("sha256={signature}"), "signature")?;
            headers.insert("x-traceway-signature", signature);
        }
        Ok(())
    }
}

fn header_value(value: &str, name: &str) -> Result<HeaderValue, String> {
    HeaderValue::from_str(value).map_err(|_| format!("invalid webhook header value for {name}"))
}

/// `text` as a `Host` header names a host: ASCII, with the port if there is one.
fn authority(text: &str) -> Option<String> {
    // The last colon of a bracketed IPv6 address may be inside of it.
    let (name, port) = match text.rsplit_once(':') {
        Some((name, port)) if !port.ends_with(']') => (name, Some(port)),
        _ => (text, None),
    };
    // A quote is no part of a name, though URLs allow it.
    if name.contains('"') || port.is_some_and(|port| port.parse::<u16>().is_err()) {
        return None;
    }
    let parsed = Host::parse(name).ok()?;
    let name = if name.is_ascii() {
        name.to_owned()
    } else {
        parsed.to_string()
    };
    Some(match port {
        Some(port) => format!("{name}:{port}"),
        None => name,
    })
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

/// Whether `url` may see the credentials meant for `origin`: not elsewhere, and never in the clear
/// when the channel asks for https.
fn trusted(url: &Url, origin: &Url) -> bool {
    same_site(url, origin) && (url.scheme() == "https" || origin.scheme() != "https")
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
    fn a_host_header_names_a_host_and_nothing_else() {
        for (text, host) in [
            ("hooks.example.com", "hooks.example.com"),
            ("Hooks.example.com:8443", "Hooks.example.com:8443"),
            ("[::1]:8443", "[::1]:8443"),
            ("[::1]", "[::1]"),
            ("münchen.example:81", "xn--mnchen-3ya.example:81"),
        ] {
            assert_eq!(authority(text).as_deref(), Some(host));
        }
        for text in [
            "not a host",
            "hooks.example.com/path",
            "user@hooks.example.com",
            "bad\"host",
            "<bad>",
            ":8080",
            "::1",
            "hooks.example.com:abc",
            "hooks.example.com\r\nX-Injected: 1",
            "\r\n",
        ] {
            assert_eq!(authority(text), None, "{text:?}");
        }
    }

    #[test]
    fn a_host_is_named_once() {
        let webhook = |headers: &[(&str, &str)]| Webhook {
            url: "https://example.com".into(),
            headers: headers
                .iter()
                .map(|(name, value)| ((*name).into(), (*value).into()))
                .collect(),
            ..Webhook::default()
        };
        assert_eq!(webhook(&[("X-Host", "a")]).host(), Ok(None));
        assert_eq!(webhook(&[("Host", " \t ")]).host(), Ok(None));
        assert_eq!(
            webhook(&[("host", " a:1\t")]).host(),
            Ok(Some("a:1".into()))
        );
        assert!(webhook(&[("Host", "a"), ("host", "b")]).validate().is_err());
    }

    #[test]
    fn a_site_includes_what_is_below_it() {
        let same = |a, b| same_site(&Url::parse(a).unwrap(), &Url::parse(b).unwrap());
        assert!(same("http://A.Example.com/", "http://example.com/x"));
        assert!(!same("http://badexample.com/", "http://example.com/"));
    }

    #[test]
    fn credentials_stay_encrypted_and_on_the_site() {
        let trusted = |a, b| trusted(&Url::parse(a).unwrap(), &Url::parse(b).unwrap());
        assert!(trusted("https://api.example.com/", "https://example.com/"));
        assert!(trusted("https://example.com/", "http://example.com/"));
        assert!(trusted("http://example.com/", "http://example.com/"));
        assert!(!trusted("http://example.com/", "https://example.com/"));
        assert!(!trusted("https://other.test/", "https://example.com/"));
    }
}
