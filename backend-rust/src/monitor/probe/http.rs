//! The HTTP probe and what it expects of the answer.

use std::{
    collections::BTreeMap,
    error::Error,
    io::{self, ErrorKind, Read},
    sync::Arc,
    time::{Duration, Instant},
};

use base64::{Engine, engine::general_purpose::STANDARD};
use openssl::x509::X509;
use reqwest::{
    Method, Version,
    blocking::{Client, Request, Response},
    header::{
        AUTHORIZATION, CONNECTION, CONTENT_LENGTH, CONTENT_TYPE, HeaderMap, HeaderName,
        HeaderValue, TRANSFER_ENCODING, USER_AGENT,
    },
    redirect::Policy,
    tls::TlsInfo,
};
use serde::Deserialize;
use url::Url;

use super::{Measurement, host, redirect::Journey};
use crate::{
    egress,
    error::{Result, validation},
    json::or_default,
    monitor::{failure, network},
    query::go_regex,
};

/// How much of a body is read and searched.
const MAX_BODY: u64 = 1 << 20;

#[derive(Default, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
pub struct Http {
    url: String,
    method: String,
    headers: BTreeMap<String, String>,
    auth: Auth,
    body: String,
    body_content_type: String,
    follow_redirects: bool,
    skip_tls_verify: bool,
    assertions: Assertions,
}

/// `kind` is `basic`, `bearer`, `header` or anything else for none.
#[derive(Default, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
struct Auth {
    #[serde(rename = "type")]
    kind: String,
    username: String,
    password: String,
    token: String,
    header_name: String,
    header_value: String,
}

#[derive(Default, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
struct Assertions {
    /// Any below 400 when empty.
    #[serde(deserialize_with = "or_default")]
    status_codes: Vec<i64>,
    body_contains: String,
    body_regex: String,
    max_response_time_ms: i64,
    tls_min_days_remaining: i64,
}

pub fn millis(since: Instant) -> f64 {
    since.elapsed().as_micros() as f64 / 1000.
}

impl Http {
    pub fn validate(&self) -> Result<()> {
        let raw = self.url.trim();
        if raw.is_empty() {
            return Err(validation("URL is required."));
        }
        let url = Url::parse(raw)
            .ok()
            .filter(|url| matches!(url.scheme(), "http" | "https") && url.has_host())
            .ok_or_else(|| validation("The URL must be a valid http:// or https:// address."))?;
        if self.method().is_none() {
            return Err(validation(
                "Method must be one of: GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS.",
            ));
        }
        self.assertions.validate()?;
        if network::restricted() {
            network::validate(&url)?;
        }
        Ok(())
    }

    /// The Host header to send instead of the one of the address. It is checked apart from the rest,
    /// because probes saved before there was a check stay editable.
    pub fn host(&self) -> Result<Option<String>, &'static str> {
        let mut named = self.headers.iter().filter(|(name, _)| host::is(name));
        let mut value = named.next().map(|(_, value)| value);
        if named.next().is_some() {
            return Err("Specify Host only once in the request headers.");
        }
        if self.auth.kind == "header" && host::is(&self.auth.header_name) {
            value = Some(&self.auth.header_value);
        }
        value.map(|value| host::check(value)).transpose()
    }

    fn method(&self) -> Option<Method> {
        let method = match self.method.to_uppercase().as_str() {
            "" | "GET" => Method::GET,
            "HEAD" => Method::HEAD,
            "POST" => Method::POST,
            "PUT" => Method::PUT,
            "PATCH" => Method::PATCH,
            "DELETE" => Method::DELETE,
            "OPTIONS" => Method::OPTIONS,
            _ => return None,
        };
        Some(method)
    }

    pub fn repeatable(&self) -> bool {
        self.method().is_some_and(|method| method.is_safe())
    }

    /// The latency is that from the request to the end of its answer, and stays 0 when nothing was sent.
    pub fn run(&self, timeout: Duration, measured: &mut Measurement) -> Result<(), String> {
        self.validate()
            .map_err(|error| error.message().to_owned())?;
        let host = self.host()?;
        let client = self.client(timeout).map_err(|error| error.to_string())?;
        let request = self.request(&client)?;
        let journey = Journey {
            client: &client,
            host: host.as_deref(),
            follow: self.follow_redirects,
            skip_tls_verify: self.skip_tls_verify,
            deadline: Instant::now() + timeout,
        };
        let sent = Instant::now();
        let response = journey
            .send(request)
            .inspect_err(|_| measured.latency_ms = millis(sent))?;
        measured.status_code = response.status().as_u16();
        let tls = response.extensions().get::<TlsInfo>();
        if let Some(der) = tls.and_then(TlsInfo::peer_certificate)
            && let Ok(certificate) = X509::from_der(der)
        {
            measured.certificate(&certificate);
        }
        let body = read(response);
        measured.latency_ms = millis(sent);
        let failures = self.assertions.failures(&body?, measured);
        if failures.is_empty() {
            Ok(())
        } else {
            Err(failures.join("; "))
        }
    }

    fn client(&self, timeout: Duration) -> reqwest::Result<Client> {
        let builder = egress::trusted(Client::builder())
            .tls_info(true)
            .http1_title_case_headers()
            .no_proxy()
            .timeout(timeout)
            .redirect(Policy::none())
            .danger_accept_invalid_certs(self.skip_tls_verify);
        // A proxy would dial for us, wherever the name leads.
        if network::restricted() {
            builder.dns_resolver(Arc::new(network::PublicDns)).build()
        } else {
            builder.proxy(egress::proxy()).build()
        }
    }

    fn request(&self, client: &Client) -> Result<Request, String> {
        let method = self.method().ok_or("invalid method")?;
        let mut request = client
            .request(method, self.url.trim())
            .headers(self.headers()?);
        if !self.body.is_empty() {
            request = request.body(self.body.clone());
        }
        request
            .build()
            .map_err(|error| error.without_url().to_string())
    }

    fn headers(&self) -> Result<HeaderMap, String> {
        let mut headers = HeaderMap::new();
        let mut set = |name: &str, value: &str| -> Result<(), String> {
            if name.trim().is_empty() || host::is(name) {
                return Ok(());
            }
            let key = HeaderName::from_bytes(name.as_bytes())
                .map_err(|_| format!("invalid header name {name:?}"))?;
            let value = HeaderValue::from_str(value)
                .map_err(|_| format!("invalid value of the header {name:?}"))?;
            headers.insert(key, value);
            Ok(())
        };
        for (name, value) in &self.headers {
            set(name, value)?;
        }
        let auth = &self.auth;
        match auth.kind.as_str() {
            "basic" => {
                let user = STANDARD.encode(format!("{}:{}", auth.username, auth.password));
                set(AUTHORIZATION.as_str(), &format!("Basic {user}"))?;
            }
            "bearer" => set(AUTHORIZATION.as_str(), &format!("Bearer {}", auth.token))?,
            "header" => set(&auth.header_name, &auth.header_value)?,
            _ => (),
        }
        set("X-Traceway-Synthetics", "1")?;
        set(CONNECTION.as_str(), "close")?;
        let absent = |headers: &HeaderMap, name| headers.get(name).is_none_or(|v| v.is_empty());
        if !self.body.is_empty()
            && !self.body_content_type.is_empty()
            && absent(&headers, CONTENT_TYPE)
        {
            let value = HeaderValue::from_str(&self.body_content_type)
                .map_err(|_| "invalid content type of the body")?;
            headers.insert(CONTENT_TYPE, value);
        }
        if absent(&headers, USER_AGENT) {
            let agent = HeaderValue::from_static("Traceway-Synthetics/1.0");
            headers.insert(USER_AGENT, agent);
        }
        Ok(headers)
    }
}

