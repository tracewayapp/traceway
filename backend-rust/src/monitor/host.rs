//! A Host entry in an HTTP monitor's headers or header auth. It reaches only the monitored
//! origin: redirects elsewhere get their own Host, and plain HTTP through a forward proxy is
//! tunnelled so the value cannot replace the destination the proxy connects to.
use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use openssl::ssl::{SslConnector, SslMethod, SslStream, SslVerifyMode};
use reqwest::blocking::{Client, Request, Response};
use reqwest::header::{
    AUTHORIZATION, CONTENT_ENCODING, CONTENT_LENGTH, CONTENT_TYPE, COOKIE, HOST, HeaderValue,
    LOCATION, PROXY_AUTHORIZATION, REFERER, TRANSFER_ENCODING, WWW_AUTHENTICATE,
};
use reqwest::{Method, StatusCode};
use std::io::{ErrorKind, Read, Write};
use std::net::{TcpListener, TcpStream, ToSocketAddrs};
use std::thread;
use url::Url;

const INVALID: &str = "The Host header must contain a hostname or IP address and an optional port.";

/// HTTPProbeHost: the Host value to send, checked on save and before every probe.
pub fn probe_host(cfg: &Value) -> std::result::Result<Option<String>, &'static str> {
    let named = |name: &str| name.eq_ignore_ascii_case("host");
    let mut host = None;
    if let Some(headers) = cfg["headers"].as_object() {
        for (name, value) in headers {
            if !named(name) {
                continue;
            }
            if host.is_some() {
                return Err("Specify Host only once in the request headers.");
            }
            host = Some(value.as_str().unwrap_or_default());
        }
    }
    let auth = &cfg["auth"];
    if text(auth, "type") == "header" && named(text(auth, "headerName")) {
        host = Some(text(auth, "headerValue"));
    }
    match host {
        None => Ok(None),
        Some(host) => checked(host.trim_matches([' ', '\t']))
            .map(Some)
            .ok_or(INVALID),
    }
}

// What net/url accepts as the whole authority of "http://" + host, then net/http's lookup name.
fn checked(host: &str) -> Option<String> {
    if host.bytes().any(|b| b < 0x20 || b == 0x7f) || host.contains(['/', '?', '#', '@', '%']) {
        return None;
    }
    let allowed =
        |b: u8| b >= 0x80 || b.is_ascii_alphanumeric() || b"-_.~!$&'()*+,;=:[]<>\"".contains(&b);
    let port = |p: &str| {
        p.is_empty()
            || p.strip_prefix(':')
                .is_some_and(|d| d.bytes().all(|b| b.is_ascii_digit()))
    };
    if !host.bytes().all(allowed) || host.rfind('[').is_some_and(|i| i > 0) {
        return None;
    }
    let (hostname, number) = if host.starts_with('[') {
        let close = host.rfind(']')?;
        let colon_port = &host[close + 1..];
        let inner = &host[1..close];
        if !port(colon_port) || !inner.parse::<IpAddr>().is_ok_and(|ip| ip.is_ipv6()) {
            return None;
        }
        (inner, colon_port.get(1..).unwrap_or_default())
    } else {
        match (host.find(':'), host.rfind(':')) {
            (Some(first), Some(last)) if first != last => return None,
            (Some(colon), _) if port(&host[colon..]) => (&host[..colon], &host[colon + 1..]),
            (Some(_), _) => return None,
            _ => (host, ""),
        }
    };
    if hostname.contains(['<', '>', '"', ']']) {
        return None;
    }
    let name = ascii_hostname(hostname).filter(|name| !name.is_empty())?;
    if name == hostname {
        Some(host.to_owned())
    } else if number.is_empty() {
        Some(name)
    } else {
        Some(format!("{name}:{number}"))
    }
}

