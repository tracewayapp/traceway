//! Outbound HTTP as Go's default transport makes it: the proxy http.ProxyFromEnvironment picks
//! (http, https, socks5 and socks5h URLs, NO_PROXY) and the roots crypto/x509 trusts on Linux.
use reqwest::blocking::{Client, ClientBuilder};
use reqwest::{Certificate, Proxy};
use std::net::IpAddr;
use std::sync::OnceLock;
use std::{env, fs};
use url::Url;

fn var(names: [&str; 2]) -> String {
    names
        .iter()
        .find_map(|name| env::var(name).ok().filter(|v| !v.is_empty()))
        .unwrap_or_default()
}

/// http.ProxyFromEnvironment: the proxy Go's transport uses for this URL.
pub fn proxy_for(target: &Url) -> Option<Url> {
    let raw = match target.scheme() {
        "https" => var(["HTTPS_PROXY", "https_proxy"]),
        "http" if env::var_os("REQUEST_METHOD").is_none_or(|v| v.is_empty()) => {
            var(["HTTP_PROXY", "http_proxy"])
        }
        _ => return None,
    };
    pick(target, &raw, &var(["NO_PROXY", "no_proxy"]))
}

/// A proxy reqwest asks about every request, answering as Go's transport would.
pub fn proxy() -> Proxy {
    Proxy::custom(proxy_for)
}

/// A client builder with Go's default client: the proxy from the environment, the system roots,
/// canonical header names and Go's User-Agent.
pub fn builder() -> ClientBuilder {
    trusted(
        Client::builder()
            .proxy(proxy())
            .user_agent("Go-http-client/1.1")
            .http1_title_case_headers(),
    )
}

/// The system roots on top of the built-in ones, as Go reads SSL_CERT_FILE and SSL_CERT_DIR.
pub fn trusted(builder: ClientBuilder) -> ClientBuilder {
    roots()
        .iter()
        .map(|(_, root)| root.clone())
        .fold(builder, ClientBuilder::add_root_certificate)
}
/// The same roots for a client that is not reqwest's, as DER.
pub(crate) fn root_ders() -> impl Iterator<Item = &'static [u8]> {
    roots().iter().map(|(der, _)| der.as_slice())
}

fn pick(target: &Url, raw: &str, no_proxy: &str) -> Option<Url> {
    let mut proxy = parse(raw)?;
    if !use_proxy(target, no_proxy) {
        return None;
    }
    // Go names the destination to every SOCKS5 proxy; it never resolves it locally.
    if proxy.scheme() == "socks5" {
        proxy.set_scheme("socks5h").ok()?;
    }
    if proxy.port().is_none() && proxy.scheme() == "socks5h" {
        proxy.set_port(Some(1080)).ok()?;
    }
    if !matches!(proxy.scheme(), "http" | "https" | "socks5h") {
        // Go's transport speaks plain HTTP to a proxy of any other scheme, at the port the URL
        // names; without one it dials "host:" and fails, as port 0 does.
        let user = match (proxy.username(), proxy.password()) {
            ("", None) => String::new(),
            (name, None) => format!("{name}@"),
            (name, Some(password)) => format!("{name}:{password}@"),
        };
        let host = proxy.host_str()?;
        return Url::parse(&format!(
            "http://{user}{host}:{}",
            proxy.port().unwrap_or(0)
        ))
        .ok();
    }
    Some(proxy)
}

// parseProxy: a value without a scheme or host is read as an http:// address.
// httpproxy's parseProxy: a value url.Parse refuses is ignored, one without a scheme or host is
// retried with http:// in front, and failing that kept as it parsed.
fn parse(raw: &str) -> Option<Url> {
    if raw.is_empty() {
        return None;
    }
    let prefixed = format!("http://{raw}");
    match crate::gourl::go_url(raw) {
        Some((scheme, host, _)) if !scheme.is_empty() && !host.is_empty() => Url::parse(raw).ok(),
        first => match crate::gourl::go_url(&prefixed) {
            Some(_) => Url::parse(&prefixed).ok(),
            None if first.is_some() => Url::parse(raw).ok(),
            None => None,
        },
    }
}

/// The proxy URL as Go's transport sees it for this target, before it is adapted for reqwest.
pub fn env_proxy(target: &Url) -> Option<Url> {
    let raw = match target.scheme() {
        "https" => var(["HTTPS_PROXY", "https_proxy"]),
        "http" if env::var_os("REQUEST_METHOD").is_none_or(|v| v.is_empty()) => {
            var(["HTTP_PROXY", "http_proxy"])
        }
        _ => return None,
    };
    let proxy = parse(&raw)?;
    use_proxy(target, &var(["NO_PROXY", "no_proxy"])).then_some(proxy)
}

