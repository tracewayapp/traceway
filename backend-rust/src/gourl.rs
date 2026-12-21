//! Go's net/url parsing, as far as the server needs it.

pub fn unescape(s: &str, host: bool) -> Option<String> {
    let b = s.as_bytes();
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            let hex = b.get(i + 1..i + 3)?;
            if !hex.iter().all(u8::is_ascii_hexdigit) || host && hex[0] < b'8' && hex != b"25" {
                return None;
            }
            i += 3
        } else {
            if host
                && b[i] < 0x80
                && !(b[i].is_ascii_alphanumeric() || b"!\"$&'()*+,-.:;<=>[]_~".contains(&b[i]))
            {
                return None;
            }
            i += 1
        }
    }
    let mut out = vec![];
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            out.push(u8::from_str_radix(&s[i + 1..i + 3], 16).ok()?);
            i += 3
        } else {
            out.push(b[i]);
            i += 1
        }
    }
    Some(String::from_utf8_lossy(&out).into())
}
pub fn port(p: &str) -> bool {
    p.is_empty()
        || p.strip_prefix(':')
            .is_some_and(|d| d.bytes().all(|b| b.is_ascii_digit()))
}
pub fn host(scheme: &str, host: &str) -> Option<String> {
    match host.rfind('[') {
        Some(i) if i > 0 => None,
        Some(_) => {
            let close = host.rfind(']')?;
            let rest = &host[close + 1..];
            if !port(rest) {
                return None;
            }
            unescape(rest, true)?;
            let inner = &host[1..close];
            let (address, zone) = inner
                .split_once("%25")
                .map_or((inner, None), |(a, z)| (a, Some(z)));
            let address = unescape(address, true)?;
            if let Some(zone) = zone {
                unescape(zone, false)?;
            }
            address.parse::<std::net::Ipv6Addr>().ok()?;
            Some(host.into())
        }
        None => {
            if let Some(first) = host.find(':') {
                let last = host.rfind(':').unwrap_or(first);
                let at = if matches!(scheme, "http" | "https") {
                    first
                } else {
                    last
                };
                if !port(&host[at..]) {
                    return None;
                }
            }
            unescape(host, true)
        }
    }
}
/// Go's url.Parse, reduced to what validateRedirectURI reads: scheme, host and fragment.
pub fn go_url(raw: &str) -> Option<(String, String, String)> {
    let (u, fragment) = raw.split_once('#').unwrap_or((raw, ""));
    if u.bytes().any(|b| b < b' ' || b == 0x7f) {
        return None;
    }
    let mut scheme = String::new();
    let mut rest = u;
    for (i, c) in u.bytes().enumerate() {
        match c {
            c if c.is_ascii_alphabetic() => continue,
            b'0'..=b'9' | b'+' | b'-' | b'.' if i > 0 => continue,
            b':' if i == 0 => return None,
            b':' => {
                scheme = u[..i].to_ascii_lowercase();
                rest = &u[i + 1..];
            }
            _ => {}
        }
        break;
    }
    if u == "*" {
        rest = "";
    }
    rest = match rest.strip_suffix('?') {
        Some(r) if !r.contains('?') => r,
        _ => rest.split('?').next().unwrap_or_default(),
    };
    let fragment = if fragment.is_empty() {
        String::new()
    } else {
        unescape(fragment, false)?
    };
    let mut authority = String::new();
    if !rest.starts_with('/') {
        if !scheme.is_empty() {
            return Some((scheme, authority, fragment));
        }
        if rest.split('/').next().unwrap_or_default().contains(':') {
            return None;
        }
    }
    if (!scheme.is_empty() || !rest.starts_with("///")) && rest.starts_with("//") {
        let (a, path) = rest[2..]
            .find('/')
            .map_or((&rest[2..], ""), |i| rest[2..].split_at(i));
        let (user, h) = a
            .rfind('@')
            .map_or((None, a), |i| (Some(&a[..i]), &a[i + 1..]));
        authority = host(&scheme, h)?;
        if let Some(user) = user {
            if !user
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-._:~!$&'()*+,;=%@".contains(&b))
            {
                return None;
            }
            for part in user.splitn(2, ':') {
                unescape(part, false)?;
            }
        }
        rest = path;
    }
    unescape(rest, false)?;
    Some((scheme, authority, fragment))
}