// idna.Lookup for names that are not ASCII: UTS 46 mapping, STD3 rules and hyphen checks.
fn ascii_hostname(host: &str) -> Option<String> {
    if host.is_ascii() {
        return Some(host.to_owned());
    }
    let hyphens = host
        .split(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}'])
        .any(|label| {
            label.starts_with('-')
                || label.ends_with('-')
                || label.chars().skip(2).take(2).eq("--".chars())
        });
    if hyphens {
        return None;
    }
    let url = Url::parse(&format!("http://{host}/")).ok()?;
    let name = url.host_str()?;
    name.bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
        .then(|| name.to_owned())
}

fn same_origin(a: &Url, b: &Url) -> bool {
    a.scheme() == b.scheme()
        && a.host_str() == b.host_str()
        && a.port_or_known_default() == b.port_or_known_default()
}

fn address(u: &Url) -> String {
    format!(
        "{}:{}",
        u.host_str().unwrap_or_default(),
        u.port_or_known_default().unwrap_or_default()
    )
}

/// http.ProxyFromEnvironment: the proxy Go's transport would use for this URL.
pub fn env_proxy(target: &Url) -> Option<Url> {
    let any = |names: [&str; 2]| {
        names
            .iter()
            .find_map(|name| env::var(name).ok().filter(|v| !v.is_empty()))
    };
    let raw = match target.scheme() {
        "https" => any(["HTTPS_PROXY", "https_proxy"])?,
        "http" if env::var("REQUEST_METHOD").is_err() => any(["HTTP_PROXY", "http_proxy"])?,
        _ => return None,
    };
    // httpproxy's parseProxy: a value url.Parse refuses is ignored, one without a scheme or
    // host is retried with http:// in front, and failing that kept as it parsed.
    let prefixed = format!("http://{raw}");
    let proxy = match crate::oauth::go_url(&raw) {
        Some((scheme, host, _)) if !scheme.is_empty() && !host.is_empty() => {
            Url::parse(&raw).ok()?
        }
        first => match crate::oauth::go_url(&prefixed) {
            Some(_) => Url::parse(&prefixed).ok()?,
            None if first.is_some() => Url::parse(&raw).ok()?,
            None => return None,
        },
    };
    let host = match target.host()? {
        url::Host::Domain(name) => name.to_owned(),
        url::Host::Ipv4(ip) => ip.to_string(),
        url::Host::Ipv6(ip) => ip.to_string(),
    };
    let ip = host.parse::<IpAddr>().ok();
    if host == "localhost" || ip.is_some_and(|ip| ip.is_loopback()) {
        return None;
    }
    let port = target
        .port_or_known_default()
        .map(|p| p.to_string())
        .unwrap_or_default();
    let no_proxy = any(["NO_PROXY", "no_proxy"]).unwrap_or_default();
    for entry in no_proxy.split(',') {
        let entry = entry.trim().to_lowercase();
        if entry.is_empty() {
            continue;
        }
        if entry == "*" {
            return None;
        }
        if let (Some(ip), Ok(net)) = (ip, entry.parse::<ipnet::IpNet>()) {
            if net.contains(&ip) {
                return None;
            }
            continue;
        }
        let (name, wanted) = match entry.rsplit_once(':') {
            Some((name, p))
                if !name.is_empty() && (name.starts_with('[') || !name.contains(':')) =>
            {
                (name.trim_start_matches('[').trim_end_matches(']'), p)
            }
            _ => (entry.as_str(), ""),
        };
        let port_matches = wanted.is_empty() || wanted == port;
        if let Ok(listed) = name.parse::<IpAddr>() {
            if ip == Some(listed) && port_matches {
                return None;
            }
            continue;
        }
        let name = name
            .strip_prefix('*')
            .filter(|n| n.starts_with('.'))
            .unwrap_or(name);
        let suffix = if name.starts_with('.') {
            name.to_owned()
        } else {
            format!(".{name}")
        };
        if !name.is_empty()
            && (host.ends_with(&suffix) || (!name.starts_with('.') && host == name))
            && port_matches
        {
            return None;
        }
    }
    Some(proxy)
}