// net.SplitHostPort, which does not look at the port.
fn split_host_port(s: &str) -> Option<(&str, &str)> {
    let colon = s.rfind(':')?;
    let (host, port) = (&s[..colon], &s[colon + 1..]);
    let host = match host.strip_prefix('[') {
        Some(inner) => inner
            .strip_suffix(']')
            .filter(|h| !h.contains(['[', ']']))?,
        None if host.contains([':', '[', ']']) => return None,
        None => host,
    };
    (!port.contains(['[', ']'])).then_some((host, port))
}

// httpproxy's useProxy over the NO_PROXY entries.
fn use_proxy(target: &Url, no_proxy: &str) -> bool {
    let host = match target.host() {
        Some(url::Host::Domain(name)) => name.to_owned(),
        Some(url::Host::Ipv4(ip)) => ip.to_string(),
        Some(url::Host::Ipv6(ip)) => ip.to_string(),
        None => return true,
    };
    let port = target
        .port_or_known_default()
        .map(|p| p.to_string())
        .unwrap_or_default();
    let ip = host.parse::<IpAddr>().ok().map(|ip| ip.to_canonical());
    if host == "localhost" || ip.is_some_and(|ip| ip.is_loopback()) {
        return false;
    }
    for entry in no_proxy.split(',') {
        let entry = entry.trim().to_lowercase();
        if entry.is_empty() {
            continue;
        }
        if entry == "*" {
            return false;
        }
        if let Ok(net) = entry.parse::<ipnet::IpNet>() {
            if ip.is_some_and(|ip| net.contains(&ip)) {
                return false;
            }
            continue;
        }
        let (name, wanted) = match split_host_port(&entry) {
            Some(("", _)) => continue,
            Some((name, wanted)) => (
                name.strip_prefix('[')
                    .and_then(|n| n.strip_suffix(']'))
                    .unwrap_or(name),
                wanted,
            ),
            None => (entry.as_str(), ""),
        };
        let port_matches = wanted.is_empty() || wanted == port;
        if let Ok(listed) = name.parse::<IpAddr>() {
            if ip == Some(listed.to_canonical()) && port_matches {
                return false;
            }
            continue;
        }
        if name.is_empty() {
            continue;
        }
        let name = name
            .strip_prefix('*')
            .filter(|n| n.starts_with('.'))
            .unwrap_or(name);
        let exact = !name.starts_with('.');
        let mut suffix = if exact {
            format!(".{name}")
        } else {
            name.to_owned()
        };
        if !suffix.is_ascii()
            && let Some(ascii) = Url::parse(&format!("http://x{suffix}/"))
                .ok()
                .and_then(|u| u.host_str().map(|h| h[1..].to_owned()))
        {
            suffix = ascii;
        }
        if (host.ends_with(&suffix) || (exact && host == suffix[1..])) && port_matches {
            return false;
        }
    }
    true
}

/// The bundle Go's crypto/x509 loads first: SSL_CERT_FILE, else the first of the usual files that exists.
pub(crate) fn root_file() -> Option<String> {
    let files = match env::var("SSL_CERT_FILE").ok().filter(|f| !f.is_empty()) {
        Some(file) => vec![file],
        None => [
            "/etc/ssl/certs/ca-certificates.crt",
            "/etc/pki/tls/certs/ca-bundle.crt",
            "/etc/ssl/ca-bundle.pem",
            "/etc/pki/tls/cacert.pem",
            "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
            "/etc/ssl/cert.pem",
        ]
        .map(str::to_owned)
        .to_vec(),
    };
    files.into_iter().find(|f| fs::read(f).is_ok())
}

