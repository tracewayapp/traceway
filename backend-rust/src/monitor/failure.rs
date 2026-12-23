//! A failed probe request in the words of Go's client: `Get "url": <cause>`.
use reqwest::Error;
use std::net::ToSocketAddrs;
use url::Url;

fn chain<'a>(
    e: &'a (dyn std::error::Error + 'static),
) -> Vec<&'a (dyn std::error::Error + 'static)> {
    let mut out = vec![e];
    let mut next = e.source();
    while let Some(link) = next {
        out.push(link);
        next = link.source();
    }
    out
}

// syscall.Errno's text: strerror in lower case, without Rust's "(os error N)".
fn errno(e: &std::io::Error) -> String {
    let text = match e.raw_os_error() {
        Some(code) => std::io::Error::from_raw_os_error(code).to_string(),
        None => e.to_string(),
    };
    let text = text.split(" (os error").next().unwrap_or_default();
    let mut chars = text.chars();
    chars
        .next()
        .map(|c| c.to_lowercase().chain(chars).collect())
        .unwrap_or_default()
}

fn rfc3339(unix: &str) -> Option<String> {
    let at = chrono::DateTime::from_timestamp(unix.trim().parse().ok()?, 0)?;
    Some(at.to_rfc3339_opts(chrono::SecondsFormat::Secs, true))
}

fn between<'a>(text: &'a str, start: &str, end: &str) -> Option<&'a str> {
    let rest = &text[text.find(start)? + start.len()..];
    Some(rest.split(end).next().unwrap_or(rest))
}

// crypto/x509's verification errors for what rustls reports.
fn from_text(text: &str, host: &str) -> String {
    let x509 = if text.contains("UnknownIssuer")
        || text.contains("CaUsedAsEndEntity")
        || text.contains("BadSignature")
    {
        "certificate signed by unknown authority".to_owned()
    } else if text.contains("certificate expired") {
        let now = between(text, "verification time ", " ").and_then(rfc3339);
        let after = between(text, "not valid after ", " ").and_then(rfc3339);
        format!(
            "certificate has expired or is not yet valid: current time {} is after {}",
            now.unwrap_or_default(),
            after.unwrap_or_default()
        )
    } else if text.contains("certificate not valid yet") {
        let now = between(text, "verification time ", " ").and_then(rfc3339);
        let before = between(text, "not valid before ", " ").and_then(rfc3339);
        format!(
            "certificate has expired or is not yet valid: current time {} is before {}",
            now.unwrap_or_default(),
            before.unwrap_or_default()
        )
    } else if text.contains("not valid for name") {
        let names = |kind: &str| -> Vec<String> {
            text.split(kind)
                .skip(1)
                .filter_map(|s| s.split(')').next())
                .map(|s| s.trim_matches('"').to_owned())
                .collect()
        };
        let (dns, ips) = (names("DnsName("), names("IpAddress("));
        if host.parse::<std::net::IpAddr>().is_ok() {
            if ips.is_empty() {
                format!(
                    "cannot validate certificate for {host} because it doesn't contain any IP SANs"
                )
            } else {
                format!("certificate is valid for {}, not {host}", ips.join(", "))
            }
        } else if dns.is_empty() {
            "certificate relies on legacy Common Name field, use SANs instead".to_owned()
        } else {
            format!("certificate is valid for {}, not {host}", dns.join(", "))
        }
    } else {
        return format!(
            "tls: {}",
            text.trim_start_matches("invalid peer certificate: ")
        );
    };
    format!("tls: failed to verify certificate: x509: {x509}")
}

fn peer(host: &str, port: u16) -> Option<openssl::x509::X509> {
    use openssl::ssl::{SslConnector, SslMethod, SslVerifyMode};
    let socket = (host, port).to_socket_addrs().ok()?.find_map(|addr| {
        std::net::TcpStream::connect_timeout(&addr, std::time::Duration::from_secs(2)).ok()
    })?;
    let _ = socket.set_read_timeout(Some(std::time::Duration::from_secs(2)));
    let mut builder = SslConnector::builder(SslMethod::tls_client()).ok()?;
    builder.set_verify(SslVerifyMode::NONE);
    let ip = host.parse::<std::net::IpAddr>().is_ok();
    let stream = builder
        .build()
        .configure()
        .ok()?
        .use_server_name_indication(!ip)
        .verify_hostname(false)
        .connect(host, socket)
        .ok()?;
    stream.ssl().peer_certificate()
}