/// Sends the probe hop by hop, as reqwest's redirect handling would, with the Host override
/// on every request to the configured origin.
pub fn send(
    client: &Client,
    base: Request,
    host: &str,
    follow: bool,
    skip_verify: bool,
    deadline: Instant,
) -> std::result::Result<Response, String> {
    let origin = base.url().clone();
    let op = {
        let m = base.method().as_str();
        let lower = m.to_ascii_lowercase();
        format!("{}{}", &m[..1], &lower[1..])
    };
    let mut url = origin.clone();
    let mut method = base.method().clone();
    let mut headers = base.headers().clone();
    let mut body = true;
    let mut previous: Vec<Url> = vec![];
    loop {
        let mut req = base.try_clone().ok_or("builder error")?;
        *req.method_mut() = method.clone();
        *req.headers_mut() = headers.clone();
        if !body {
            *req.body_mut() = None;
        }
        *req.timeout_mut() = Some(deadline.saturating_duration_since(Instant::now()));
        if let Some(last) = previous.last() {
            let h = req.headers_mut();
            if url.host_str() != last.host_str()
                || url.port_or_known_default() != last.port_or_known_default()
            {
                for name in [AUTHORIZATION, COOKIE, PROXY_AUTHORIZATION, WWW_AUTHENTICATE] {
                    h.remove(name);
                }
                h.remove("cookie2");
            }
            if !(url.scheme() == "http" && last.scheme() == "https") {
                let mut referer = last.clone();
                let _ = referer.set_username("");
                let _ = referer.set_password(None);
                referer.set_fragment(None);
                if let Ok(value) = referer.as_str().parse() {
                    h.insert(REFERER, value);
                }
            }
        }
        *req.url_mut() = url.clone();
        if same_origin(&url, &origin) {
            let value = HeaderValue::from_str(host).map_err(|_| INVALID)?;
            req.headers_mut().insert(HOST, value);
            let proxy = if url.scheme() == "http" && !network::restricted() {
                env_proxy(&url)
            } else {
                None
            };
            if let Some(proxy) = proxy.filter(|p| !p.scheme().starts_with("socks5")) {
                let mut auth = req
                    .headers_mut()
                    .remove(PROXY_AUTHORIZATION)
                    .and_then(|v| v.to_str().ok().map(str::to_owned))
                    .unwrap_or_default();
                if !proxy.username().is_empty() || proxy.password().is_some() {
                    let user = format!(
                        "{}:{}",
                        decode(proxy.username()),
                        decode(proxy.password().unwrap_or_default())
                    );
                    auth = format!("Basic {}", STANDARD.encode(user));
                }
                let target = address(&url);
                let stream = tunnel(&proxy, &target, &auth, skip_verify, deadline)
                    .map_err(|e| format!("{op} {:?}: {e}", url.as_str()))?;
                let port = relay(stream, deadline).map_err(|e| e.to_string())?;
                let local = req.url_mut();
                let _ = local.set_host(Some("127.0.0.1"));
                let _ = local.set_port(Some(port));
            }
        }
        let response = client
            .execute(req)
            .map_err(|e| e.without_url().to_string())?;
        if !follow {
            return Ok(response);
        }
        match response.status() {
            StatusCode::MOVED_PERMANENTLY | StatusCode::FOUND => {
                if method == Method::POST {
                    method = Method::GET;
                    body = false;
                    payload(&mut headers);
                }
            }
            StatusCode::SEE_OTHER => {
                if method != Method::HEAD {
                    method = Method::GET;
                }
                body = false;
                payload(&mut headers);
            }
            StatusCode::TEMPORARY_REDIRECT | StatusCode::PERMANENT_REDIRECT => {}
            _ => return Ok(response),
        }
        let Some(next) = response
            .headers()
            .get(LOCATION)
            .and_then(|v| v.to_str().ok())
            .and_then(|loc| url.join(loc).ok())
        else {
            return Ok(response);
        };
        previous.push(url.clone());
        let blocked = network::restricted()
            && match next.host() {
                Some(url::Host::Ipv4(ip)) => network::private(ip.into()),
                Some(url::Host::Ipv6(ip)) => network::private(ip.into()),
                Some(url::Host::Domain(_)) => false,
                None => true,
            };
        let limit = if network::restricted() { 9 } else { 10 };
        if previous.len() > limit || blocked {
            return Err("error following redirect".into());
        }
        if !matches!(next.scheme(), "http" | "https") {
            return Err("builder error".into());
        }
        url = next;
    }
}

