//! The HTTP API of a Traceway instance.
use crate::error::{Failure, Kind, Result};
pub use reqwest::Method;
use reqwest::{blocking::Client, header, redirect};
use serde_json::Value;
use std::{error::Error, time::Duration};
use url::{Url, form_urlencoded::byte_serialize};

const TIMEOUT: Duration = Duration::from_secs(40);
const USER_AGENT: &str = "traceway-cli/0.1";

pub type Query<'a> = &'a [(&'a str, &'a str)];

/// Asks the API with the credentials it holds.
pub trait Api {
    fn send(&mut self, method: Method, path: &str, query: Query, body: Body) -> Result;

    fn get(&mut self, path: &str, query: Query) -> Result {
        self.send(Method::GET, path, query, Body::None)
    }

    fn post(&mut self, path: &str, query: Query, body: Value) -> Result {
        self.send(Method::POST, path, query, Body::Json(body))
    }
}

impl<A: Api + ?Sized> Api for &mut A {
    fn send(&mut self, method: Method, path: &str, query: Query, body: Body) -> Result {
        (**self).send(method, path, query, body)
    }
}

pub enum Body {
    None,
    Json(Value),
    /// The Loki API takes its queries as a form.
    LokiForm(Value),
}

/// The address of an instance as someone typed it, without what an address cannot have.
pub fn address(text: &str) -> Option<String> {
    let url = Url::parse(text.trim()).ok()?;
    let plain = matches!(url.scheme(), "http" | "https")
        && url.username().is_empty()
        && url.password().is_none()
        && url.query().is_none()
        && url.fragment().is_none();
    plain.then(|| url.as_str().trim_end_matches('/').to_owned())
}

/// Encodes an id as one segment of a path.
pub fn segment(id: &str) -> String {
    let encoded: String = byte_serialize(id.as_bytes()).collect();
    encoded.replace('+', "%20")
}

/// An instance, without credentials.
pub struct Instance {
    client: Client,
    url: String,
}

impl Instance {
    pub fn new(url: &str) -> reqwest::Result<Self> {
        let client = Client::builder()
            .timeout(TIMEOUT)
            .redirect(redirect::Policy::none())
            .user_agent(USER_AGENT)
            .build()?;
        let url = url.trim_end_matches('/').to_owned();
        Ok(Self { client, url })
    }

    pub fn url(&self) -> &str {
        &self.url
    }

    pub fn get(&self, token: &str, path: &str) -> Result {
        self.send(token, Method::GET, path, &[], &Body::None)
    }

    /// Sends JSON to a route that takes no token.
    pub fn post(&self, path: &str, body: Value) -> Result {
        self.send("", Method::POST, path, &[], &Body::Json(body))
    }

    pub fn send(
        &self,
        token: &str,
        method: Method,
        path: &str,
        query: Query,
        body: &Body,
    ) -> Result {
        let mut request = self
            .client
            .request(method, format!("{}/api/{path}", self.url))
            .query(query)
            .header(header::ACCEPT, "application/json");
        request = match body {
            Body::None => request.header(header::CONTENT_TYPE, "application/json"),
            Body::Json(value) => request.json(value),
            Body::LokiForm(value) => request
                .header("X-Loki-Response-Encoding-Flags", "categorize-labels")
                .form(value),
        };
        if !token.is_empty() {
            request = request.bearer_auth(token);
        }
        let response = request.send().map_err(unreachable)?;
        let status = response.status();
        let answer = response.bytes().map_err(unreachable)?;
        if !status.is_success() {
            return Err(refusal(status.as_u16(), &answer));
        }
        serde_json::from_slice(&answer).map_err(|e| {
            let message = format!("the server's answer is not JSON: {e}");
            Failure::new(Kind::NotJson, message).without_hint()
        })
    }
}

fn unreachable(error: reqwest::Error) -> Failure {
    let mut message = error.to_string();
    let mut cause = error.source();
    while let Some(error) = cause {
        message += &format!(": {error}");
        cause = error.source();
    }
    Failure::new(Kind::ConnectionFailed, message)
        .hint("check that the Traceway URL is reachable and the network is up")
}

fn refusal(status: u16, answer: &[u8]) -> Failure {
    let detail = serde_json::from_slice::<Value>(answer).unwrap_or_default()["error"]
        .as_str()
        .unwrap_or_default()
        .to_owned();
    let failure = match status {
        401 => expired(),
        403 if detail.is_empty() => {
            Failure::new(Kind::Forbidden, "permission denied").without_hint()
        }
        403 => Failure::new(Kind::Forbidden, detail.as_str()).without_hint(),
        404 => Failure::new(Kind::NotFound, "resource not found").without_hint(),
        429 => Failure::new(
            Kind::RateLimited,
            "rate limit exceeded \u{2014} slow down or retry later",
        )
        .without_hint(),
        _ => {
            let kind = if status >= 500 {
                Kind::Server
            } else {
                Kind::Api
            };
            let mut message = format!("traceway API error: status {status}");
            let answer = String::from_utf8_lossy(answer);
            if !answer.trim().is_empty() {
                message += &format!(": {}", answer.trim());
            }
            Failure::new(kind, message).without_hint()
        }
    };
    Failure { detail, ..failure }
}

/// The server no longer takes the token.
pub fn expired() -> Failure {
    Failure::new(Kind::TokenExpired, "session expired or invalid")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sorts_refusals() {
        for (status, answer, kind, message) in [
            (401, "", Kind::TokenExpired, "session expired or invalid"),
            (403, "", Kind::Forbidden, "permission denied"),
            (
                403,
                r#"{"error":"read only"}"#,
                Kind::Forbidden,
                "read only",
            ),
            (422, " no ", Kind::Api, "traceway API error: status 422: no"),
            (500, "", Kind::Server, "traceway API error: status 500"),
        ] {
            let failure = refusal(status, answer.as_bytes());
            assert_eq!((failure.kind, failure.message.as_str()), (kind, message));
        }
        let failure = refusal(400, br#"{"error":"slow_down"}"#);
        assert_eq!(failure.detail, "slow_down");
    }

    #[test]
    fn addresses() {
        let read = |text| address(text);
        assert_eq!(
            read(" https://a.example/ ").as_deref(),
            Some("https://a.example")
        );
        assert_eq!(
            read("http://A.example:80/x/").as_deref(),
            Some("http://a.example/x")
        );
        for text in [
            "",
            "a.example",
            "ftp://a",
            "https://u@a",
            "https://:p@a",
            "https://a?b",
            "https://a#b",
        ] {
            assert_eq!(read(text), None, "{text}");
        }
    }

    #[test]
    fn a_url_that_is_none_cannot_be_reached() {
        let instance = Instance::new("nowhere").unwrap();
        let failure = instance.post("login", Value::Null).unwrap_err();
        assert_eq!(failure.kind, Kind::ConnectionFailed);
    }
}