// x509.Certificate.VerifyHostname, which Go checks before the validity period and the chain.
fn hostname(cert: &openssl::x509::X509, host: &str) -> Option<String> {
    let names = cert.subject_alt_names();
    let sans = names.iter().flatten();
    if let Ok(ip) = host.parse::<std::net::IpAddr>() {
        let ips: Vec<std::net::IpAddr> = sans
            .filter_map(|n| n.ipaddress())
            .filter_map(|b| match b.len() {
                4 => Some(std::net::IpAddr::from(<[u8; 4]>::try_from(b).ok()?)),
                16 => Some(std::net::IpAddr::from(<[u8; 16]>::try_from(b).ok()?)),
                _ => None,
            })
            .collect();
        if ips.contains(&ip) {
            return None;
        }
        return Some(if ips.is_empty() {
            format!("cannot validate certificate for {host} because it doesn't contain any IP SANs")
        } else {
            let ips: Vec<String> = ips.iter().map(|ip| ip.to_string()).collect();
            format!("certificate is valid for {}, not {host}", ips.join(", "))
        });
    }
    let dns: Vec<String> = sans
        .filter_map(|n| n.dnsname().map(str::to_owned))
        .collect();
    let wanted = host.trim_end_matches('.').to_lowercase();
    let matches = |pattern: &str| {
        let pattern = pattern.to_lowercase();
        match pattern.strip_prefix("*.") {
            Some(rest) => wanted.split_once('.').is_some_and(|(_, tail)| tail == rest),
            None => pattern == wanted,
        }
    };
    if dns.iter().any(|d| matches(d)) {
        return None;
    }
    Some(if names.is_none() {
        "certificate relies on legacy Common Name field, use SANs instead".to_owned()
    } else if dns.is_empty() {
        format!("certificate is not valid for any names, but wanted to match {host}")
    } else {
        format!("certificate is valid for {}, not {host}", dns.join(", "))
    })
}

fn certificate(text: &str, host: &str, port: u16) -> String {
    let Some(cert) = peer(host, port) else {
        return from_text(text, host);
    };
    let stamp = |t: &openssl::asn1::Asn1TimeRef| {
        let epoch = openssl::asn1::Asn1Time::from_unix(0).ok()?;
        let d = epoch.diff(t).ok()?;
        rfc3339(&(i64::from(d.days) * 86400 + i64::from(d.secs)).to_string())
    };
    let now = chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, true);
    let x509 = if let Some(message) = hostname(&cert, host) {
        message
    } else if let Ok(true) = openssl::asn1::Asn1Time::days_from_now(0).map(|n| cert.not_after() < n)
    {
        format!(
            "certificate has expired or is not yet valid: current time {now} is after {}",
            stamp(cert.not_after()).unwrap_or_default()
        )
    } else if let Ok(true) =
        openssl::asn1::Asn1Time::days_from_now(0).map(|n| cert.not_before() > n)
    {
        format!(
            "certificate has expired or is not yet valid: current time {now} is before {}",
            stamp(cert.not_before()).unwrap_or_default()
        )
    } else {
        return from_text(text, host);
    };
    format!("tls: failed to verify certificate: x509: {x509}")
}

/// A TCP connection that was not made, in the words of Go's dialer.
pub fn dial(addr: &std::net::SocketAddr, e: &std::io::Error) -> String {
    use std::io::ErrorKind::{InvalidInput, TimedOut, WouldBlock};
    if matches!(e.kind(), TimedOut | WouldBlock | InvalidInput) {
        return format!("dial tcp {addr}: i/o timeout");
    }
    format!("dial tcp {addr}: connect: {}", errno(e))
}

pub fn describe(e: Error, op: &str, url: &Url) -> String {
    match cause(&e, url) {
        Some(cause) => format!("{op} {:?}: {cause}", url.as_str()),
        None => e.without_url().to_string(),
    }
}

/// What a *url.Error wraps: the transport's error without the method and URL.
pub fn cause(e: &Error, url: &Url) -> Option<String> {
    let links = chain(e);
    let texts: Vec<String> = links.iter().map(|e| e.to_string()).collect();
    let has = |text: &str| texts.iter().any(|t| t == text);
    let io = links
        .iter()
        .find_map(|e| e.downcast_ref::<std::io::Error>());
    let host = url.host_str().unwrap_or_default().trim_matches(['[', ']']);
    let port = url.port_or_known_default().unwrap_or_default();
    let cause = if e.is_timeout() || has("operation timed out") {
        "context deadline exceeded".to_owned()
    } else if has("dns error") {
        format!("dial tcp: lookup {host}: no such host")
    } else if let Some(tls) = texts
        .iter()
        .find(|t| t.starts_with("invalid peer certificate"))
    {
        certificate(tls, host, port)
    } else if e.is_connect()
        && let Some(io) = io
    {
        // Go reports the first address it dialed: the first one the resolver answered.
        let addr = (host, port)
            .to_socket_addrs()
            .ok()
            .and_then(|mut a| a.next())
            .map_or_else(|| format!("{host}:{port}"), |a| a.to_string());
        format!("dial tcp {addr}: connect: {}", errno(io))
    } else if has("connection closed before message completed") {
        "EOF".to_owned()
    } else if let Some(io) = io {
        format!("read: {}", errno(io))
    } else if texts.iter().any(|t| t.starts_with("invalid HTTP")) {
        "net/http: HTTP/1.x transport connection broken: malformed HTTP response".to_owned()
    } else {
        return None;
    };
    Some(cause)
}

/// A failed read of the response body, after Go's "failed to read response body: ".
pub fn body(e: &(dyn std::error::Error + 'static)) -> String {
    let texts: Vec<String> = chain(e).iter().map(|e| e.to_string()).collect();
    if texts.iter().any(|t| t.contains("timed out")) {
        "context deadline exceeded".into()
    } else if texts
        .iter()
        .any(|t| t == "end of file before message length reached" || t.contains("incomplete"))
    {
        "unexpected EOF".into()
    } else {
        texts.join(": ")
    }
}