impl Assertions {
    fn validate(&self) -> Result<()> {
        if go_regex::compile(&self.body_regex).is_err() {
            return Err(validation(
                "The body regex is not a valid regular expression.",
            ));
        }
        if !self.status_codes.iter().all(|c| (100..=599).contains(c)) {
            return Err(validation(
                "Expected status codes must be between 100 and 599.",
            ));
        }
        Ok(())
    }

    fn failures(&self, body: &str, measured: &Measurement) -> Vec<String> {
        let mut failures = vec![];
        let code = i64::from(measured.status_code);
        if self.status_codes.is_empty() {
            if code >= 400 {
                failures.push(format!("status code {code}"));
            }
        } else if !self.status_codes.contains(&code) {
            let expected: Vec<_> = self.status_codes.iter().map(i64::to_string).collect();
            let expected = expected.join(",");
            failures.push(format!(
                "status code {code} not in expected set [{expected}]"
            ));
        }
        if !body.contains(&self.body_contains) {
            failures.push(format!("body does not contain {:?}", self.body_contains));
        }
        let pattern = &self.body_regex;
        if !go_regex::compile(pattern).is_ok_and(|regex| regex.is_match(body)) {
            failures.push(format!("body does not match regex {pattern:?}"));
        }
        let (elapsed, limit) = (measured.latency_ms, self.max_response_time_ms);
        if limit > 0 && elapsed > limit as f64 {
            failures.push(format!("response time {elapsed:.0}ms exceeds {limit}ms"));
        }
        failures.extend(measured.expiry(self.tls_min_days_remaining, "the connection was not TLS"));
        failures
    }
}

fn read(response: Response) -> Result<String, String> {
    let ends_with_connection = matches!(response.version(), Version::HTTP_10 | Version::HTTP_11)
        && !response.headers().contains_key(TRANSFER_ENCODING)
        && !response.headers().contains_key(CONTENT_LENGTH);
    let mut bytes = vec![];
    if let Err(error) = response.take(MAX_BODY).read_to_end(&mut bytes) {
        // Many servers close a TLS connection without saying so. That only means a cut off body when
        // the answer told how long it is.
        if !ends_with_connection || !is_end_of_file(&error) {
            return Err(format!(
                "failed to read response body: {}",
                failure::body(&error)
            ));
        }
    }
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

fn is_end_of_file(error: &io::Error) -> bool {
    let mut next: Option<&(dyn Error + 'static)> = Some(error);
    while let Some(error) = next {
        if let Some(error) = error.downcast_ref::<io::Error>()
            && error.kind() == ErrorKind::UnexpectedEof
        {
            return true;
        }
        next = error.source();
    }
    false
}
