//! Outbound HTTP through the proxy the environment names.
//!
//! `HTTP_PROXY` and `HTTPS_PROXY` hold an `http`, `https` or `socks5` URL, or just `host:port`; `NO_PROXY`
//! lists the hosts, domains and networks reached directly. This machine itself always is.

use std::env;
use std::net::IpAddr;

use ipnet::IpNet;
use reqwest::Proxy;
use reqwest::blocking::{Client, ClientBuilder};
use url::{Host, Url};

pub const USER_AGENT: &str = concat!("traceway/", env!("CARGO_PKG_VERSION"));

/// A client that goes through the proxy and trusts the system's certificate authorities.
pub fn builder() -> ClientBuilder {
    Client::builder().proxy(proxy()).user_agent(USER_AGENT)
}

/// Asks [`proxy_for`] about every request, redirects included.
pub fn proxy() -> Proxy {
    Proxy::custom(proxy_for)
}

/// The proxy a request to `target` goes through.
pub fn proxy_for(target: &Url) -> Option<Url> {
    let names = match target.scheme() {
        "https" => ["HTTPS_PROXY", "https_proxy"],
        // A CGI script gets the client's `Proxy:` header under this name.
        "http" if env::var_os("REQUEST_METHOD").is_none() => ["HTTP_PROXY", "http_proxy"],
        _ => return None,
    };
    let exempt = variable(["NO_PROXY", "no_proxy"]).unwrap_or_default();
    parse(&variable(names)?).filter(|_| !bypassed(target, &exempt))
}

fn variable(names: [&str; 2]) -> Option<String> {
    names
        .iter()
        .find_map(|name| env::var(name).ok().filter(|value| !value.is_empty()))
}

fn parse(value: &str) -> Option<Url> {
    let mut proxy = Url::parse(value)
        .ok()
        .filter(Url::has_host)
        .or_else(|| Url::parse(&format!("http://{value}")).ok())?;
    match proxy.scheme() {
        "http" | "https" => {}
        // The proxy resolves the name: behind it there may be no DNS for the outside.
        "socks5" | "socks5h" => {
            proxy.set_scheme("socks5h").ok()?;
            if proxy.port().is_none() {
                proxy.set_port(Some(1080)).ok()?;
            }
        }
        _ => return None,
    }
    Some(proxy)
}

fn bypassed(target: &Url, exempt: &str) -> bool {
    let address = match target.host() {
        Some(Host::Ipv4(ip)) => Some(IpAddr::from(ip)),
        Some(Host::Ipv6(ip)) => Some(IpAddr::from(ip).to_canonical()),
        Some(Host::Domain("localhost")) => return true,
        _ => None,
    };
    address.is_some_and(|ip| ip.is_loopback())
        || exempt
            .split(',')
            .map(str::trim)
            .any(|entry| covers(entry, target, address))
}

/// Whether one entry of `NO_PROXY` covers the target: `*`, a network, or an address or domain with an
/// optional port. A domain covers its subdomains, however it is written (`x.org`, `.x.org`, `*.x.org`).
fn covers(entry: &str, target: &Url, address: Option<IpAddr>) -> bool {
    if entry == "*" {
        return true;
    }
    if let Ok(network) = entry.parse::<IpNet>() {
        return address.is_some_and(|ip| network.contains(&ip));
    }
    if let Ok(listed) = entry.parse::<IpAddr>() {
        return address == Some(listed.to_canonical());
    }
    let (name, port) = match entry.rsplit_once(':') {
        Some((name, port)) if port.parse::<u16>().is_ok() => (name, port.parse().ok()),
        _ => (entry, None),
    };
    if port.is_some() && port != target.port_or_known_default() {
        return false;
    }
    match Host::parse(name.trim_start_matches(['*', '.'])) {
        Ok(Host::Domain(listed)) => target
            .domain()
            .and_then(|domain| domain.strip_suffix(&listed))
            .is_some_and(|rest| rest.is_empty() || rest.ends_with('.')),
        Ok(Host::Ipv4(ip)) => address == Some(ip.into()),
        Ok(Host::Ipv6(ip)) => address == Some(IpAddr::from(ip).to_canonical()),
        Err(_) => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_proxy() {
        let exempt = "skip.test, .sub.test,*.star.test,port.test:81,UPPER.TEST,10.0.0.0/8,192.0.2.7,[2001:db8::1]:8080,:9,";
        for (url, want) in [
            ("http://skip.test/", true),
            ("http://a.skip.test/", true),
            ("http://noskip.test/", false),
            ("http://sub.test/", true),
            ("http://x.sub.test/", true),
            ("http://y.star.test/", true),
            ("http://port.test/", false),
            ("http://port.test:81/", true),
            ("http://upper.test/", true),
            ("http://10.1.2.3/", true),
            ("http://11.1.2.3/", false),
            ("http://192.0.2.7:99/", true),
            ("http://[2001:db8::1]:8080/", true),
            ("http://[2001:db8::1]/", false),
            ("http://localhost:1/", true),
            ("http://127.9.9.9/", true),
            ("http://[::1]/", true),
            ("http://other.test:9/", false),
        ] {
            assert_eq!(bypassed(&Url::parse(url).unwrap(), exempt), want, "{url}");
        }
        assert!(bypassed(
            &Url::parse("http://a.example/").unwrap(),
            "x.test,*"
        ));
    }

    #[test]
    fn proxy_urls() {
        for (value, want) in [
            ("127.0.0.1:3128", Some("http://127.0.0.1:3128/")),
            ("proxy:3128", Some("http://proxy:3128/")),
            (
                "user:p%40ss@proxy:8080",
                Some("http://user:p%40ss@proxy:8080/"),
            ),
            ("socks5://u:p@proxy", Some("socks5h://u:p@proxy:1080")),
            ("socks5h://proxy:9050", Some("socks5h://proxy:9050")),
            ("https://proxy", Some("https://proxy/")),
            ("ftp://proxy:3128", None),
        ] {
            assert_eq!(parse(value).as_ref().map(Url::as_str), want, "{value}");
        }
    }
}
