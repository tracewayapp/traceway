//! Go's net/url as net/http applies it to a request target.

pub const PATH: u8 = 1;
const SEGMENT: u8 = 2;
const HOST: u8 = 4;
const ZONE: u8 = 8;
const USER: u8 = 16;
pub const QUERY: u8 = 32;
const FRAGMENT: u8 = 64;

pub fn should_escape(c: u8, mode: u8) -> bool {
    if c.is_ascii_alphanumeric() {
        return false;
    }
    if (mode == HOST || mode == ZONE)
        && matches!(
            c,
            b'!' | b'$'
                | b'&'
                | b'\''
                | b'('
                | b')'
                | b'*'
                | b'+'
                | b','
                | b';'
                | b'='
                | b':'
                | b'['
                | b']'
                | b'<'
                | b'>'
                | b'"'
        )
    {
        return false;
    }
    match c {
        b'-' | b'_' | b'.' | b'~' => return false,
        b'$' | b'&' | b'+' | b',' | b'/' | b':' | b';' | b'=' | b'?' | b'@' => match mode {
            PATH => return c == b'?',
            SEGMENT => return matches!(c, b'/' | b';' | b',' | b'?'),
            USER => return matches!(c, b'@' | b'/' | b'?' | b':'),
            QUERY => return true,
            FRAGMENT => return false,
            _ => {}
        },
        _ => {}
    }
    !(mode == FRAGMENT && matches!(c, b'!' | b'(' | b')' | b'*'))
}

fn unhex(c: u8) -> u8 {
    9 * (c >> 6) + (c & 15)
}

pub fn unescape(s: &[u8], mode: u8) -> Option<Vec<u8>> {
    let mut i = 0;
    while i < s.len() {
        match s[i] {
            b'%' => {
                if i + 2 >= s.len()
                    || !s[i + 1].is_ascii_hexdigit()
                    || !s[i + 2].is_ascii_hexdigit()
                {
                    return None;
                }
                if mode == HOST && unhex(s[i + 1]) < 8 && &s[i..i + 3] != b"%25" {
                    return None;
                }
                if mode == ZONE {
                    let v = unhex(s[i + 1]) << 4 | unhex(s[i + 2]);
                    if &s[i..i + 3] != b"%25" && v != b' ' && should_escape(v, HOST) {
                        return None;
                    }
                }
                i += 3
            }
            c => {
                if (mode == HOST || mode == ZONE) && c < 0x80 && should_escape(c, mode) {
                    return None;
                }
                i += 1
            }
        }
    }
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        match s[i] {
            b'%' => {
                out.push(unhex(s[i + 1]) << 4 | unhex(s[i + 2]));
                i += 2
            }
            b'+' if mode == QUERY => out.push(b' '),
            c => out.push(c),
        }
        i += 1
    }
    Some(out)
}

pub fn escape(s: &[u8], mode: u8) -> String {
    let mut out = String::with_capacity(s.len());
    for &c in s {
        if c == b' ' && mode == QUERY {
            out.push('+')
        } else if should_escape(c, mode) {
            out.push_str(&format!("%{c:02X}"))
        } else {
            out.push(c as char)
        }
    }
    out
}

#[derive(Clone, Debug, Default)]
pub struct Url {
    pub host: Vec<u8>,
    pub path: Vec<u8>,
    pub raw_path: Vec<u8>,
    pub raw_query: Vec<u8>,
}

impl Url {
    /// Go's EscapedPath: the path as it was sent, unless that is no valid encoding.
    pub fn escaped_path(&self) -> String {
        let valid = |c: &u8| b"!$&'()*+,;=:@[]%".contains(c) || !should_escape(*c, PATH);
        if !self.raw_path.is_empty() && self.raw_path.iter().all(valid) {
            return String::from_utf8_lossy(&self.raw_path).into_owned();
        }
        if self.path == b"*" {
            return "*".into();
        }
        escape(&self.path, PATH)
    }
}

fn scheme(raw: &[u8]) -> Result<(Vec<u8>, &[u8]), ()> {
    for (i, &c) in raw.iter().enumerate() {
        match c {
            b'a'..=b'z' | b'A'..=b'Z' => {}
            b'0'..=b'9' | b'+' | b'-' | b'.' if i == 0 => return Ok((vec![], raw)),
            b'0'..=b'9' | b'+' | b'-' | b'.' => {}
            b':' if i == 0 => return Err(()),
            b':' => return Ok((raw[..i].to_ascii_lowercase(), &raw[i + 1..])),
            _ => return Ok((vec![], raw)),
        }
    }
    Ok((vec![], raw))
}

fn valid_port(p: &[u8]) -> bool {
    p.is_empty() || p[0] == b':' && p[1..].iter().all(u8::is_ascii_digit)
}

fn valid_userinfo(s: &[u8]) -> bool {
    std::str::from_utf8(s).is_ok_and(|s| {
        s.chars().all(|r| {
            r.is_ascii_alphanumeric()
                || matches!(
                    r,
                    '-' | '.'
                        | '_'
                        | ':'
                        | '~'
                        | '!'
                        | '$'
                        | '&'
                        | '\''
                        | '('
                        | ')'
                        | '*'
                        | '+'
                        | ','
                        | ';'
                        | '='
                        | '%'
                        | '@'
                )
        })
    })
}

