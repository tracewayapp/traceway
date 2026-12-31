//! The address clients reach this server at.

use std::env;

use axum::http::{HeaderMap, HeaderName, header};
use url::Url;

/// Where a link that has to be clickable points when nobody configured an address.
const DEVELOPMENT: &str = "http://localhost:5173";

const CLOUD: &str = "https://cloud.tracewayapp.com";

/// `APP_BASE_URL` without its trailing slash, or nothing.
pub fn configured() -> String {
    let url = env::var("APP_BASE_URL").unwrap_or_default();
    url.trim().trim_end_matches('/').to_owned()
}

/// For links in messages, which leave without a request that could name an address. A password reset
/// must not take one from the `Host` header anyway: whoever asks for the reset chooses that.
pub fn public() -> String {
    or_default(&configured(), DEVELOPMENT).to_owned()
}

/// The configured address, else the one this request came in on.
pub fn issuer(configured: &str, headers: &HeaderMap) -> String {
    issuer_for(configured, headers, true)
}

/// Like [`issuer`], ignoring `X-Forwarded-*` headers when the peer is not a trusted proxy.
pub fn issuer_for(configured: &str, headers: &HeaderMap, trusted: bool) -> String {
    if !configured.is_empty() {
        return configured.to_owned();
    }
    let text = |name: HeaderName| {
        let value = headers.get(name).and_then(|value| value.to_str().ok());
        value.unwrap_or_default()
    };
    let forwarded = |name| {
        if !trusted {
            return "";
        }
        let first = text(HeaderName::from_static(name)).split(',').next();
        first.unwrap_or_default().trim()
    };
    let host = or_default(forwarded("x-forwarded-host"), text(header::HOST));
    if host.is_empty() {
        return String::new();
    }
    let scheme = match forwarded("x-forwarded-proto").to_ascii_lowercase().as_str() {
        "https" => "https",
        _ => "http",
    };
    format!("{scheme}://{host}")
}

fn or_default<'a>(text: &'a str, default: &'a str) -> &'a str {
    if text.is_empty() { default } else { text }
}

/// The address as SDKs and upload tools are given it.
pub fn instance(issuer: &str) -> String {
    let url = or_default(issuer, CLOUD);
    normalized(url).unwrap_or_else(|| url.to_owned())
}

/// `raw` with a scheme and without what people paste along with an address: a query, a fragment, a
/// trailing slash or the path of the API.
fn normalized(raw: &str) -> Option<String> {
    let raw = raw.trim();
    let raw = raw.split(['?', '#']).next().unwrap_or_default();
    let address = if raw.contains("://") {
        raw.to_owned()
    } else if is_local(raw) {
        format!("http://{raw}")
    } else {
        format!("https://{raw}")
    };
    let url = Url::parse(&address).ok()?;
    if !matches!(url.scheme(), "http" | "https") {
        return None;
    }
    let host_at = address.find("://")? + 3;
    let path_at = address[host_at..]
        .find('/')
        .map_or(address.len(), |at| host_at + at);
    let (server, path) = address.split_at(path_at);
    let path = path.trim_end_matches('/');
    let path = path
        .strip_suffix("/api/report")
        .or_else(|| path.strip_suffix("/api"))
        .unwrap_or(path);
    Some(format!("{server}{}", path.trim_end_matches('/')))
}

/// Whether an address without a scheme is on this machine, or on the one an Android emulator runs on.
fn is_local(address: &str) -> bool {
    let host = address.split('/').next().unwrap_or_default();
    let host = match host.find(']') {
        Some(end) => &host[..=end],
        None => host.split(':').next().unwrap_or_default(),
    };
    ["localhost", "127.0.0.1", "10.0.2.2", "[::1]"]
        .iter()
        .any(|local| host.eq_ignore_ascii_case(local))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_instance_is_given_as_a_plain_address() {
        for (raw, want) in [
            ("https://t.example.com/", "https://t.example.com"),
            ("t.example.com/api", "https://t.example.com"),
            ("localhost:8082/api/report", "http://localhost:8082"),
            ("https://x.io/traceway/api/?a=b", "https://x.io/traceway"),
            ("https://api/api", "https://api"),
            ("", "https://cloud.tracewayapp.com"),
        ] {
            assert_eq!(instance(raw), want, "{raw}");
        }
    }

    #[test]
    fn a_request_names_the_address_unless_one_is_configured() {
        let headers = |list: &[(&'static str, &str)]| {
            list.iter()
                .map(|(k, v)| (k.parse().unwrap(), v.parse().unwrap()))
                .collect::<HeaderMap>()
        };
        let direct = headers(&[("host", "10.0.0.5:8082")]);
        assert_eq!(issuer("", &direct), "http://10.0.0.5:8082");
        assert_eq!(issuer("https://a.io", &direct), "https://a.io");
        let proxied = headers(&[
            ("host", "backend:80"),
            ("x-forwarded-host", "t.io, inner"),
            ("x-forwarded-proto", "https,http"),
        ]);
        assert_eq!(issuer("", &proxied), "https://t.io");
        assert_eq!(issuer("", &headers(&[])), "");
    }
}
