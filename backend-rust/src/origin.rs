//! The address clients reach this server at.
use axum::http::HeaderMap;
use std::env;
use url::Url;

// Where Go points a link that has to be clickable when nobody configured an address.
const DEV: &str = "http://localhost:5173";

/// APP_BASE_URL without its trailing slash, or nothing (config.PublicBaseURL).
pub fn configured() -> String {
    let url = env::var("APP_BASE_URL").unwrap_or_default();
    url.trim().trim_end_matches('/').into()
}
/// For links in messages, which leave without a request that could name an address. A password reset
/// must not take one from the Host header anyway: whoever asks for the reset chooses that.
pub fn public() -> String {
    Some(configured())
        .filter(|url| !url.is_empty())
        .unwrap_or_else(|| DEV.into())
}
/// The configured address, else the one this request came in on (IssuerBaseURLFromHTTPRequest).
pub fn issuer(configured: &str, headers: &HeaderMap) -> String {
    if !configured.is_empty() {
        return configured.into();
    }
    let first = |key: &str| {
        let value = headers.get(key).and_then(|v| v.to_str().ok());
        let value = value.unwrap_or_default().split(',').next();
        value.unwrap_or_default().trim().to_owned()
    };
    let host = Some(first("x-forwarded-host"))
        .filter(|h| !h.is_empty())
        .unwrap_or_else(|| {
            let host = headers.get("host").and_then(|v| v.to_str().ok());
            host.unwrap_or_default().into()
        });
    if host.is_empty() {
        return host;
    }
    let scheme = Some(first("x-forwarded-proto"))
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "http".into());
    format!("{scheme}://{host}")
}
/// The address as SDKs and upload tools are given it (instanceUrl).
pub fn instance(issuer: &str) -> String {
    let url = if issuer.is_empty() {
        "https://cloud.tracewayapp.com"
    } else {
        issuer
    };
    normalized(url).unwrap_or_else(|| url.into())
}
// traceway.NormalizeBaseURL.
fn normalized(raw: &str) -> Option<String> {
    let mut url = raw.trim().to_owned();
    if url.is_empty() {
        return None;
    }
    let scheme = url.split_once("://").is_some_and(|(s, _)| {
        s.starts_with(|c: char| c.is_ascii_alphabetic())
            && s.bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"+.-".contains(&b))
    });
    if !scheme {
        let host = url.split(['/', '?', '#']).next().unwrap_or_default();
        let host = match host.find(']') {
            Some(end) => &host[..=end],
            None => host.split(':').next().unwrap_or_default(),
        };
        let plain =
            ["localhost", "127.0.0.1", "10.0.2.2", "[::1]"].contains(&&*host.to_lowercase());
        url.insert_str(0, if plain { "http://" } else { "https://" });
    }
    url.truncate(url.find(['?', '#']).unwrap_or(url.len()));
    let parsed = Url::parse(&url).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none_or(str::is_empty) {
        return None;
    }
    let start = url.find("://")? + 3;
    let split = url[start..].find('/').map_or(url.len(), |i| start + i);
    let path = url[split..].trim_end_matches('/');
    let path = path
        .strip_suffix("/api/report")
        .or_else(|| path.strip_suffix("/api"))
        .unwrap_or(path);
    Some(format!("{}{}", &url[..split], path.trim_end_matches('/')))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses_like_go() {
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