fn payload(headers: &mut reqwest::header::HeaderMap) {
    for name in [
        CONTENT_TYPE,
        CONTENT_LENGTH,
        CONTENT_ENCODING,
        TRANSFER_ENCODING,
    ] {
        headers.remove(name);
    }
}

fn decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let hex = bytes
            .get(i + 1..i + 3)
            .filter(|h| h.iter().all(u8::is_ascii_hexdigit))
            .and_then(|h| std::str::from_utf8(h).ok())
            .and_then(|h| u8::from_str_radix(h, 16).ok());
        match (bytes[i], hex) {
            (b'%', Some(b)) => {
                out.push(b);
                i += 3
            }
            (b, _) => {
                out.push(b);
                i += 1
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

enum Tunnel {
    Plain(TcpStream),
    Tls(Box<SslStream<TcpStream>>),
}

impl Tunnel {
    fn socket(&self) -> &TcpStream {
        match self {
            Tunnel::Plain(s) => s,
            Tunnel::Tls(s) => s.get_ref(),
        }
    }
}

impl Read for Tunnel {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Tunnel::Plain(s) => s.read(buf),
            Tunnel::Tls(s) => s.read(buf),
        }
    }
}

impl Write for Tunnel {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            Tunnel::Plain(s) => s.write(buf),
            Tunnel::Tls(s) => s.write(buf),
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            Tunnel::Plain(s) => s.flush(),
            Tunnel::Tls(s) => s.flush(),
        }
    }
}

// dialProbeTunnel: a CONNECT tunnel through the proxy to the URL's own address.
fn tunnel(
    proxy: &Url,
    target: &str,
    auth: &str,
    skip_verify: bool,
    deadline: Instant,
) -> std::result::Result<Tunnel, String> {
    if !matches!(proxy.scheme(), "http" | "https") {
        return Err(format!(
            "unsupported proxy scheme {:?} for a custom Host header",
            proxy.scheme()
        ));
    }
    let left = || {
        deadline
            .saturating_duration_since(Instant::now())
            .max(Duration::from_millis(1))
    };
    let addr = address(proxy);
    let dial = || -> std::io::Result<TcpStream> {
        let mut last = std::io::Error::new(ErrorKind::NotFound, "no addresses");
        for candidate in addr.to_socket_addrs()? {
            match TcpStream::connect_timeout(&candidate, left()) {
                Ok(socket) => return Ok(socket),
                Err(e) => last = e,
            }
        }
        Err(last)
    };
    let socket = dial().map_err(|e| {
        if e.kind() == ErrorKind::ConnectionRefused {
            format!("dial proxy: dial tcp {addr}: connect: connection refused")
        } else {
            format!("dial proxy: dial tcp {addr}: {e}")
        }
    })?;
    let _ = socket.set_read_timeout(Some(left()));
    let _ = socket.set_write_timeout(Some(left()));
    let mut conn = if proxy.scheme() == "https" {
        let tls = || -> std::result::Result<_, Box<dyn std::error::Error>> {
            let mut builder = SslConnector::builder(SslMethod::tls_client())?;
            builder.set_alpn_protos(b"\x08http/1.1")?;
            if skip_verify {
                builder.set_verify(SslVerifyMode::NONE);
            }
            let name = proxy
                .host_str()
                .unwrap_or_default()
                .trim_matches(['[', ']']);
            Ok(builder
                .build()
                .configure()?
                .verify_hostname(!skip_verify)
                .connect(name, socket)?)
        };
        Tunnel::Tls(Box::new(tls().map_err(|e| format!("dial proxy: {e}"))?))
    } else {
        Tunnel::Plain(socket)
    };
    let mut connect = format!(
        "CONNECT {target} HTTP/1.1\r\nHost: {target}\r\nUser-Agent: Go-http-client/1.1\r\n"
    );
    if !auth.is_empty() {
        connect += &format!("Proxy-Authorization: {auth}\r\n");
    }
    connect += "\r\n";
    conn.write_all(connect.as_bytes())
        .and_then(|()| conn.flush())
        .map_err(|e| format!("send proxy CONNECT: {e}"))?;
    let mut head = Vec::new();
    let mut byte = [0];
    while !head.ends_with(b"\r\n\r\n") {
        let eof = if head.is_empty() {
            "EOF"
        } else {
            "unexpected EOF"
        };
        if head.len() >= 64 << 10 {
            return Err(format!("read proxy CONNECT response: {eof}"));
        }
        match conn.read(&mut byte) {
            Ok(0) => return Err(format!("read proxy CONNECT response: {eof}")),
            Ok(_) => head.push(byte[0]),
            Err(e) => return Err(format!("read proxy CONNECT response: {e}")),
        }
    }
    let head = String::from_utf8_lossy(&head);
    let line = head.split("\r\n").next().unwrap_or_default();
    let malformed =
        |what: &str, value: &str| Err(format!("read proxy CONNECT response: {what} {value:?}"));
    let Some((proto, status)) = line.split_once(' ') else {
        return malformed("malformed HTTP response", line);
    };
    let code = status.split(' ').next().unwrap_or_default();
    let Some(code) = code.parse::<u16>().ok().filter(|_| code.len() == 3) else {
        return malformed("malformed HTTP status code", code);
    };
    if !proto.starts_with("HTTP/") {
        return malformed("malformed HTTP version", proto);
    }
    if code != 200 {
        return Err(format!(
            "proxy rejected CONNECT to {target} for the custom Host header (HTTP {code})"
        ));
    }
    Ok(conn)
}