fn parse_host(scheme: &[u8], host: &[u8]) -> Result<Vec<u8>, ()> {
    let open = host.iter().rposition(|&c| c == b'[');
    if open.is_some_and(|i| i > 0) {
        return Err(());
    }
    if open == Some(0) {
        let close = host.iter().rposition(|&c| c == b']').ok_or(())?;
        let port = &host[close + 1..];
        if !valid_port(port) {
            return Err(());
        }
        let port = unescape(port, HOST).ok_or(())?;
        let name = host.get(1..close).ok_or(())?;
        let unescaped = match name.windows(3).position(|w| w == b"%25") {
            Some(z) => {
                let mut h = unescape(&name[..z], HOST).ok_or(())?;
                h.extend(unescape(&name[z..], ZONE).ok_or(())?);
                h
            }
            None => unescape(name, HOST).ok_or(())?,
        };
        let text = std::str::from_utf8(&unescaped).map_err(|_| ())?;
        let addr = text
            .split_once('%')
            .map_or(text, |(a, z)| if z.is_empty() { "" } else { a });
        addr.parse::<std::net::Ipv6Addr>().map_err(|_| ())?;
        let mut out = b"[".to_vec();
        out.extend(unescaped);
        out.push(b']');
        out.extend(port);
        return Ok(out);
    }
    if let Some(i) = host.iter().position(|&c| c == b':') {
        let last = host.iter().rposition(|&c| c == b':').unwrap();
        let i = if last != i && scheme != b"http" && scheme != b"https" {
            last
        } else {
            i
        };
        if !valid_port(&host[i..]) {
            return Err(());
        }
    }
    unescape(host, HOST).ok_or(())
}

#[allow(clippy::result_unit_err)]
pub fn parse_request_uri(raw: &[u8]) -> Result<Url, ()> {
    parse(raw, true)
}
/// url.Parse without its fragment, or url.ParseRequestURI for a `request`.
#[allow(clippy::result_unit_err)]
pub fn parse(raw: &[u8], request: bool) -> Result<Url, ()> {
    if raw.iter().any(|&b| b < b' ' || b == 0x7f) || request && raw.is_empty() {
        return Err(());
    }
    let mut url = Url::default();
    if raw == b"*" {
        url.path = b"*".to_vec();
        return Ok(url);
    }
    let (scheme, mut rest) = scheme(raw)?;
    if rest.ends_with(b"?") && rest.iter().filter(|&&c| c == b'?').count() == 1 {
        rest = &rest[..rest.len() - 1];
    } else if let Some(q) = rest.iter().position(|&c| c == b'?') {
        url.raw_query = rest[q + 1..].to_vec();
        rest = &rest[..q];
    }
    if !rest.starts_with(b"/") {
        if !scheme.is_empty() {
            return Ok(url);
        }
        let mut segment = rest.iter().take_while(|&&c| c != b'/');
        if request || segment.any(|&c| c == b':') {
            return Err(());
        }
    }
    if (!scheme.is_empty() || !request && !rest.starts_with(b"///")) && rest.starts_with(b"//") {
        let mut authority = &rest[2..];
        rest = b"";
        if let Some(i) = authority.iter().position(|&c| c == b'/') {
            rest = &authority[i..];
            authority = &authority[..i];
        }
        url.host = match authority.iter().rposition(|&c| c == b'@') {
            None => parse_host(&scheme, authority)?,
            Some(i) => {
                let host = parse_host(&scheme, &authority[i + 1..])?;
                let user = &authority[..i];
                if !valid_userinfo(user) {
                    return Err(());
                }
                for part in user.splitn(2, |&c| c == b':') {
                    unescape(part, USER).ok_or(())?;
                }
                host
            }
        };
    }
    url.path = unescape(rest, PATH).ok_or(())?;
    if escape(&url.path, PATH).as_bytes() != rest {
        url.raw_path = rest.to_vec();
    }
    Ok(url)
}

/// Go's url.ParseQuery, keeping the pairs it accepts in order.
pub fn parse_query(query: &str) -> Vec<(String, String)> {
    let mut out = vec![];
    if query.matches('&').count() + 1 > 10000 {
        return out;
    }
    for pair in query.split('&') {
        if pair.contains(';') || pair.is_empty() {
            continue;
        }
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        if let (Some(k), Some(v)) = (unescape(k.as_bytes(), QUERY), unescape(v.as_bytes(), QUERY)) {
            out.push((
                String::from_utf8_lossy(&k).into_owned(),
                String::from_utf8_lossy(&v).into_owned(),
            ));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn request_targets() {
        let u = parse_request_uri(b"/a%2Fb%20c?x=%zz").unwrap();
        assert_eq!(u.path, b"/a/b c");
        assert_eq!(u.raw_path, b"/a%2Fb%20c");
        assert_eq!(u.raw_query, b"x=%zz");
        let u = parse_request_uri(b"/a\"b\xff").unwrap();
        assert_eq!(escape(&u.path, PATH), "/a%22b%FF");
        assert!(parse_request_uri(b"/a%zz").is_err());
        assert!(parse_request_uri(b"a/b").is_err());
        assert!(parse_request_uri(b"/a\x7f").is_err());
        let u = parse_request_uri(b"http://Ex.org:80/p?q").unwrap();
        assert_eq!(
            (u.host, u.path, u.raw_query),
            (b"Ex.org:80".to_vec(), b"/p".to_vec(), b"q".to_vec())
        );
        assert!(parse_request_uri(b"http://a:b:c/").is_err());
        assert_eq!(parse_request_uri(b"*").unwrap().path, b"*");
        assert_eq!(parse_request_uri(b"/a?").unwrap().raw_query, b"");
        assert_eq!(
            parse_query("a=1&b=%zz&c;d=2&&e=x+y&f"),
            [("a", "1"), ("e", "x y"), ("f", "")].map(|(a, b)| (a.into(), b.into()))
        );
    }
}
