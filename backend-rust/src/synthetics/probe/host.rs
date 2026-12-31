//! A Host header that names another host than the address of a monitor, such as a site behind the
//! load balancer that is dialed.

use std::net::Ipv6Addr;

use url::Url;

const INVALID: &str = "The Host header must contain a hostname or IP address and an optional port.";

/// Whether a header is the Host header.
pub fn is(name: &str) -> bool {
    name.eq_ignore_ascii_case("host")
}

/// Reads a hostname or an address with an optional port. An international name comes back in ASCII.
pub fn check(value: &str) -> Result<String, &'static str> {
    let value = value.trim_matches([' ', '\t']);
    let (name, port) = split(value).ok_or(INVALID)?;
    if !port.bytes().all(|b| b.is_ascii_digit()) {
        return Err(INVALID);
    }
    if let Some(address) = name.strip_prefix('[') {
        let address = address.strip_suffix(']').ok_or(INVALID)?;
        address.parse::<Ipv6Addr>().map_err(|_| INVALID)?;
        return Ok(value.to_owned());
    }
    if name.is_ascii() {
        let known = |b: u8| b.is_ascii_alphanumeric() || b"-_.~!$&'()*+,;=".contains(&b);
        if name.is_empty() || !name.bytes().all(known) {
            return Err(INVALID);
        }
        return Ok(value.to_owned());
    }
    let name = ascii(name).ok_or(INVALID)?;
    Ok(if port.is_empty() {
        name
    } else {
        format!("{name}:{port}")
    })
}

fn split(value: &str) -> Option<(&str, &str)> {
    let end = value.rfind(']').map_or(0, |bracket| bracket + 1);
    let (name, port) = match value[end..].split_once(':') {
        Some((name, port)) => (&value[..end + name.len()], port),
        None => (value, ""),
    };
    // Nothing but a port may follow an address in brackets.
    (end == 0 || end == name.len()).then_some((name, port))
}

/// The name as DNS knows it.
fn ascii(name: &str) -> Option<String> {
    // The dots of other scripts end a label too.
    let misplaced_hyphen = name
        .split(['.', '\u{3002}', '\u{ff0e}', '\u{ff61}'])
        .any(|label| {
            label.starts_with('-')
                || label.ends_with('-')
                || label.chars().skip(2).take(2).eq("--".chars())
        });
    if misplaced_hyphen {
        return None;
    }
    let url = Url::parse(&format!("http://{name}/")).ok()?;
    let name = url.host_str()?;
    name.bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
        .then(|| name.to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_host_is_a_name_or_an_address_with_an_optional_port() {
        for host in [
            "status.example.com",
            "Status.Example.com:8443",
            "10.0.0.1:80",
            "[::1]",
            "[2001:db8::1]:8443",
            "example.com:",
        ] {
            assert_eq!(check(host).as_deref(), Ok(host));
        }
        assert_eq!(
            check(" bücher.example:80\t").as_deref(),
            Ok("xn--bcher-kva.example:80")
        );
        for host in [
            "",
            ":80",
            "::1",
            "[::1",
            "[::1]x",
            "x[::1]",
            "[10.0.0.1]",
            "a b",
            "a/b",
            "u@a",
            "a:b",
            "a:1:2",
            "a%41",
            "-ü.example",
            "a\r\nX: 1",
            "http://a",
        ] {
            assert!(check(host).is_err(), "{host:?}");
        }
    }
}