// crypto/x509's Linux loader: SSL_CERT_FILE or the first bundle that exists, then every file
// in SSL_CERT_DIR (colon separated) or the usual directories, skipping links within a directory.
fn roots() -> &'static [(Vec<u8>, Certificate)] {
    static ROOTS: OnceLock<Vec<(Vec<u8>, Certificate)>> = OnceLock::new();
    ROOTS.get_or_init(|| {
        let mut pems: Vec<_> = root_file()
            .and_then(|f| fs::read(f).ok())
            .into_iter()
            .collect();
        let dirs = match env::var("SSL_CERT_DIR").ok().filter(|d| !d.is_empty()) {
            Some(dirs) => dirs.split(':').map(str::to_owned).collect(),
            None => vec!["/etc/ssl/certs".to_owned(), "/etc/pki/tls/certs".to_owned()],
        };
        for dir in dirs {
            let Ok(entries) = fs::read_dir(&dir) else {
                continue;
            };
            for entry in entries.flatten() {
                let path = entry.path();
                let same_dir_link = fs::read_link(&path)
                    .is_ok_and(|target| !target.to_string_lossy().contains('/'));
                if !same_dir_link && let Ok(pem) = fs::read(&path) {
                    pems.push(pem);
                }
            }
        }
        let mut seen = std::collections::HashSet::new();
        let certs: Vec<_> = pems
            .iter()
            .flat_map(|pem| pem_certificates(pem))
            .filter(|der| seen.insert(der.clone()))
            .filter_map(|der| Certificate::from_der(&der).ok().map(|c| (der, c)))
            .collect();
        let accepted = |certs: &[(Vec<u8>, Certificate)]| {
            certs
                .iter()
                .map(|(_, root)| root.clone())
                .fold(
                    reqwest::Client::builder().no_proxy(),
                    reqwest::ClientBuilder::add_root_certificate,
                )
                .build()
                .is_ok()
        };
        if accepted(&certs) {
            certs
        } else {
            certs
                .into_iter()
                .filter(|c| accepted(std::slice::from_ref(c)))
                .collect()
        }
    })
}

// AppendCertsFromPEM: the CERTIFICATE blocks, each decoded on its own.
fn pem_certificates(pem: &[u8]) -> Vec<Vec<u8>> {
    use base64::Engine;
    let text = String::from_utf8_lossy(pem);
    let mut out = vec![];
    let mut rest = text.as_ref();
    while let Some(start) = rest.find("-----BEGIN CERTIFICATE-----") {
        rest = &rest[start + 27..];
        let Some(end) = rest.find("-----END CERTIFICATE-----") else {
            break;
        };
        let body: String = rest[..end].split_whitespace().collect();
        if let Ok(der) = base64::engine::general_purpose::STANDARD.decode(body) {
            out.push(der);
        }
        rest = &rest[end + 25..];
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_proxy_matches_like_go() {
        let rules = "skip.test, .sub.test,*.star.test,port.test:81,UPPER.TEST,10.0.0.0/8,192.0.2.7,[2001:db8::1]:8080,:9";
        let proxied = |url: &str| pick(&Url::parse(url).unwrap(), "proxy:3128", rules).is_some();
        for (url, want) in [
            ("http://skip.test/", false),
            ("http://a.skip.test/", false),
            ("http://noskip.test/", true),
            ("http://sub.test/", true),
            ("http://x.sub.test/", false),
            ("http://star.test/", true),
            ("http://y.star.test/", false),
            ("http://port.test/", true),
            ("http://port.test:81/", false),
            ("http://upper.test/", false),
            ("http://10.1.2.3/", false),
            ("http://11.1.2.3/", true),
            ("http://192.0.2.7:99/", false),
            ("http://[2001:db8::1]:8080/", false),
            ("http://[2001:db8::1]/", true),
            ("http://localhost:1/", false),
            ("http://127.9.9.9/", false),
            ("http://[::1]/", false),
            ("http://other.test:9/", true),
        ] {
            assert_eq!(proxied(url), want, "{url}");
        }
        let everything = |url: &str| pick(&Url::parse(url).unwrap(), "proxy", "x.test,*").is_some();
        assert!(!everything("http://a.example/"));
    }

    #[test]
    fn proxy_values_parse_like_go() {
        let target = Url::parse("http://site.test/").unwrap();
        let picked = |raw: &str| pick(&target, raw, "").map(|u| u.to_string());
        assert_eq!(picked("127.0.0.1:3128").unwrap(), "http://127.0.0.1:3128/");
        assert_eq!(
            picked("user:p%40ss@proxy:8080").unwrap(),
            "http://user:p%40ss@proxy:8080/"
        );
        assert_eq!(
            picked("socks5://u:p@proxy").unwrap(),
            "socks5h://u:p@proxy:1080"
        );
        assert_eq!(
            picked("socks5h://proxy:9050").unwrap(),
            "socks5h://proxy:9050"
        );
        assert_eq!(picked("https://proxy").unwrap(), "https://proxy/");
        assert_eq!(picked("ftp://u:p@h:3128").unwrap(), "http://u:p@h:3128/");
        assert_eq!(picked("socks4://h:1081").unwrap(), "http://h:1081/");
        assert_eq!(picked("gopher://h").unwrap(), "http://h:0/");
        assert_eq!(picked(""), None);
    }
}