// The HTTP client connects to this loopback port, which forwards the bytes through the tunnel.
fn relay(mut tunnel: Tunnel, deadline: Instant) -> std::io::Result<u16> {
    let listener = TcpListener::bind("127.0.0.1:0")?;
    let port = listener.local_addr()?.port();
    listener.set_nonblocking(true)?;
    thread::spawn(move || {
        let mut client = loop {
            match listener.accept() {
                Ok((client, _)) => break client,
                Err(e) if e.kind() == ErrorKind::WouldBlock && Instant::now() < deadline => {
                    thread::sleep(Duration::from_millis(1))
                }
                Err(_) => return,
            }
        };
        if client.set_nonblocking(true).is_err() || tunnel.socket().set_nonblocking(true).is_err() {
            return;
        }
        let mut buf = [0; 16 << 10];
        while Instant::now() < deadline {
            let mut idle = true;
            for up in [true, false] {
                let read = if up {
                    client.read(&mut buf)
                } else {
                    tunnel.read(&mut buf)
                };
                match read {
                    Ok(0) => return,
                    Ok(n) => {
                        idle = false;
                        let sent = if up {
                            write_all(&mut tunnel, &buf[..n], deadline)
                        } else {
                            write_all(&mut client, &buf[..n], deadline)
                        };
                        if sent.is_err() {
                            return;
                        }
                    }
                    Err(e) if e.kind() == ErrorKind::WouldBlock => {}
                    Err(_) => return,
                }
            }
            if idle {
                thread::sleep(Duration::from_millis(1))
            }
        }
    });
    Ok(port)
}

fn write_all(w: &mut impl Write, mut data: &[u8], deadline: Instant) -> std::io::Result<()> {
    while !data.is_empty() {
        match w.write(data) {
            Ok(0) => return Err(ErrorKind::WriteZero.into()),
            Ok(n) => data = &data[n..],
            Err(e) if e.kind() == ErrorKind::WouldBlock && Instant::now() < deadline => {
                thread::sleep(Duration::from_millis(1))
            }
            Err(e) => return Err(e),
        }
    }
    w.flush()
}
