//! Why a request did not get an answer, in words that are stored with a monitor's results and shown
//! to people: `Get "https://example.com/": dial tcp 10.0.0.4:443: connect: connection refused`.

use std::{
    error::Error,
    io::{self, ErrorKind},
    net::{IpAddr, SocketAddr, ToSocketAddrs},
};

use chrono::{DateTime, SecondsFormat};
use reqwest::Method;
use rustls::{CertificateError, pki_types::UnixTime};
use url::Url;

pub const DEADLINE: &str = "context deadline exceeded";

/// A failed request, with its method and address.
pub fn describe(error: reqwest::Error, method: &Method, url: &Url) -> String {
    match cause(&error, url) {
        Some(cause) => format!("{} {:?}: {cause}", verb(method), url.as_str()),
        None => error.without_url().to_string(),
    }
}

/// `GET` as it opens a sentence.
pub fn verb(method: &Method) -> String {
    let (first, rest) = method.as_str().split_at(1);
    format!("{first}{}", rest.to_ascii_lowercase())
}

/// What went wrong with a request, without its address, which may hold a credential.
pub fn cause(error: &reqwest::Error, url: &Url) -> Option<String> {
    let host = url.host_str().unwrap_or_default().trim_matches(['[', ']']);
    let links = chain(error);
    let says = |text: &str| links.iter().any(|link| link.to_string() == text);
    if error.is_timeout() || says("operation timed out") {
        return Some(DEADLINE.into());
    }
    if says("dns error") {
        return Some(format!("dial tcp: lookup {host}: no such host"));
    }
    if let Some(tls) = links.iter().find_map(|link| as_tls(*link)) {
        return Some(handshake(tls, host));
    }
    let io = links.iter().find_map(|link| link.downcast_ref());
    Some(match io {
        Some(io) if error.is_connect() => {
            let port = url.port_or_known_default().unwrap_or_default();
            let first = (host, port)
                .to_socket_addrs()
                .ok()
                .and_then(|mut a| a.next());
            let address = first.map_or_else(|| format!("{host}:{port}"), |a| a.to_string());
            format!("dial tcp {address}: connect: {}", errno(io))
        }
        _ if says("connection closed before message completed") => "EOF".into(),
        Some(io) => format!("read: {}", errno(io)),
        None if links
            .iter()
            .any(|l| l.to_string().starts_with("invalid HTTP")) =>
        {
            "net/http: HTTP/1.x transport connection broken: malformed HTTP response".into()
        }
        None => return None,
    })
}

/// A connection that was not made.
pub fn dial(address: &SocketAddr, error: &io::Error) -> String {
    use ErrorKind::{InvalidInput, TimedOut, WouldBlock};
    if matches!(error.kind(), TimedOut | WouldBlock | InvalidInput) {
        return format!("dial tcp {address}: i/o timeout");
    }
    format!("dial tcp {address}: connect: {}", errno(error))
}

/// A response body that could not be read to its end.
pub fn body(error: &(dyn Error + 'static)) -> String {
    let texts: Vec<String> = chain(error).iter().map(ToString::to_string).collect();
    let any = |test: fn(&str) -> bool| texts.iter().any(|text| test(text));
    if any(|text| text.contains("timed out")) {
        DEADLINE.into()
    } else if any(|t| t == "end of file before message length reached" || t.contains("incomplete"))
    {
        "unexpected EOF".into()
    } else {
        texts.join(": ")
    }
}

fn chain<'a>(error: &'a (dyn Error + 'static)) -> Vec<&'a (dyn Error + 'static)> {
    std::iter::successors(Some(error), |link| (*link).source()).collect()
}

/// An I/O error carries what the TLS library reported inside, not as its source.
fn as_tls<'a>(link: &'a (dyn Error + 'static)) -> Option<&'a rustls::Error> {
    link.downcast_ref()
        .or_else(|| as_tls(link.downcast_ref::<io::Error>()?.get_ref()?))
}

/// The system's text in lower case, without the "(os error N)" Rust adds.
fn errno(error: &io::Error) -> String {
    let text = match error.raw_os_error() {
        Some(code) => io::Error::from_raw_os_error(code).to_string(),
        None => error.to_string(),
    };
    let text = text.split(" (os error").next().unwrap_or_default();
    let mut chars = text.chars();
    match chars.next() {
        Some(first) => first.to_lowercase().chain(chars).collect(),
        None => String::new(),
    }
}

fn handshake(error: &rustls::Error, host: &str) -> String {
    let rustls::Error::InvalidCertificate(certificate) = error else {
        return format!("tls: {error}");
    };
    let expired = "certificate has expired or is not yet valid: current time";
    let reason = match certificate {
        CertificateError::UnknownIssuer | CertificateError::BadSignature => {
            "certificate signed by unknown authority".into()
        }
        CertificateError::ExpiredContext { time, not_after } => {
            format!("{expired} {} is after {}", date(*time), date(*not_after))
        }
        CertificateError::NotValidYetContext { time, not_before } => {
            format!("{expired} {} is before {}", date(*time), date(*not_before))
        }
        CertificateError::NotValidForNameContext { presented, .. } => misnamed(presented, host),
        // webpki reports a self-signed leaf this way.
        other if other.to_string().contains("CaUsedAsEndEntity") => {
            "certificate signed by unknown authority".into()
        }
        other => return format!("tls: {other}"),
    };
    format!("tls: failed to verify certificate: x509: {reason}")
}

/// `presented` holds entries like `DnsName("example.com")` and `IpAddress(10.0.0.1)`.
fn misnamed(presented: &[String], host: &str) -> String {
    let names = |kind: &str| -> Vec<&str> {
        presented
            .iter()
            .filter_map(|entry| entry.strip_prefix(kind)?.strip_suffix(')'))
            .map(|name| name.trim_matches('"'))
            .collect()
    };
    let by_address = host.parse::<IpAddr>().is_ok();
    let names = names(if by_address { "IpAddress(" } else { "DnsName(" });
    if !names.is_empty() {
        format!("certificate is valid for {}, not {host}", names.join(", "))
    } else if by_address {
        format!("cannot validate certificate for {host} because it doesn't contain any IP SANs")
    } else {
        "certificate relies on legacy Common Name field, use SANs instead".into()
    }
}

fn date(time: UnixTime) -> String {
    let seconds = time.as_secs().try_into().unwrap_or_default();
    DateTime::from_timestamp(seconds, 0)
        .map(|at| at.to_rfc3339_opts(SecondsFormat::Secs, true))
        .unwrap_or_default()
}
